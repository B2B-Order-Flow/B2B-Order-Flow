import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { act, auth, demoPassword, get, getRequest, login, stageOf } from '../../lib/api';
import { apiUrl } from '../../lib/env';
import { claim, createLargeRequestAtManagement, decide } from '../../lib/workflow';

test.describe('EC-20 Отмена после начала работ', () => {
  test.skip(!demoPassword, 'Нужны стенд с профилем DEMO и переменная DEMO_PASSWORD');

  test('клиент запрашивает отмену, согласует компенсацию и принимает условия', async ({ request }) => {
    const scenario = await createLargeRequestAtManagement(request);
    const { client, manager, draft, path } = scenario;
    const finance = await login(request, 's.belov');
    const head = await login(request, 'm.gromov');
    const engineer = await login(request, 'a.lebedev');
    const card = () => getRequest(request, manager.token, draft.id);

    await decide(request, head.token, await claim(request, head.token, scenario.management), 'APPROVE');

    const contractSent = await act(request, manager.token, `${path}/contract/sent`, {
      version: (await card()).version,
    });
    const contracted = await act(request, manager.token, `${path}/contract/concluded`, {
      version: contractSent.version,
      contractNumber: `EC20-${draft.id}`,
      concludedAt: new Date().toISOString().slice(0, 10),
    });
    expect(contracted).toMatchObject({ status: 'IN_EXECUTION', commitmentLevel: 1 });

    const construction = await claim(request, engineer.token, stageOf(await card(), 'CONSTRUCTION'));
    expect(await card()).toMatchObject({ status: 'IN_EXECUTION', commitmentLevel: 2 });

    const createCancellation = await request.post(`${apiUrl}/api/v1/requests/${draft.id}/cancellation-requests`, {
      headers: { ...auth(client.token), 'Idempotency-Key': randomUUID() },
      data: {
        reasonCode: 'CLIENT_TERMS_UNACCEPTABLE',
        version: (await getRequest(request, client.token, draft.id)).version,
      },
    });
    expect(createCancellation.status()).toBe(201);
    const cancellation = (await createCancellation.json()) as { id: string; version: number; status: string };
    expect(cancellation.status).toBe('OPEN');
    expect(await card()).toMatchObject({ status: 'CANCEL_REQUESTED', commitmentLevel: 2 });
    expect(stageOf(await card(), 'CONSTRUCTION')).toMatchObject({ id: construction.id, status: 'IN_PROGRESS' });

    const costs = await act<{ version: number; costAmount: string; termsReady: boolean }>(
      request,
      manager.token,
      `/cancellation-requests/${cancellation.id}/costs`,
      {
        amount: '400000.00',
        breakdown: [
          { description: 'Выполненная часть строительных работ', amount: '250000.00' },
          { description: 'Закупленное оборудование', amount: '150000.00' },
        ],
        version: cancellation.version,
      },
    );
    expect(costs).toMatchObject({ costAmount: '400000.00', termsReady: false });

    const confirmed = await act<{ version: number; termsReady: boolean }>(
      request,
      finance.token,
      `/cancellation-requests/${cancellation.id}/confirm-costs`,
      { confirmed: true, version: costs.version },
    );
    expect(confirmed.termsReady).toBe(true);
    const accepted = await act<{ status: string }>(
      request,
      client.token,
      `/cancellation-requests/${cancellation.id}/accept`,
      { version: confirmed.version },
    );

    expect(accepted.status).toBe('ACCEPTED');
    expect(await card()).toMatchObject({ status: 'CANCELLED', commitmentLevel: 2 });
    expect((await getRequest(request, client.token, draft.id)).status).toBe('CANCELLED');
    expect(
      (
        await get<{ content: { id: string; status: string; costAmount: string }[] }>(
          request,
          manager.token,
          `${path}/cancellation-requests?page=0&size=100`,
        )
      ).content,
    ).toContainEqual(expect.objectContaining({ id: cancellation.id, status: 'ACCEPTED', costAmount: '400000.00' }));
  });
});
