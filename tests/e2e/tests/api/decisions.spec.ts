import { expect, test } from '@playwright/test';
import { act, createDraft, demoPassword, get, getRequest, login, stageOf } from '../../lib/api';
import { claim, createLargeRequestAtManagement, type Route } from '../../lib/workflow';

test.describe('Отклонения и динамический маршрут', () => {
  test.skip(!demoPassword, 'Нужны стенд с профилем DEMO и переменная DEMO_PASSWORD');

  test('SC-03 A1 руководитель отклоняет после профильных согласований', async ({ request }) => {
    const scenario = await createLargeRequestAtManagement(request);
    const { client, manager, draft } = scenario;
    const head = await login(request, 'm.gromov');
    const card = () => getRequest(request, manager.token, draft.id);

    const management = await claim(request, head.token, scenario.management);
    await act(request, head.token, `/stages/${management.id}/decision`, {
      decision: 'REJECT',
      reasonCode: 'OTHER',
      comment: 'Окупаемость больше 5 лет',
      version: management.version,
    });

    expect((await card()).status).toBe('REJECTED');
    expect((await getRequest(request, client.token, draft.id)).status).toBe('REJECTED');
  });

  test('EC-03 долг добавляет финансовое согласование', async ({ request }) => {
    const client = await login(request, 'owner.severtorg');
    const manager = await login(request, 'a.smirnova');
    const draft = await createDraft(request, client.token);
    const submitted = await act(request, client.token, `/requests/${draft.id}/submit`, { version: draft.version });
    expect(submitted.status).toBe('WITH_MANAGER');
    expect(await getRequest(request, manager.token, draft.id)).toMatchObject({ debtAmount: '45000.00' });

    const terms = await act(request, manager.token, `/requests/${draft.id}/commercial-terms`, {
      tariffType: 'STANDARD',
      discountPercent: null,
      contractType: 'OFFER',
      version: submitted.version,
    });
    const route = await get<Route>(request, manager.token, `/requests/${draft.id}/route`);

    expect(terms.status).toBe('TECH_CHECK');
    expect(route.stages).toContainEqual(expect.objectContaining({ type: 'FINANCE_APPROVAL', wave: 1 }));
    expect(route.stages.some((stage) => stage.type === 'LEGAL_APPROVAL')).toBe(false);
  });

  for (const capex of ['300000.00', '800000.00']) {
    test(`EC-04 стройка пересобирает маршрут при CAPEX ${capex}`, async ({ request }) => {
      const client = await login(request, 'a.sokolov');
      const manager = await login(request, 'a.smirnova');
      const tech = await login(request, 'p.orlov');
      const draft = await createDraft(request, client.token);
      const path = `/requests/${draft.id}`;
      const submitted = await act(request, client.token, `${path}/submit`, { version: draft.version });
      const terms = await act(request, manager.token, `${path}/commercial-terms`, {
        tariffType: 'STANDARD',
        discountPercent: null,
        contractType: 'OFFER',
        version: submitted.version,
      });
      const initialRoute = await get<Route>(request, manager.token, `${path}/route`);
      expect(initialRoute.stages.some((stage) => stage.type === 'FINANCE_APPROVAL')).toBe(false);
      expect(initialRoute.stages.some((stage) => stage.type === 'PROCUREMENT_APPROVAL')).toBe(false);

      const techStage = await claim(request, tech.token, stageOf(terms, 'TECH_CHECK'));
      await act(request, tech.token, `/stages/${techStage.id}/tech-result`, {
        result: 'WITH_CONSTRUCTION',
        capex,
        constructionDays: 30,
        version: techStage.version,
      });

      const route = await get<Route>(request, manager.token, `${path}/route`);
      for (const type of ['FINANCE_APPROVAL', 'PROCUREMENT_APPROVAL']) {
        expect(route.stages).toContainEqual(expect.objectContaining({ type, wave: 1 }));
      }
      if (capex === '800000.00') {
        expect(route.stages).toContainEqual(expect.objectContaining({ type: 'MGMT_APPROVAL', wave: 2 }));
      }
      expect((await getRequest(request, manager.token, draft.id)).status).toBe('IN_APPROVAL');
      expect(route.stages.some((stage) => stage.type === 'MGMT_APPROVAL')).toBe(capex === '800000.00');
    });
  }

  test('EC-05 отклонение юристом отменяет незавершённое финансовое согласование', async ({ request }) => {
    const client = await login(request, 'n.fedorova');
    const manager = await login(request, 'a.smirnova');
    const tech = await login(request, 'p.orlov');
    const lawyer = await login(request, 'e.volkova');
    const draft = await createDraft(request, client.token, {
      requestedSpeedMbps: 500,
      contractPreference: 'CLIENT_FORM',
    });
    const path = `/requests/${draft.id}`;
    const card = () => getRequest(request, manager.token, draft.id);
    const submitted = await act(request, client.token, `${path}/submit`, { version: draft.version });
    const terms = await act(request, manager.token, `${path}/commercial-terms`, {
      tariffType: 'INDIVIDUAL',
      discountPercent: '15.00',
      contractType: 'CLIENT_FORM',
      version: submitted.version,
    });
    const techStage = await claim(request, tech.token, stageOf(terms, 'TECH_CHECK'));
    await act(request, tech.token, `/stages/${techStage.id}/tech-result`, {
      result: 'AVAILABLE',
      version: techStage.version,
    });

    const financeStage = stageOf(await card(), 'FINANCE_APPROVAL');
    expect(financeStage.status).toBe('QUEUED');
    const legalStage = await claim(request, lawyer.token, stageOf(await card(), 'LEGAL_APPROVAL'));
    await act(request, lawyer.token, `/stages/${legalStage.id}/decision`, {
      decision: 'REJECT',
      reasonCode: 'OTHER',
      comment: 'Клиент требует неограниченную ответственность оператора',
      version: legalStage.version,
    });

    expect(await card()).toMatchObject({ status: 'REJECTED' });
    expect((await card()).stages).toContainEqual(
      expect.objectContaining({ id: financeStage.id, type: 'FINANCE_APPROVAL', status: 'CANCELLED' }),
    );
    expect((await getRequest(request, client.token, draft.id)).status).toBe('REJECTED');
  });
});
