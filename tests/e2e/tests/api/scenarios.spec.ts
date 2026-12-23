import { expect, test } from '@playwright/test';
import { act, createDraft, demoPassword, getRequest, login, stageOf } from '../../lib/api';
import { claim } from '../../lib/workflow';

// Заготовки оставшихся сквозных тестов из docs/qa/qa-strategy.md, раздел 3.
// Реализованные маршруты SC-01, SC-02 и SC-03 проверяются в отдельных файлах.

interface Scenario {
  id: string;
  title: string;
  data: string; // организация или условие из сида
}

const scenarios: Scenario[] = [
  { id: 'SC-00', title: 'Регистрация компании и подтверждение администратором', data: 'ООО «Вектор»' },
  { id: 'SC-00 A1', title: 'Отказ в регистрации: ИНН не найден в справочнике', data: 'ООО «Фантом»' },
  { id: 'SC-03 A1', title: 'Отклонение руководителем', data: 'АО «Агрохолдинг Заря»' },
  { id: 'EC-03', title: 'Задолженность добавляет финансовое согласование', data: 'ООО «Северторг»' },
  { id: 'EC-04', title: 'Стройка у стандартной заявки: CAPEX 300 000 и 800 000', data: 'заявка уровня SC-01' },
  { id: 'EC-05', title: 'Отклонение одного из параллельных согласований', data: 'ООО «Логистик Плюс»' },
  {
    id: 'EC-07',
    title: 'Нарушение SLA этапа: предупреждение, нарушение, эскалация',
    data: 'сид с таймером, профиль DEMO',
  },
  { id: 'EC-17', title: 'Удалённый сотрудник теряет доступ', data: 'сид' },
  { id: 'EC-18', title: 'Менеджер не согласует свою заявку', data: 'сид' },
  { id: 'EC-20', title: 'Отказ клиента после начала работ', data: 'сид, заявка со стройкой' },
];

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
    expect((await getRequest(request, client.token, req.id)).status).toBe('REJECTED');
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

test.describe('Сквозные сценарии', () => {
  for (const s of scenarios) {
    test.fixme(`${s.id}: ${s.title} [${s.data}]`, async () => {
      // TODO: реализовать проверку сценария через API
    });
  }
});
