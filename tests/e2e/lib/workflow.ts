import { expect, type APIRequestContext } from '@playwright/test';
import { act, createDraft, get, getRequest, login, stageOf, type Stage } from './api';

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

export async function createLargeRequestAtManagement(request: APIRequestContext) {
  const client = await login(request, 'i.pavlova');
  const manager = await login(request, 'a.smirnova');
  const tech = await login(request, 'p.orlov');
  const procurement = await login(request, 'o.zaitseva');
  const finance = await login(request, 's.belov');
  const lawyer = await login(request, 'e.volkova');
  const draft = await createDraft(request, client.token, {
    address: 'Свердловская область, логистический центр Заря',
    requestedSpeedMbps: 1000,
    contactName: 'Ирина Павлова',
    contractPreference: 'CLIENT_FORM',
  });
  const path = `/requests/${draft.id}`;
  const card = () => getRequest(request, manager.token, draft.id);

  const submitted = await act(request, client.token, `${path}/submit`, { version: draft.version });
  const claimed = await act(request, manager.token, `${path}/claim`, { version: submitted.version });
  const terms = await act(request, manager.token, `${path}/commercial-terms`, {
    tariffType: 'INDIVIDUAL',
    discountPercent: '10.00',
    contractType: 'CLIENT_FORM',
    version: claimed.version,
  });
  const techStage = await claim(request, tech.token, stageOf(terms, 'TECH_CHECK'));
  await act(request, tech.token, `/stages/${techStage.id}/tech-result`, {
    result: 'WITH_CONSTRUCTION',
    capex: '1200000.00',
    constructionDays: 30,
    version: techStage.version,
  });

  for (const [type, token] of [
    ['PROCUREMENT_APPROVAL', procurement.token],
    ['FINANCE_APPROVAL', finance.token],
    ['LEGAL_APPROVAL', lawyer.token],
  ] as const) {
    const pending = stageOf(await card(), type);
    await decide(request, token, await claim(request, token, pending), 'APPROVE');
  }

  return { client, manager, path, draft, management: stageOf(await card(), 'MGMT_APPROVAL') };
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
