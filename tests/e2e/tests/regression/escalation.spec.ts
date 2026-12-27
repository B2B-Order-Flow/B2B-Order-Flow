import { expect, test, type APIRequestContext } from '@playwright/test';
import { act, createDraft, demoPassword, get, login, stageOf } from '../../lib/api';
import { claim } from '../../lib/workflow';

interface Notice {
  eventType: string;
  requestId?: string;
  createdAt: string;
  payload?: Record<string, unknown>;
}

interface NotificationPage {
  content: Notice[];
}

async function notices(request: APIRequestContext, token: string, requestId: string, eventType: string) {
  const page = await get<NotificationPage>(request, token, '/notifications?page=0&size=100');
  return page.content.filter((notice) => notice.requestId === requestId && notice.eventType === eventType);
}

test.describe('EC-07 Предупреждение, нарушение и эскалация SLA', () => {
  test.skip(!demoPassword, 'Нужны отдельный DEMO-стенд и переменная DEMO_PASSWORD');

  test('отправляет события SLA назначенному исполнителю, координатору и руководителю', async ({ request }) => {
    test.setTimeout(9 * 60_000);

    const client = await login(request, 'a.sokolov');
    const manager = await login(request, 'a.smirnova');
    const technician = await login(request, 'p.orlov');
    const coordinator = await login(request, 'm.kovaleva');
    const head = await login(request, 'm.gromov');

    let draft = await createDraft(request, client.token, {
      address: `г. Екатеринбург, ул. Монтажников, ${Date.now() % 100_000}`,
      clientComment: 'Изолированная регрессия EC-07',
    });
    draft = await act(request, client.token, `/requests/${draft.id}/submit`, { version: draft.version });
    const terms = await act(request, manager.token, `/requests/${draft.id}/commercial-terms`, {
      tariffType: 'STANDARD',
      contractType: 'OFFER',
      version: draft.version,
    });
    const stage = await claim(request, technician.token, stageOf(terms, 'TECH_CHECK'));
    const sla = await get<{
      timers: {
        id: string;
        stageId?: string;
        kind: string;
        status: string;
        normMinutes: number;
        startedAt: string;
        warnAt?: string;
        dueAt?: string;
        escalateAt?: string;
        warnedAt?: string;
        breachedAt?: string;
        escalationLevel: number;
      }[];
    }>(request, manager.token, `/requests/${draft.id}/sla`);
    const timer = sla.timers.find((item) => item.stageId === stage.id && item.kind === 'STAGE_SLA');
    expect(timer, 'таймер этапа TECH_CHECK должен существовать').toBeTruthy();
    if (!timer) throw new Error('Таймер этапа TECH_CHECK не найден');
    expect(timer).toMatchObject({ status: 'RUNNING', normMinutes: 5, escalationLevel: 0 });
    const normMs = timer.normMinutes * 60_000;
    const startedAt = Date.parse(timer.startedAt);
    const schedule = [
      {
        eventType: 'SLA_WARNING',
        plannedAt: timer.warnAt,
        recipients: ['technician'],
        timerState: { warnedAt: true, breachedAt: false, escalationLevel: 0 },
      },
      {
        eventType: 'SLA_BREACH',
        plannedAt: timer.dueAt,
        recipients: ['technician', 'coordinator'],
        timerState: { warnedAt: true, breachedAt: true, escalationLevel: 1 },
      },
      {
        eventType: 'SLA_ESCALATION',
        plannedAt: timer.escalateAt,
        recipients: ['coordinator', 'head'],
        timerState: { warnedAt: true, breachedAt: true, escalationLevel: 2 },
      },
    ] as const;
    expect(Date.parse(timer.warnAt ?? '') - startedAt).toBe(0.75 * normMs);
    expect(Date.parse(timer.dueAt ?? '') - startedAt).toBe(normMs);
    expect(Date.parse(timer.escalateAt ?? '') - startedAt).toBe(1.5 * normMs);

    const actors = {
      technician: technician.token,
      coordinator: coordinator.token,
      head: head.token,
      client: client.token,
      manager: manager.token,
    };
    const expectedRecipients = ['technician', 'coordinator', 'head', 'client', 'manager'] as const;
    for (const event of schedule) {
      const plannedAt = Date.parse(event.plannedAt ?? '');
      // До планового срока опрашивать систему не нужно. Раннюю доставку выдаст createdAt.
      await new Promise((resolve) => setTimeout(resolve, Math.max(0, plannedAt - Date.now())));
      await expect
        .poll(async () => (await notices(request, actors[event.recipients[0]], draft.id, event.eventType)).length, {
          timeout: 20_000,
          intervals: [1_000],
        })
        .toBe(1);

      for (const recipient of expectedRecipients) {
        const received = await notices(request, actors[recipient], draft.id, event.eventType);
        expect(received, `${event.eventType}: получатель ${recipient}`).toHaveLength(
          event.recipients.some((expected) => expected === recipient) ? 1 : 0,
        );
        for (const notice of received) {
          const delay = Date.parse(notice.createdAt) - plannedAt;
          expect(delay, `${event.eventType}: задержка создания уведомления`).toBeGreaterThanOrEqual(0);
          expect(delay, `${event.eventType}: задержка создания уведомления`).toBeLessThanOrEqual(10_000);
          expect(notice.payload?.stageId).toBe(stage.id);
        }
      }

      const refreshed = await get<typeof sla>(request, manager.token, `/requests/${draft.id}/sla`);
      const currentTimer = refreshed.timers.find((item) => item.id === timer.id);
      expect(currentTimer, 'таймер должен оставаться доступен в API').toBeTruthy();
      expect(currentTimer).toMatchObject({ escalationLevel: event.timerState.escalationLevel });
      if (event.timerState.warnedAt) expect(currentTimer?.warnedAt).toBeTruthy();
      if (event.timerState.breachedAt) expect(currentTimer?.breachedAt).toBeTruthy();
    }
  });
});
