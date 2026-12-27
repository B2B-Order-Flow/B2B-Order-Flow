import { expect, test } from '@playwright/test';
import { act, auth, createDraft, demoPassword, get, getRequest, login, stageOf } from '../../lib/api';
import { apiUrl } from '../../lib/env';
import { claim } from '../../lib/workflow';

test.describe('EC-01 Проверка технической возможности', () => {
  test.skip(!demoPassword, 'Нужны стенд DEMO и переменная DEMO_PASSWORD');

  test('отклоняет заявку, когда ТВ выявляет отсутствие сети', async ({ request }) => {
    const client = await login(request, 'a.sokolov');
    const manager = await login(request, 'a.smirnova');
    const technician = await login(request, 'p.orlov');
    let req = await createDraft(request, client.token);
    req = await act(request, client.token, `/requests/${req.id}/submit`, { version: req.version });
    const terms = await act(request, manager.token, `/requests/${req.id}/commercial-terms`, {
      tariffType: 'STANDARD',
      contractType: 'OFFER',
      version: req.version,
    });
    expect(terms.status).toBe('TECH_CHECK');

    const stage = await claim(request, technician.token, stageOf(terms, 'TECH_CHECK'));
    await act(request, technician.token, `/stages/${stage.id}/tech-result`, {
      result: 'NONE',
      reasonCode: 'TECH_NO_NETWORK',
      version: stage.version,
    });
    const rejected = await get<{
      id: string;
      status: string;
      version: number;
      address: string;
      contactName: string;
    }>(request, client.token, `/requests/${req.id}`);
    expect(rejected.status).toBe('REJECTED');

    await test.step('Клиент создаёт новый черновик на основе отклонённой заявки', async () => {
      const followUpResponse = await request.post(`${apiUrl}/api/v1/requests/${req.id}/from-rejected`, {
        headers: auth(client.token),
        data: { version: rejected.version },
      });
      expect(followUpResponse.status()).toBe(201);
      const followUp = await followUpResponse.json();
      expect(followUp).toMatchObject({
        status: 'DRAFT',
        parentRequestId: req.id,
        address: rejected.address,
        contactName: rejected.contactName,
      });
      expect(followUp.selectedOfferId).toBeTruthy();
      expect((await getRequest(request, client.token, req.id)).status).toBe('REJECTED');

      const outsider = await login(request, 'n.fedorova');
      const forbidden = await request.post(`${apiUrl}/api/v1/requests/${req.id}/from-rejected`, {
        headers: auth(outsider.token),
        data: { version: rejected.version },
      });
      expect(forbidden.status()).toBe(404);

      const duplicate = await request.post(`${apiUrl}/api/v1/requests/${followUp.id}/from-rejected`, {
        headers: auth(client.token),
        data: { version: followUp.version },
      });
      expect(duplicate.status()).toBe(409);
      expect(await duplicate.json()).toMatchObject({ code: 'ILLEGAL_TRANSITION' });
    });
  });
});

test.describe('EC-10 Недоступная внешняя система', () => {
  test.skip(!demoPassword, 'Нужны стенд DEMO и переменная DEMO_PASSWORD');

  test('оставляет заявку в DATA_CHECK и отмечает ошибку интеграции', async ({ request }) => {
    const client = await login(request, 'owner.deaf');
    const draft = await createDraft(request, client.token);
    const submitted = await act(request, client.token, `/requests/${draft.id}/submit`, { version: draft.version });

    expect(submitted).toMatchObject({ status: 'DATA_CHECK', integrationError: true });
    expect(await getRequest(request, client.token, draft.id)).toMatchObject({
      status: 'DATA_CHECK',
      integrationError: true,
    });
  });
});
