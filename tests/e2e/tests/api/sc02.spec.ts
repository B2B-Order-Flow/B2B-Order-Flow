import { expect, test } from '@playwright/test';
import { act, createDraft, demoPassword, get, getRequest, login, stageOf } from '../../lib/api';
import { claim, decide, finishNonOffer, type Route, type Sla } from '../../lib/workflow';

test.describe('SC-02 Заявка с дополнительными согласованиями', () => {
  test.skip(!demoPassword, 'Нужны стенд с профилем DEMO и переменная DEMO_PASSWORD');

  for (const rebuild of [false, true]) {
    const title = rebuild
      ? 'возврат юристом с пересборкой маршрута (A1 + A2)'
      : 'возврат юристом без смены маршрута (A1)';
    test(`${title}, до закрытия`, async ({ request }) => {
      const client = await login(request, 'n.fedorova');
      const manager = await login(request, 'a.smirnova');
      const tech = await login(request, 'p.orlov');
      const finance = await login(request, 's.belov');
      const lawyer = await login(request, 'e.volkova');
      const engineer = await login(request, 'a.lebedev');

      const draft = await test.step('Подача заявки и назначение менеджера', async () => {
        const created = await createDraft(request, client.token, {
          address: 'г. Екатеринбург, ул. Монтажников, 1',
          requestedSpeedMbps: 500,
          contactName: 'Наталья Фёдорова',
          contractPreference: 'CLIENT_FORM',
          clientComment: 'Просим скидку на подключение склада',
        });
        expect(created.status).toBe('DRAFT');
        const sent = await act(request, client.token, `/requests/${created.id}/submit`, { version: created.version });
        expect(sent.status).toBe('WITH_MANAGER');
        expect(await getRequest(request, manager.token, created.id)).toMatchObject({
          managerId: manager.userId,
          companyName: 'ООО «Логистик Плюс»',
          createdBy: client.userId,
          segment: 'LARGE',
          isGovCustomer: false,
          debtAmount: '0.00',
          integrationError: false,
          requestedSpeedMbps: 500,
          contractPreference: 'CLIENT_FORM',
        });
        return created;
      });

      const path = `/requests/${draft.id}`;
      const card = () => getRequest(request, manager.token, draft.id);
      const route = () => get<Route>(request, manager.token, `${path}/route`);
      const legalTimer = async (stageId: string) => {
        const sla = await get<Sla>(request, manager.token, `${path}/sla`);
        return sla.timers.find((timer) => timer.stageId === stageId && timer.kind === 'STAGE_SLA');
      };

      const originalRoute =
        await test.step('ТВ открывает параллельные юридическое и финансовое согласования', async () => {
          const terms = await act(request, manager.token, `${path}/commercial-terms`, {
            tariffType: 'INDIVIDUAL',
            discountPercent: '15.00',
            contractType: 'CLIENT_FORM',
            version: (await card()).version,
          });
          expect(terms.status).toBe('TECH_CHECK');
          const taken = await claim(request, tech.token, stageOf(terms, 'TECH_CHECK'));
          await act(request, tech.token, `/stages/${taken.id}/tech-result`, {
            result: 'AVAILABLE',
            version: taken.version,
          });
          const approval = await card();
          expect(approval.status).toBe('IN_APPROVAL');
          for (const type of ['LEGAL_APPROVAL', 'FINANCE_APPROVAL']) {
            expect(stageOf(approval, type).status).toBe('QUEUED');
          }
          const original = await route();
          expect(original.stages).toEqual(
            expect.arrayContaining([
              expect.objectContaining({ type: 'LEGAL_APPROVAL', wave: 1 }),
              expect.objectContaining({ type: 'FINANCE_APPROVAL', wave: 1 }),
            ]),
          );
          return original;
        });

      await test.step('После решения финансов юрист возвращает заявку, SLA встаёт на паузу', async () => {
        const financeStage = await claim(request, finance.token, stageOf(await card(), 'FINANCE_APPROVAL'));
        await decide(request, finance.token, financeStage, 'APPROVE');
        expect((await card()).status).toBe('IN_APPROVAL');
        const legalStage = await claim(request, lawyer.token, stageOf(await card(), 'LEGAL_APPROVAL'));
        const comment = 'Нужен протокол разногласий по п. 5.2';
        await decide(request, lawyer.token, legalStage, 'RETURN', comment);
        const returned = await card();
        expect(returned.status).toBe('REWORK');
        expect(stageOf(returned, 'LEGAL_APPROVAL').status).toBe('RETURNED');
        expect(stageOf(returned, 'FINANCE_APPROVAL')).toMatchObject({ id: financeStage.id, status: 'DONE' });
        expect((await getRequest(request, client.token, draft.id)).status).toBe('REWORK');
        const paused = await legalTimer(legalStage.id);
        expect(paused).toMatchObject({ status: 'PAUSED', pause: { reasonCode: 'REWORK' } });

        if (rebuild) {
          await act(
            request,
            manager.token,
            `${path}/data`,
            {
              tariffType: 'STANDARD',
              discountPercent: null,
              version: returned.version,
            },
            'PATCH',
          );
        }

        await test.step('Повторная отправка возобновляет этап юриста', async () => {
          const resubmitted = await act(request, manager.token, `${path}/resubmit`, {
            version: (await card()).version,
          });
          expect(resubmitted.status).toBe('IN_APPROVAL');
          const legal = stageOf(await card(), 'LEGAL_APPROVAL');
          expect(legal).toMatchObject({ id: legalStage.id, status: 'IN_PROGRESS' });
          expect(await legalTimer(legal.id)).toMatchObject({ id: paused?.id, status: 'RUNNING' });
          const currentRoute = await route();
          expect(currentRoute.routeVersion).toBe(originalRoute.routeVersion + Number(rebuild));
          expect(currentRoute.stages.some((stage) => stage.type === 'FINANCE_APPROVAL')).toBe(!rebuild);
          if (!rebuild) {
            expect(stageOf(await card(), 'FINANCE_APPROVAL')).toMatchObject({ id: financeStage.id, status: 'DONE' });
          }
          await decide(request, lawyer.token, legal, 'APPROVE');
        });
      });

      await test.step('Договор, монтаж, активация и закрытие', async () => {
        const actions = await finishNonOffer(
          request,
          draft.id,
          { client: client.token, manager: manager.token, engineer: engineer.token },
          ['INSTALLATION'],
        );
        expect(actions).toEqual(expect.arrayContaining(['APPROVAL_RETURNED', 'REQUEST_REWORK_RESUBMITTED']));
        if (rebuild) expect(actions).toContain('ROUTE_REBUILT');
        else expect(actions).not.toContain('ROUTE_REBUILT');
      });
    });
  }
});
