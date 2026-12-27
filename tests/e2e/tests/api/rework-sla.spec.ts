import { expect, test } from '@playwright/test';
import { act, createDraft, demoPassword, get, getRequest, login, stageOf } from '../../lib/api';
import { claim } from '../../lib/workflow';

interface StageSlaSummary {
  status: string;
  dueAt?: string;
  remainingMinutes?: number;
  overdue?: boolean;
}

interface StageTask {
  id: string;
  requestId: string;
  type: string;
  status: string;
  sla?: StageSlaSummary;
}

interface StagePage {
  content: StageTask[];
}

interface SlaTimer {
  id: string;
  stageId?: string;
  kind: string;
  status: string;
  normMinutes: number;
  startedAt: string;
  warnAt?: string;
  dueAt?: string;
  escalateAt?: string;
  remainingSlaSeconds?: number;
}

interface RequestSla {
  timers: SlaTimer[];
}

interface Notice {
  eventType: string;
  requestId?: string;
  payload?: Record<string, unknown>;
}

interface NotificationPage {
  content: Notice[];
}

test.describe('Регрессии возврата с ТВ и SLA', () => {
  test.skip(!demoPassword, 'Нужны отдельный DEMO-стенд и переменная DEMO_PASSWORD');

  test('сверяет SLA TECH_CHECK в задачах и уведомления T09b (#97, #98, #99)', async ({ request }) => {
    const client = await login(request, 'n.fedorova');
    const manager = await login(request, 'a.smirnova');
    const technician = await login(request, 'p.orlov');

    const draft = await createDraft(request, client.token, {
      address: 'г. Екатеринбург, ул. Монтажников, 1',
      contractPreference: 'CLIENT_FORM',
      clientComment: 'Регрессионная проверка возврата на доработку',
    });
    const submitted = await act(request, client.token, `/requests/${draft.id}/submit`, { version: draft.version });
    const terms = await act(request, manager.token, `/requests/${draft.id}/commercial-terms`, {
      tariffType: 'STANDARD',
      contractType: 'CLIENT_FORM',
      discountPercent: '15.00',
      version: submitted.version,
    });
    expect(terms.status).toBe('TECH_CHECK');

    const queuedTechStage = stageOf(terms, 'TECH_CHECK');
    const claimedTechStage = await claim(request, technician.token, queuedTechStage);

    // #97: в «Моих задачах» сверяем SLA с нормативным таймером заявки.
    const myStages = await get<StagePage>(request, technician.token, '/stages/my?page=0&size=100');
    const myTechStage = myStages.content.find((stage) => stage.id === claimedTechStage.id);
    expect.soft(myTechStage, '#97').toBeTruthy();
    expect.soft(myTechStage?.sla, '#97').toBeDefined();

    const requestSla = await get<RequestSla>(request, manager.token, `/requests/${draft.id}/sla`);
    const timer = requestSla.timers.find((item) => item.stageId === claimedTechStage.id && item.kind === 'STAGE_SLA');
    expect.soft(timer, '#97').toBeTruthy();
    if (timer) {
      expect.soft(timer, '#97').toMatchObject({ status: 'RUNNING', stageId: claimedTechStage.id });
      if (myTechStage?.sla) {
        expect.soft(myTechStage.sla, '#97').toMatchObject({
          status: timer.status,
          dueAt: timer.dueAt,
          overdue: false,
        });
        if (typeof myTechStage.sla.remainingMinutes === 'number' && typeof timer.remainingSlaSeconds === 'number') {
          expect
            .soft(Math.abs(myTechStage.sla.remainingMinutes - Math.ceil(timer.remainingSlaSeconds / 60)), '#97')
            .toBeLessThanOrEqual(1);
        } else {
          expect.soft(myTechStage.sla.remainingMinutes, '#97').toBeDefined();
        }
      }

      // docs/system/sla.md §5.2. В DEMO время идёт без перерывов, доли минуты важны.
      const normMs = timer.normMinutes * 60_000;
      expect.soft(normMs, '#99 норматив').toBeGreaterThan(0);
      const startedAt = Date.parse(timer.startedAt);
      for (const [field, fraction] of [
        ['warnAt', 0.75],
        ['dueAt', 1],
        ['escalateAt', 1.5],
      ] as const) {
        const elapsed = Date.parse(timer[field] ?? '') - startedAt;
        expect.soft(elapsed, `#99 ${field}`).toBe(fraction * normMs);
      }
    }

    const returnComment = 'Уточните скорость и уберите скидку';
    await act(request, technician.token, `/stages/${claimedTechStage.id}/return`, {
      comment: returnComment,
      version: claimedTechStage.version,
    });
    expect((await getRequest(request, manager.token, draft.id)).status).toBe('REWORK');

    const clientNotifications = await get<NotificationPage>(request, client.token, '/notifications?page=0&size=100');
    const managerNotifications = await get<NotificationPage>(request, manager.token, '/notifications?page=0&size=100');
    const reworkStatusChange = clientNotifications.content.find(
      (notice) =>
        notice.requestId === draft.id && notice.eventType === 'STATUS_CHANGED' && notice.payload?.status === 'REWORK',
    );
    expect.soft(reworkStatusChange, '#98').toBeTruthy();
    if (reworkStatusChange) {
      expect.soft(reworkStatusChange.payload?.status, '#98').toBe('REWORK');
      expect.soft(reworkStatusChange.payload, '#98').not.toHaveProperty('comment');
    }

    const managerTechReturn = managerNotifications.content.find(
      (notice) => notice.requestId === draft.id && notice.eventType === 'TECH_RETURNED',
    );
    expect.soft(managerTechReturn, '#98').toBeTruthy();
    if (managerTechReturn) {
      expect.soft(managerTechReturn.payload, '#98').toMatchObject({ status: 'REWORK', comment: returnComment });
    }
  });
});
