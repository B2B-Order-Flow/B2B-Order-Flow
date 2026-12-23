import { expect, test } from '@playwright/test';
import { act, createDraft, demoPassword, get, getRequest, login, stageOf, type Stage } from '../../lib/api';
import { downloadExport } from '../../lib/exports';
import { claim, decide, finishNonOffer, type Route } from '../../lib/workflow';

test.describe('SC-03 Крупная заявка со стройкой', () => {
  test.skip(!demoPassword, 'Нужны стенд с профилем DEMO и переменная DEMO_PASSWORD');

  test('профильная и управленческая волны, стройка и закрытие', async ({ request }) => {
    test.setTimeout(90_000);
    const client = await login(request, 'i.pavlova');
    const manager = await login(request, 'a.smirnova');
    const tech = await login(request, 'p.orlov');
    const procurement = await login(request, 'o.zaitseva');
    const finance = await login(request, 's.belov');
    const lawyer = await login(request, 'e.volkova');
    const head = await login(request, 'm.gromov');
    const engineer = await login(request, 'a.lebedev');

    const draft = await createDraft(request, client.token, {
      address: 'Свердловская область, логистический центр Заря',
      requestedSpeedMbps: 1000,
      contactName: 'Ирина Павлова',
      contractPreference: 'CLIENT_FORM',
    });
    expect(draft.status).toBe('DRAFT');
    const coordinator = await login(request, 'm.kovaleva');
    const card = () => getRequest(request, coordinator.token, draft.id);
    const path = `/requests/${draft.id}`;
    const route = () => get<Route>(request, coordinator.token, `${path}/route`);
    const headQueueItems = async () => {
      const all: Array<Stage & { requestId: string }> = [];
      let totalPages = 1;
      for (let page = 0; page < totalPages; page += 1) {
        const result = await get<{
          content: typeof all;
          page: { totalPages: number };
        }>(request, head.token, `/stages?queueRole=B2B_HEAD&status=QUEUED&page=${page}&size=100`);
        all.push(...result.content);
        totalPages = result.page.totalPages;
      }
      return all;
    };

    await test.step('Менеджер берёт заявку без закреплённого менеджера в CRM', async () => {
      const sent = await act(request, client.token, `${path}/submit`, { version: draft.version });
      expect(sent.status).toBe('DATA_CHECK');
      const queued = await card();
      expect(queued).toMatchObject({ integrationError: false, segment: 'STRATEGIC' });
      expect(queued.managerId ?? null).toBeNull();

      const claimed = await act(request, manager.token, `${path}/claim`, { version: queued.version });
      expect(claimed).toMatchObject({ status: 'WITH_MANAGER', managerId: manager.userId });
      const terms = await act(request, manager.token, `${path}/commercial-terms`, {
        tariffType: 'INDIVIDUAL',
        discountPercent: '10.00',
        contractType: 'CLIENT_FORM',
        version: claimed.version,
      });
      expect(terms.status).toBe('TECH_CHECK');
      const preliminary = (await route()).stages;
      expect(preliminary).toEqual(
        expect.arrayContaining([
          expect.objectContaining({ type: 'LEGAL_APPROVAL', wave: 1 }),
          expect.objectContaining({ type: 'FINANCE_APPROVAL', wave: 1 }),
          expect.objectContaining({
            type: 'MGMT_APPROVAL',
            wave: 2,
            requiredByRules: expect.arrayContaining(['R-07']),
          }),
        ]),
      );
      expect(preliminary.some((stage) => stage.type === 'PROCUREMENT_APPROVAL')).toBe(false);
    });

    await test.step('После ТВ со стройкой появляются закупки и первая волна согласований', async () => {
      const taken = await claim(request, tech.token, stageOf(await card(), 'TECH_CHECK'));
      await act(request, tech.token, `/stages/${taken.id}/tech-result`, {
        result: 'WITH_CONSTRUCTION',
        capex: '1200000.00',
        constructionDays: 30,
        version: taken.version,
      });
      const pending = await card();
      expect(pending).toMatchObject({
        status: 'IN_APPROVAL',
        requestClass: 'LARGE',
        capex: '1200000.00',
        constructionDays: 30,
      });
      const plan = await route();
      for (const type of ['PROCUREMENT_APPROVAL', 'FINANCE_APPROVAL', 'LEGAL_APPROVAL']) {
        expect(stageOf(pending, type).status).toBe('QUEUED');
        expect(plan.stages).toContainEqual(expect.objectContaining({ type, wave: 1 }));
      }
      expect(plan.stages).toContainEqual(expect.objectContaining({ type: 'MGMT_APPROVAL', wave: 2 }));
      expect(pending.stages?.some((stage) => stage.type === 'MGMT_APPROVAL')).toBe(false);
    });

    await test.step('Руководитель согласует только после трёх профильных решений', async () => {
      const profileDecisions = [
        ['PROCUREMENT_APPROVAL', procurement.token],
        ['FINANCE_APPROVAL', finance.token],
        ['LEGAL_APPROVAL', lawyer.token],
      ] as const;
      for (const [type, token] of profileDecisions) {
        const before = await card();
        expect(before.status).toBe('IN_APPROVAL');
        expect(before.stages?.some((stage) => stage.type === 'MGMT_APPROVAL')).toBe(false);
        const taken = await claim(request, token, stageOf(before, type));
        expect((await headQueueItems()).some((item) => item.requestId === draft.id)).toBe(false);
        await decide(request, token, taken, 'APPROVE');
        expect(stageOf(await card(), type).status).toBe('DONE');
      }
      const management = stageOf(await card(), 'MGMT_APPROVAL');
      expect(management.status).toBe('QUEUED');
      const queuedManagement = (await headQueueItems()).find(
        (item) => item.requestId === draft.id && item.type === 'MGMT_APPROVAL',
      );
      expect(queuedManagement).toMatchObject({ id: management.id, status: 'QUEUED' });
      const taken = await claim(request, head.token, queuedManagement!);
      expect((await headQueueItems()).some((item) => item.requestId === draft.id)).toBe(false);
      await decide(request, head.token, taken, 'APPROVE');
      expect((await card()).status).toBe('CONTRACT_SIGNING');
    });

    await test.step('Договор, стройка, монтаж, активация и закрытие', async () => {
      await finishNonOffer(
        request,
        draft.id,
        { client: client.token, manager: manager.token, engineer: engineer.token },
        ['CONSTRUCTION', 'INSTALLATION'],
      );
    });

    await test.step('CSV архива включает закрытую заявку и исключает черновик', async () => {
      const unsubmitted = await createDraft(request, client.token);
      expect(unsubmitted.status).toBe('DRAFT');
      expect(unsubmitted.number).toBeTruthy();

      const { file } = await downloadExport(request, client.token, { format: 'CSV', filters: {} });
      expect(file).toBeTruthy();
      // CSV может содержать переносы строк и точки с запятой внутри полей в кавычках.
      const [, ...rows] = (await file.text())
        .replace(/"(?:[^"]|"")*"/g, '""')
        .split(/\r?\n/)
        .map((row) => row.split(';', 2));

      expect(rows).toContainEqual([draft.number, 'CLOSED']);
      expect(rows.map(([number]) => number)).not.toContain(unsubmitted.number);
    });
  });
});
