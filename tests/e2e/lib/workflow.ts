import { expect, type APIRequestContext } from '@playwright/test';
import { act, get, getRequest, stageOf, type Stage } from './api';

export interface Route {
  routeVersion: number;
  stages: { type: string; wave: number; stageId?: string; requiredByRules?: string[] }[];
}

export interface Sla {
  timers: {
    id: string;
    stageId?: string;
    kind: string;
    status: string;
    normMinutes?: number;
    pause?: { reasonCode: string };
  }[];
}

export async function claim(request: APIRequestContext, token: string, stage: Stage) {
  return act<Stage>(request, token, `/stages/${stage.id}/claim`, { version: stage.version });
}

export async function decide(
  request: APIRequestContext,
  token: string,
  stage: Stage,
  decision: 'APPROVE' | 'RETURN',
  comment?: string,
) {
  await act(request, token, `/stages/${stage.id}/decision`, { version: stage.version, decision, comment });
}

export async function finishNonOffer(
  request: APIRequestContext,
  requestId: string,
  actors: { client: string; manager: string; engineer: string },
  executionStages: ('CONSTRUCTION' | 'INSTALLATION')[],
) {
  const fresh = () => getRequest(request, actors.manager, requestId);
  const card = await fresh();
  expect(card.status).toBe('CONTRACT_SIGNING');

  const sent = await act(request, actors.manager, `/requests/${requestId}/contract/sent`, { version: card.version });
  const executed = await act(request, actors.manager, `/requests/${requestId}/contract/concluded`, {
    version: sent.version,
    contractNumber: `E2E-${requestId}`,
    concludedAt: new Date().toISOString().slice(0, 10),
  });
  expect(executed).toMatchObject({ status: 'IN_EXECUTION', commitmentLevel: 1 });

  for (const type of executionStages) {
    const stage = stageOf(await fresh(), type);
    expect(stage.status).toBe('QUEUED');
    if (type === 'CONSTRUCTION') {
      const sla = await get<Sla>(request, actors.manager, `/requests/${requestId}/sla`);
      expect(sla.timers).toContainEqual(
        expect.objectContaining({ stageId: stage.id, kind: 'STAGE_SLA', normMinutes: 5, status: 'RUNNING' }),
      );
    }
    const taken = await claim(request, actors.engineer, stage);
    expect((await fresh()).commitmentLevel).toBe(2);
    await act(request, actors.engineer, `/stages/${stage.id}/complete`, { version: taken.version });
    expect(stageOf(await fresh(), type).status).toBe('DONE');
  }

  const activation = stageOf(await fresh(), 'ACTIVATION');
  const taken = await claim(request, actors.engineer, activation);
  await act(request, actors.engineer, `/stages/${activation.id}/activate`, { version: taken.version });
  const activated = await fresh();
  expect(activated).toMatchObject({ status: 'ACTIVATED', commitmentLevel: 3 });

  const withAct = await act(request, actors.manager, `/requests/${requestId}/act/sent`, { version: activated.version });
  const sla = await get<Sla>(request, actors.manager, `/requests/${requestId}/sla`);
  expect(sla.timers).toContainEqual(expect.objectContaining({ kind: 'ACCEPTANCE', status: 'RUNNING' }));
  const closed = await act(request, actors.manager, `/requests/${requestId}/act/signed`, { version: withAct.version });
  expect(closed.status).toBe('CLOSED');
  expect(closed.closedAt).toBeTruthy();
  expect(await getRequest(request, actors.client, requestId)).toMatchObject({ status: 'CLOSED' });

  const history = await get<{ content: { action: string }[] }>(
    request,
    actors.manager,
    `/requests/${requestId}/history?page=0&size=100`,
  );
  expect(history.content.map((entry) => entry.action)).toEqual(
    expect.arrayContaining(['REQUEST_CONTRACT_CONCLUDED', 'STAGE_ACTIVATED', 'REQUEST_ACT_SENT', 'REQUEST_ACT_SIGNED']),
  );

  const notifications = await get<{ content: { eventType: string; requestId?: string }[] }>(
    request,
    actors.client,
    '/notifications?page=0&size=100',
  );
  const events = notifications.content.filter((entry) => entry.requestId === requestId).map((entry) => entry.eventType);
  expect(events).toEqual(expect.arrayContaining(['CONTRACT_READY', 'SERVICE_ACTIVATED', 'ACT_SENT', 'REQUEST_CLOSED']));

  return history.content.map((entry) => entry.action);
}
