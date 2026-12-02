import { act, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import { queryKeys } from './api/endpoints';
import type { CancellationRequestView, RequestView, Role, UserView } from './api/types';
import { cancelMethods, sumMoney } from './lib/cancellation';
import { sessionStore } from './session/storage';
import { texts } from './texts/ru';
import { jsonResponse, mockApi, renderApp } from './test/utils';

// Отмена заявки (status-model.md §6.2–6.3, T19–T22): формы клиента, менеджера, финансового контролёра, руководителя.

const t = texts.cancellation;

const person = (id: string, roles: Role[]): UserView => ({
  id,
  login: id,
  fullName: 'Анна Смирнова',
  email: `${id}@example.test`,
  operatorRoles: roles as UserView['operatorRoles'],
});
const client: UserView = {
  ...person('u-client', []),
  companyRoles: ['CLIENT_OWNER'],
  companies: [{ id: 'c-1', name: 'ООО «Логистик Плюс»', status: 'ACTIVE' }],
};
const manager = person('u-manager', ['SALES_MANAGER']);
const finance = person('u-finance', ['FINANCE_CONTROLLER']);
const head = person('u-head', ['B2B_HEAD']);

const request = (patch: Partial<RequestView> = {}): RequestView => ({
  id: 'r-1',
  number: 'REQ-2026-000160',
  companyId: 'c-1',
  companyName: 'ООО «Логистик Плюс»',
  status: 'IN_EXECUTION',
  commitmentLevel: 2,
  version: 8,
  managerId: 'u-manager',
  createdAt: '2026-11-20T09:00:00Z',
  submittedAt: '2026-11-20T09:00:00Z',
  address: 'склад, ул. Складская, д. 5',
  stages: [],
  ...patch,
});

const cancellation = (patch: Partial<CancellationRequestView> = {}): CancellationRequestView => ({
  id: 'x-1',
  requestId: 'r-1',
  requestStatus: 'CANCEL_REQUESTED',
  initiator: 'CLIENT',
  method: 'AGREEMENT',
  levelAtRequest: 2,
  status: 'OPEN',
  reasonCode: 'CLIENT_PLANS_CHANGED',
  requestedAt: '2026-11-30T09:00:00Z',
  termsReady: false,
  version: 3,
  ...patch,
});

const page = <T,>(content: T[]) => ({
  content,
  page: { number: 0, size: 20, totalElements: content.length, totalPages: 1 },
});
const reasons = {
  name: 'cancel-reasons',
  items: [
    { code: 'CLIENT_PLANS_CHANGED', title: 'Изменились планы компании', party: 'CLIENT', requiresComment: false },
    { code: 'CLIENT_OTHER', title: 'Другая причина клиента', party: 'CLIENT', requiresComment: true },
    { code: 'DUPLICATE', title: 'Дубль заявки', party: 'OPERATOR', requiresComment: false },
    { code: 'CONNECTION_IMPOSSIBLE', title: 'Подключение невозможно', party: 'OPERATOR', requiresComment: false },
  ],
};

let rendered: ReturnType<typeof renderApp>;
/** Запрос на отмену обновился сам, пока открыто окно. */
const refreshCancellation = () =>
  act(() => rendered.queryClient.invalidateQueries({ queryKey: queryKeys.cancellations('r-1') }));

function open(
  role: Role,
  user: UserView,
  view: RequestView,
  items: CancellationRequestView[] = [],
  extra: Parameters<typeof mockApi>[0] = {},
) {
  sessionStore.setToken('jwt', 28800);
  sessionStore.setActiveRole(role);
  const fetchMock = mockApi({
    'GET /me': () => jsonResponse(200, user),
    'GET /requests/r-1': () => jsonResponse(200, view),
    'GET /requests/r-1/history': () => jsonResponse(200, page([])),
    'GET /requests/r-1/sla': () => jsonResponse(200, { requestId: 'r-1', timers: [], pauses: [] }),
    'GET /requests/r-1/cancellation-requests': () => jsonResponse(200, page(items)),
    'GET /dictionaries/cancel-reasons': () => jsonResponse(200, reasons),
    ...extra,
  });
  rendered = renderApp('/requests/r-1');
  return fetchMock;
}

const posts = (fetchMock: ReturnType<typeof mockApi>, suffix: string) =>
  fetchMock.mock.calls.filter(([url, init]) => String(url).endsWith(suffix) && init?.method === 'POST');
const bodies = (fetchMock: ReturnType<typeof mockApi>, suffix: string) =>
  posts(fetchMock, suffix).map(([, init]) => JSON.parse(String(init!.body)));
const header = (init: RequestInit | undefined, name: string) => new Headers(init?.headers).get(name);

const optionsOf = (testId: string) =>
  within(screen.getByTestId(testId))
    .getAllByRole('option')
    .map((option) => option.getAttribute('value'));

describe('Матрица способов отмены (status-model.md §6.3)', () => {
  const at = (commitmentLevel: number, status: RequestView['status'] = 'IN_EXECUTION') =>
    request({ commitmentLevel, status });

  it.each([
    ['CLIENT_OWNER', [['UNILATERAL'], ['UNILATERAL'], ['AGREEMENT'], []]],
    ['CLIENT_REQUESTER', [['UNILATERAL'], ['UNILATERAL'], ['AGREEMENT'], []]],
    ['SALES_MANAGER', [['UNILATERAL'], ['UNILATERAL', 'AGREEMENT'], ['AGREEMENT'], []]],
    ['COORDINATOR', [['UNILATERAL'], [], [], []]],
    ['ENGINEER', [[], [], [], []]],
    ['CLIENT_ADMIN', [[], [], [], []]],
  ] as [Role, string[][]][])('%s по уровням 0–3', (role, expected) => {
    expect([0, 1, 2, 3].map((level) => cancelMethods(at(level), role, 'u-manager'))).toEqual(expected);
  });

  it('чужой менеджер, завершённая, отменяемая и активированная заявка — отменить нельзя', () => {
    expect(cancelMethods(at(0), 'SALES_MANAGER', 'u-other')).toEqual([]);
    for (const status of ['DRAFT', 'ACTIVATED', 'CANCEL_REQUESTED', 'CLOSED', 'REJECTED', 'CANCELLED'] as const) {
      expect(cancelMethods(at(0, status), 'CLIENT_OWNER', 'u-client')).toEqual([]);
    }
  });

  it('сумма позиций считается без ошибок округления', () => {
    expect(sumMoney(['0.10', '0.20'])).toBe('0.30');
    expect(sumMoney(['1200000.00', '0.05'])).toBe('1200000.05');
    expect(sumMoney([])).toBe('0.00');
  });
});

describe('Односторонняя отмена (T19)', () => {
  it('клиент: причины своей стороны, комментарий — где требует справочник, без пустого comment', async () => {
    const fetchMock = open('CLIENT_OWNER', client, request({ status: 'TECH_CHECK', commitmentLevel: 0 }), [], {
      'POST /requests/r-1/cancel': () =>
        jsonResponse(200, request({ status: 'CANCELLED', commitmentLevel: 0, version: 9 })),
    });
    const user = userEvent.setup();

    await user.click(await screen.findByTestId('action-cancel'));
    await screen.findByText('Изменились планы компании');
    expect(optionsOf('cancel-reason')).toEqual(['', 'CLIENT_PLANS_CHANGED', 'CLIENT_OTHER']);

    await user.click(screen.getByTestId('action-cancel-confirm'));
    expect(screen.getByText(texts.common.required)).toBeInTheDocument();

    await user.selectOptions(screen.getByTestId('cancel-reason'), 'CLIENT_OTHER');
    await user.click(screen.getByTestId('action-cancel-confirm'));
    expect(posts(fetchMock, '/cancel')).toHaveLength(0);

    await user.selectOptions(screen.getByTestId('cancel-reason'), 'CLIENT_PLANS_CHANGED');
    await user.click(screen.getByTestId('action-cancel-confirm'));
    expect(await screen.findByText(t.cancelled)).toBeInTheDocument();
    expect(bodies(fetchMock, '/cancel')).toEqual([{ reasonCode: 'CLIENT_PLANS_CHANGED', version: 8 }]);
  });

  it('координатор на уровне 0 видит причины оператора', async () => {
    open('COORDINATOR', person('u-co', ['COORDINATOR']), request({ status: 'WITH_MANAGER', commitmentLevel: 0 }));
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-cancel'));
    await screen.findByText('Дубль заявки');
    expect(optionsOf('cancel-reason')).toEqual(['', 'DUPLICATE', 'CONNECTION_IMPOSSIBLE']);
  });

  it('без справочника остаётся «Другая причина» своей стороны с обязательным комментарием', async () => {
    const fetchMock = open('CLIENT_OWNER', client, request({ status: 'TECH_CHECK', commitmentLevel: 0 }), [], {
      'GET /dictionaries/cancel-reasons': () => jsonResponse(503, { code: 'CORE_UNAVAILABLE', retryable: true }),
      'POST /requests/r-1/cancel': () => jsonResponse(200, request({ status: 'CANCELLED' })),
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-cancel'));
    await screen.findByText(texts.reasons.other);
    await user.selectOptions(screen.getByTestId('cancel-reason'), 'CLIENT_OTHER');
    await user.click(screen.getByTestId('action-cancel-confirm'));
    expect(posts(fetchMock, '/cancel')).toHaveLength(0);
    await user.type(screen.getByTestId('cancel-comment'), 'Закрываем офис');
    await user.click(screen.getByTestId('action-cancel-confirm'));
    await waitFor(() =>
      expect(bodies(fetchMock, '/cancel')).toEqual([
        { reasonCode: 'CLIENT_OTHER', comment: 'Закрываем офис', version: 8 },
      ]),
    );
  });

  it('CANCEL_METHOD_NOT_ALLOWED: понятный текст, заявка перечитана, способ меняется на соглашение', async () => {
    let level = 1;
    open('CLIENT_OWNER', client, request(), [], {
      'GET /requests/r-1': () => jsonResponse(200, request({ commitmentLevel: level })),
      'POST /requests/r-1/cancel': () => {
        level = 2;
        return jsonResponse(409, { code: 'CANCEL_METHOD_NOT_ALLOWED', retryable: false });
      },
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-cancel'));
    await screen.findByText('Изменились планы компании');
    await user.selectOptions(screen.getByTestId('cancel-reason'), 'CLIENT_PLANS_CHANGED');
    await user.click(screen.getByTestId('action-cancel-confirm'));
    expect(await screen.findByText(texts.errors.CANCEL_METHOD_NOT_ALLOWED!)).toBeInTheDocument();
    expect(await screen.findByText(t.requestTitle)).toBeInTheDocument();
    expect(screen.getByTestId('cancel-reason')).toHaveValue('CLIENT_PLANS_CHANGED');
  });
});

describe('Запрос на отмену по соглашению (T20)', () => {
  it('менеджер на уровне 1 выбирает способ: по инициативе оператора уходит запрос, а не отмена', async () => {
    const fetchMock = open('SALES_MANAGER', manager, request({ commitmentLevel: 1 }), [], {
      'POST /requests/r-1/cancellation-requests': () => jsonResponse(201, cancellation({ initiator: 'OPERATOR' })),
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-cancel'));
    // Пока способ не выбран, неизвестно, чьи причины показывать
    expect(screen.getByTestId('cancel-reason')).toBeDisabled();
    await user.click(screen.getByTestId('action-cancel-confirm'));
    expect(screen.getByText(t.chooseMethod)).toBeInTheDocument();

    await user.click(screen.getByTestId('cancel-method-AGREEMENT'));
    await screen.findByText('Дубль заявки');
    expect(optionsOf('cancel-reason')).toEqual(['', 'DUPLICATE', 'CONNECTION_IMPOSSIBLE']);
    await user.selectOptions(screen.getByTestId('cancel-reason'), 'CONNECTION_IMPOSSIBLE');
    await user.click(screen.getByTestId('action-cancel-confirm'));
    expect(await screen.findByText(t.requested)).toBeInTheDocument();
    expect(posts(fetchMock, '/cancel')).toHaveLength(0);
    expect(bodies(fetchMock, '/cancellation-requests')).toEqual([{ reasonCode: 'CONNECTION_IMPOSSIBLE', version: 8 }]);
  });

  it('менеджер по просьбе клиента (EC-08) отменяет с причиной клиента, смена способа сбрасывает причину', async () => {
    const fetchMock = open('SALES_MANAGER', manager, request({ commitmentLevel: 1 }), [], {
      'POST /requests/r-1/cancel': () => jsonResponse(200, request({ status: 'CANCELLED', commitmentLevel: 1 })),
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-cancel'));
    await user.click(screen.getByTestId('cancel-method-AGREEMENT'));
    await screen.findByText('Дубль заявки');
    await user.selectOptions(screen.getByTestId('cancel-reason'), 'DUPLICATE');

    await user.click(screen.getByTestId('cancel-method-UNILATERAL'));
    expect(screen.getByTestId('cancel-reason')).toHaveValue('');
    expect(optionsOf('cancel-reason')).toEqual(['', 'CLIENT_PLANS_CHANGED', 'CLIENT_OTHER']);
    await user.selectOptions(screen.getByTestId('cancel-reason'), 'CLIENT_PLANS_CHANGED');
    await user.click(screen.getByTestId('action-cancel-confirm'));

    expect(await screen.findByText(t.cancelled)).toBeInTheDocument();
    expect(bodies(fetchMock, '/cancel')).toEqual([{ reasonCode: 'CLIENT_PLANS_CHANGED', version: 8 }]);
  });

  it('менеджер на уровне 0 отменяет по просьбе клиента с причинами клиента', async () => {
    open('SALES_MANAGER', manager, request({ status: 'TECH_CHECK', commitmentLevel: 0 }));
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-cancel'));
    await screen.findByText('Изменились планы компании');
    expect(optionsOf('cancel-reason')).toEqual(['', 'CLIENT_PLANS_CHANGED', 'CLIENT_OTHER']);
  });

  it('ключ идемпотентности: повтор того же — прежний, после правки — новый', async () => {
    const fetchMock = open('CLIENT_OWNER', client, request(), [], {
      'POST /requests/r-1/cancellation-requests': () =>
        jsonResponse(503, { code: 'CORE_UNAVAILABLE', retryable: true }),
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-cancel'));
    await screen.findByText('Изменились планы компании');
    await user.selectOptions(screen.getByTestId('cancel-reason'), 'CLIENT_PLANS_CHANGED');
    for (const count of [1, 2]) {
      await user.click(screen.getByTestId('action-cancel-confirm'));
      await waitFor(() => expect(posts(fetchMock, '/cancellation-requests')).toHaveLength(count));
      await waitFor(() => expect(screen.getByTestId('action-cancel-confirm')).toBeEnabled());
    }
    await user.type(screen.getByTestId('cancel-comment'), 'Переезд');
    await user.click(screen.getByTestId('action-cancel-confirm'));
    await waitFor(() => expect(posts(fetchMock, '/cancellation-requests')).toHaveLength(3));
    const keys = posts(fetchMock, '/cancellation-requests').map(([, init]) => header(init, 'Idempotency-Key'));
    expect(keys[0]).toBeTruthy();
    expect(keys[1]).toBe(keys[0]);
    expect(keys[2]).not.toBe(keys[0]);
  });
});

const frozen = (patch: Partial<RequestView> = {}) =>
  request({ status: 'CANCEL_REQUESTED', previousStatus: 'IN_EXECUTION', ...patch });
const costs = { costAmount: '45000.50', costBreakdown: [{ description: 'Кабель', amount: '45000.50' }] };

describe('Отмена клиентом после начала работ: затраты (EC-20)', () => {
  it('менеджер вводит позиции, сумма считается сама, версия — запроса, а не заявки', async () => {
    const fetchMock = open('SALES_MANAGER', manager, frozen(), [cancellation()], {
      'POST /cancellation-requests/x-1/costs': () => jsonResponse(200, cancellation({ ...costs, version: 4 })),
    });
    const user = userEvent.setup();
    expect(await screen.findByTestId('cancellation-step')).toHaveTextContent(t.step.operator.COSTS);
    expect(screen.queryByTestId('action-cancel')).not.toBeInTheDocument();

    await user.click(screen.getByTestId('action-cancellation-costs'));
    expect(screen.getAllByText(texts.common.required)).toHaveLength(2);

    await user.type(screen.getByTestId('cost-description-0'), 'Кабель');
    await user.type(screen.getByTestId('cost-amount-0'), '0,1');
    await user.click(screen.getByTestId('cost-add'));
    await user.type(screen.getByTestId('cost-description-1'), 'Выезд бригады');
    await user.type(screen.getByTestId('cost-amount-1'), '12 000,2');
    await user.click(screen.getByTestId('action-cancellation-costs'));

    expect(await screen.findByText(t.costsSaved)).toBeInTheDocument();
    expect(bodies(fetchMock, '/costs')).toEqual([
      {
        amount: '12000.30',
        breakdown: [
          { description: 'Кабель', amount: '0.10' },
          { description: 'Выезд бригады', amount: '12000.20' },
        ],
        version: 3,
      },
    ]);
  });

  it('длинное число не роняет форму: ошибка у позиции, запрос не уходит', async () => {
    const fetchMock = open('SALES_MANAGER', manager, frozen(), [cancellation()]);
    const user = userEvent.setup();
    await user.type(await screen.findByTestId('cost-description-0'), 'Кабель');
    await user.type(screen.getByTestId('cost-amount-0'), '1000000000000000000000');
    expect(screen.getByTestId('cost-total')).toHaveTextContent(t.totalTooBig);
    await user.click(screen.getByTestId('action-cancellation-costs'));
    expect(screen.getByText(texts.common.moneyTooBig)).toBeInTheDocument();
    expect(posts(fetchMock, '/costs')).toHaveLength(0);
  });

  it('сумма допустимых позиций больше предела — ошибка, после исправления запрос уходит', async () => {
    const fetchMock = open('SALES_MANAGER', manager, frozen(), [cancellation()], {
      'POST /cancellation-requests/x-1/costs': () => jsonResponse(200, cancellation({ ...costs, version: 4 })),
    });
    const user = userEvent.setup();
    await user.type(await screen.findByTestId('cost-description-0'), 'Кабель');
    await user.type(screen.getByTestId('cost-amount-0'), '999999999999,99');
    await user.click(screen.getByTestId('cost-add'));
    await user.type(screen.getByTestId('cost-description-1'), 'Выезд бригады');
    await user.type(screen.getByTestId('cost-amount-1'), '0,01');
    await user.click(screen.getByTestId('action-cancellation-costs'));
    expect(screen.getByTestId('cost-total')).toHaveTextContent(t.totalTooBig);
    expect(screen.queryByText(texts.common.moneyTooBig)).not.toBeInTheDocument();
    expect(posts(fetchMock, '/costs')).toHaveLength(0);

    await user.click(screen.getByTestId('cost-remove-1'));
    await user.click(screen.getByTestId('action-cancellation-costs'));
    await waitFor(() =>
      expect(bodies(fetchMock, '/costs')).toEqual([
        {
          amount: '999999999999.99',
          breakdown: [{ description: 'Кабель', amount: '999999999999.99' }],
          version: 3,
        },
      ]),
    );
  });

  describe('расчёт обновился, пока форма открыта (вторая вкладка)', () => {
    /** Сервер с проверкой версии: принимает расчёт только для текущей версии запроса. */
    function openCosts(start: CancellationRequestView) {
      const server = { item: start };
      const fetchMock = open('SALES_MANAGER', manager, frozen(), [], {
        'GET /requests/r-1/cancellation-requests': () => jsonResponse(200, page([server.item])),
        'POST /cancellation-requests/x-1/costs': (_url, init) => {
          const body = JSON.parse(String(init.body));
          if (body.version !== server.item.version) {
            return jsonResponse(409, { code: 'VERSION_CONFLICT', retryable: false });
          }
          server.item = {
            ...server.item,
            costAmount: body.amount,
            costBreakdown: body.breakdown,
            termsReady: false,
            version: body.version + 1,
          };
          return jsonResponse(200, server.item);
        },
      });
      return { server, fetchMock };
    }
    const fresh = cancellation({
      costAmount: '70000.00',
      costBreakdown: [{ description: 'Кабель и муфты', amount: '70000.00' }],
      version: 4,
    });

    it('конфликт показан до отправки, старые позиции не уходят с новой версией', async () => {
      const { server, fetchMock } = openCosts(cancellation(costs));
      const user = userEvent.setup();
      await user.click(await screen.findByTestId('action-cancellation-edit-costs'));
      await user.clear(screen.getByTestId('cost-amount-0'));
      await user.type(screen.getByTestId('cost-amount-0'), '50000');
      server.item = fresh;
      await refreshCancellation();

      expect(await screen.findByTestId('cancellation-costs-conflict')).toBeInTheDocument();
      expect(screen.getByTestId('cancellation-amount')).toHaveTextContent('70 000,00');
      expect(screen.getByTestId('cost-amount-0')).toHaveValue('50000');
      expect(screen.getByTestId('action-cancellation-costs')).toBeDisabled();
      await user.type(screen.getByTestId('cost-amount-0'), '{Enter}');
      expect(posts(fetchMock, '/costs')).toHaveLength(0);
    });

    it('форма открывается заново со свежими данными и сохраняет их с новой версией', async () => {
      const { server, fetchMock } = openCosts(cancellation(costs));
      const user = userEvent.setup();
      await user.click(await screen.findByTestId('action-cancellation-edit-costs'));
      server.item = fresh;
      await refreshCancellation();
      await user.click(await screen.findByTestId('action-cancellation-costs-reload'));

      expect(screen.queryByTestId('cancellation-costs-conflict')).not.toBeInTheDocument();
      expect(screen.getByTestId('cost-description-0')).toHaveValue('Кабель и муфты');
      expect(screen.getByTestId('cost-amount-0')).toHaveValue('70000,00');
      await user.click(screen.getByTestId('action-cancellation-costs'));
      expect(await screen.findByText(t.costsSaved)).toBeInTheDocument();
      expect(bodies(fetchMock, '/costs')).toEqual([
        { amount: '70000.00', breakdown: [{ description: 'Кабель и муфты', amount: '70000.00' }], version: 4 },
      ]);
      await waitFor(() => expect(screen.queryByTestId('cancellation-costs')).not.toBeInTheDocument());
    });

    it('обновление узнали только из 409: уходит версия открытия, затем показан конфликт', async () => {
      const { server, fetchMock } = openCosts(cancellation(costs));
      const user = userEvent.setup();
      await user.click(await screen.findByTestId('action-cancellation-edit-costs'));
      server.item = fresh;
      await user.click(screen.getByTestId('action-cancellation-costs'));
      expect(await screen.findByTestId('cancellation-costs-conflict')).toBeInTheDocument();
      expect(bodies(fetchMock, '/costs')).toEqual([expect.objectContaining({ amount: '45000.50', version: 3 })]);
    });

    it('первый расчёт: если его уже сохранили в другой вкладке, ввод не пропадает молча', async () => {
      const { server } = openCosts(cancellation());
      const user = userEvent.setup();
      await user.type(await screen.findByTestId('cost-description-0'), 'Выезд бригады');
      server.item = fresh;
      await refreshCancellation();
      expect(await screen.findByTestId('cancellation-costs-conflict')).toBeInTheDocument();
      expect(screen.getByTestId('cost-description-0')).toHaveValue('Выезд бригады');
    });

    it('собственное сохранение конфликтом не считается', async () => {
      openCosts(cancellation());
      const user = userEvent.setup();
      await user.type(await screen.findByTestId('cost-description-0'), 'Кабель');
      await user.type(screen.getByTestId('cost-amount-0'), '100');
      await user.click(screen.getByTestId('action-cancellation-costs'));
      expect(await screen.findByTestId('action-cancellation-edit-costs')).toBeInTheDocument();
      expect(screen.queryByTestId('cancellation-costs')).not.toBeInTheDocument();
      expect(screen.queryByTestId('cancellation-costs-conflict')).not.toBeInTheDocument();
    });
  });

  it.each([
    [
      'финансовый контролёр возвращает сумму',
      'FINANCE_CONTROLLER',
      finance,
      cancellation(costs),
      'return',
      '/confirm-costs',
    ],
    [
      'клиент отказывается от отмены',
      'CLIENT_OWNER',
      client,
      cancellation({ initiator: 'OPERATOR', reasonCode: 'DUPLICATE', termsReady: true }),
      'reject',
      '/reject',
    ],
    [
      'руководитель отклоняет отмену',
      'B2B_HEAD',
      head,
      cancellation({ initiator: 'OPERATOR', reasonCode: 'DUPLICATE' }),
      'reject',
      '/reject',
    ],
  ] as [string, Role, UserView, CancellationRequestView, 'return' | 'reject', string][])(
    '%s: комментарий уходит с версией открытия окна, при конфликте окно закрыто и запрос перечитан',
    async (_name, role, person, start, kind, path) => {
      let item = start;
      const fetchMock = open(role, person, frozen(), [], {
        'GET /requests/r-1/cancellation-requests': () => jsonResponse(200, page([item])),
        [`POST /cancellation-requests/x-1${path}`]: (_url, init) =>
          JSON.parse(String(init.body)).version === item.version
            ? jsonResponse(200, item)
            : jsonResponse(409, { code: 'VERSION_CONFLICT', retryable: false }),
      });
      const user = userEvent.setup();
      await user.click(await screen.findByTestId(`action-cancellation-${kind}`));
      await user.type(screen.getByTestId('cancellation-comment'), 'Нет актов');
      item = { ...start, version: 4, reasonComment: 'Новые условия' };
      await refreshCancellation();
      await screen.findByText('Новые условия');
      const reads = () =>
        fetchMock.mock.calls.filter(([url]) => String(url).includes('/requests/r-1/cancellation-requests')).length;
      const before = reads();
      await user.click(screen.getByTestId(`action-cancellation-${kind}-confirm`));

      expect(await screen.findByText(texts.errors.VERSION_CONFLICT!)).toBeInTheDocument();
      await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
      expect(bodies(fetchMock, path)).toEqual([expect.objectContaining({ comment: 'Нет актов', version: 3 })]);
      await waitFor(() => expect(reads()).toBeGreaterThan(before));
    },
  );

  it('чужой менеджер затраты не вводит', async () => {
    open('SALES_MANAGER', person('u-other', ['SALES_MANAGER']), frozen(), [cancellation()]);
    expect(await screen.findByTestId('request-card-cancellation')).toBeInTheDocument();
    expect(screen.queryByTestId('cancellation-costs')).not.toBeInTheDocument();
  });

  it('финансовый контролёр подтверждает или возвращает сумму с комментарием', async () => {
    const fetchMock = open('FINANCE_CONTROLLER', finance, frozen(), [cancellation(costs)], {
      'POST /cancellation-requests/x-1/confirm-costs': () => jsonResponse(200, cancellation({ ...costs, version: 4 })),
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-cancellation-return'));
    await user.click(screen.getByTestId('action-cancellation-return-confirm'));
    expect(posts(fetchMock, '/confirm-costs')).toHaveLength(0);
    await user.type(screen.getByTestId('cancellation-comment'), 'Нет актов на кабель');
    await user.click(screen.getByTestId('action-cancellation-return-confirm'));
    expect(await screen.findByText(t.costsReturned)).toBeInTheDocument();

    await user.click(screen.getByTestId('action-cancellation-confirm'));
    await user.click(screen.getByTestId('action-cancellation-confirm-confirm'));
    await waitFor(() =>
      expect(bodies(fetchMock, '/confirm-costs')).toEqual([
        { confirmed: false, comment: 'Нет актов на кабель', version: 3 },
        { confirmed: true, version: 3 },
      ]),
    );
  });

  it('клиент до готовности условий может только отозвать запрос', async () => {
    open('CLIENT_OWNER', client, frozen(), [cancellation(costs)]);
    expect(await screen.findByTestId('action-cancellation-withdraw')).toBeInTheDocument();
    expect(screen.queryByTestId('action-cancellation-accept')).not.toBeInTheDocument();
    expect(screen.queryByTestId('action-cancellation-reject')).not.toBeInTheDocument();
  });

  it('клиент принимает условия с суммой (T21)', async () => {
    const fetchMock = open('CLIENT_OWNER', client, frozen(), [cancellation({ ...costs, termsReady: true })], {
      'POST /cancellation-requests/x-1/accept': () =>
        jsonResponse(200, cancellation({ status: 'ACCEPTED', version: 4 })),
    });
    const user = userEvent.setup();
    expect(await screen.findByTestId('cancellation-breakdown')).toHaveTextContent('Кабель');
    await user.click(screen.getByTestId('action-cancellation-accept'));
    expect(screen.getByRole('dialog')).toHaveTextContent(/45\s000,50/);
    await user.click(screen.getByTestId('action-cancellation-accept-confirm'));
    expect(await screen.findByText(t.done.accept)).toBeInTheDocument();
    expect(bodies(fetchMock, '/accept')).toEqual([{ version: 3 }]);
  });
});

describe('Отмена по инициативе оператора', () => {
  const byOperator = (patch: Partial<CancellationRequestView> = {}) =>
    cancellation({ initiator: 'OPERATOR', levelAtRequest: 1, reasonCode: 'DUPLICATE', ...patch });

  it('руководитель B2B утверждает; после утверждения кнопки «Утвердить» нет', async () => {
    let ready = false;
    const fetchMock = open('B2B_HEAD', head, frozen({ commitmentLevel: 1 }), [], {
      'GET /requests/r-1/cancellation-requests': () => jsonResponse(200, page([byOperator({ termsReady: ready })])),
      'POST /cancellation-requests/x-1/approve': () => {
        ready = true;
        return jsonResponse(200, byOperator({ termsReady: true, version: 4 }));
      },
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-cancellation-approve'));
    await user.click(screen.getByTestId('action-cancellation-approve-confirm'));
    expect(await screen.findByText(t.done.approve)).toBeInTheDocument();
    expect(bodies(fetchMock, '/approve')).toEqual([{ version: 3 }]);
    await waitFor(() => expect(screen.queryByTestId('action-cancellation-approve')).not.toBeInTheDocument());
    expect(screen.getByTestId('cancellation-step')).toHaveTextContent(t.step.operator.CLIENT);
  });

  it('руководитель не решает отмену клиента', async () => {
    open('B2B_HEAD', head, frozen(), [cancellation(costs)]);
    expect(await screen.findByTestId('request-card-cancellation')).toBeInTheDocument();
    expect(screen.queryByTestId('action-cancellation-approve')).not.toBeInTheDocument();
    expect(screen.queryByTestId('action-cancellation-reject')).not.toBeInTheDocument();
  });

  it('клиент ждёт утверждения, затем принимает или отказывается с комментарием', async () => {
    const fetchMock = open('CLIENT_OWNER', client, frozen(), [byOperator({ termsReady: true })], {
      'POST /cancellation-requests/x-1/reject': () => jsonResponse(200, byOperator({ status: 'REJECTED' })),
    });
    const user = userEvent.setup();
    expect(await screen.findByTestId('action-cancellation-accept')).toBeInTheDocument();
    await user.click(screen.getByTestId('action-cancellation-reject'));
    await user.type(screen.getByTestId('cancellation-comment'), 'Нужен канал');
    await user.click(screen.getByTestId('action-cancellation-reject-confirm'));
    expect(await screen.findByText(t.rejected)).toBeInTheDocument();
    expect(bodies(fetchMock, '/reject')).toEqual([{ comment: 'Нужен канал', version: 3 }]);
  });

  it('до утверждения у клиента нет действий', async () => {
    open('CLIENT_OWNER', client, frozen(), [byOperator()]);
    expect(await screen.findByTestId('cancellation-step')).toHaveTextContent(t.step.client.HEAD);
    expect(screen.queryByTestId('action-cancellation-reject')).not.toBeInTheDocument();
    expect(screen.queryByTestId('action-cancellation-withdraw')).not.toBeInTheDocument();
  });

  it('менеджер заявки отзывает свой запрос (T22)', async () => {
    const fetchMock = open('SALES_MANAGER', manager, frozen(), [byOperator()], {
      'POST /cancellation-requests/x-1/withdraw': () => jsonResponse(200, byOperator({ status: 'WITHDRAWN' })),
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-cancellation-withdraw'));
    await user.click(screen.getByTestId('action-cancellation-withdraw-confirm'));
    expect(await screen.findByText(t.done.withdraw)).toBeInTheDocument();
    expect(bodies(fetchMock, '/withdraw')).toEqual([{ version: 3 }]);
  });

  it('объективная причина (EC-22): до утверждения условий клиент отказаться не может', async () => {
    open('CLIENT_OWNER', client, frozen(), [byOperator({ reasonCode: 'CONNECTION_IMPOSSIBLE' })]);
    expect(await screen.findByTestId('cancellation-step')).toHaveTextContent(t.objectiveStep.client);
    expect(screen.queryByTestId('action-cancellation-reject')).not.toBeInTheDocument();
    expect(screen.queryByTestId('action-cancellation-accept')).not.toBeInTheDocument();
  });

  it('объективная причина: после утверждения клиент отказывается, текст не обещает возврата заявки', async () => {
    const approved = byOperator({ reasonCode: 'CONNECTION_IMPOSSIBLE', termsReady: true });
    const fetchMock = open('CLIENT_OWNER', client, frozen(), [approved], {
      'POST /cancellation-requests/x-1/reject': () => jsonResponse(200, approved),
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-cancellation-reject'));
    expect(screen.getByText(t.objectiveDialog.text)).toBeInTheDocument();
    await user.type(screen.getByTestId('cancellation-comment'), 'Проверьте ещё раз');
    await user.click(screen.getByTestId('action-cancellation-reject-confirm'));
    expect(await screen.findByText(t.rejectedObjective)).toBeInTheDocument();
    expect(bodies(fetchMock, '/reject')).toEqual([{ comment: 'Проверьте ещё раз', version: 3 }]);
  });

  describe('объективная причина: окончательная отмена руководителем (T21b)', () => {
    const objective = (patch: Partial<CancellationRequestView> = {}) =>
      byOperator({ reasonCode: 'CONNECTION_IMPOSSIBLE', ...patch });

    it.each([
      ['условия не утверждены', objective({ unilateralAvailable: false })],
      ['условия утверждены, клиент думает', objective({ unilateralAvailable: false, termsReady: true })],
      ['ядро не отдаёт признак', objective()],
    ])('до ответа клиента и истечения срока скрыта: %s', async (_name, item) => {
      open('B2B_HEAD', head, frozen(), [item]);
      expect(await screen.findByTestId('request-card-cancellation')).toBeInTheDocument();
      expect(screen.getByTestId('action-cancellation-reject')).toBeInTheDocument();
      expect(screen.queryByTestId('action-cancellation-approve-unilateral')).not.toBeInTheDocument();
    });

    it('без признака от ядра нет и обычного утверждения: оно отменило бы заявку сразу', async () => {
      open('B2B_HEAD', head, frozen(), [objective()]);
      expect(await screen.findByTestId('request-card-cancellation')).toBeInTheDocument();
      expect(screen.queryByTestId('action-cancellation-approve')).not.toBeInTheDocument();
    });

    it('до ответа клиента руководитель утверждает условия обычным путём (T21)', async () => {
      open('B2B_HEAD', head, frozen(), [objective({ unilateralAvailable: false })]);
      const user = userEvent.setup();
      await user.click(await screen.findByTestId('action-cancellation-approve'));
      expect(screen.getByText(t.approveText)).toBeInTheDocument();
      expect(screen.queryByText(t.approveUnilateralText)).not.toBeInTheDocument();
    });

    it.each([
      ['срок истёк до утверждения', objective({ unilateralAvailable: true })],
      ['клиент отказался или срок истёк после утверждения', objective({ unilateralAvailable: true, termsReady: true })],
    ])('доступна: %s', async (_name, item) => {
      const fetchMock = open('B2B_HEAD', head, frozen(), [item], {
        'POST /cancellation-requests/x-1/approve': () =>
          jsonResponse(200, objective({ status: 'ACCEPTED', method: 'UNILATERAL', version: 4 })),
      });
      const user = userEvent.setup();
      expect(await screen.findByTestId('cancellation-step')).toHaveTextContent(t.unilateralStep);
      expect(screen.queryByTestId('action-cancellation-approve')).not.toBeInTheDocument();
      await user.click(screen.getByTestId('action-cancellation-approve-unilateral'));
      expect(screen.getByText(t.approveUnilateralText)).toBeInTheDocument();
      await user.click(screen.getByTestId('action-cancellation-approve-unilateral-confirm'));
      expect(await screen.findByText(t.done['approve-unilateral'])).toBeInTheDocument();
      expect(bodies(fetchMock, '/approve')).toEqual([{ version: 3 }]);
    });

    describe('срок истёк, пока открыто окно «Утвердить отмену»', () => {
      function openHead(start: CancellationRequestView) {
        const server = { item: start };
        const fetchMock = open('B2B_HEAD', head, frozen(), [], {
          'GET /requests/r-1/cancellation-requests': () => jsonResponse(200, page([server.item])),
          'POST /cancellation-requests/x-1/approve': (_url, init) =>
            JSON.parse(String(init.body)).version === server.item.version
              ? jsonResponse(200, { ...server.item, status: 'ACCEPTED', method: 'UNILATERAL' })
              : jsonResponse(409, { code: 'VERSION_CONFLICT', retryable: false }),
        });
        return { server, fetchMock };
      }
      const expired = objective({ unilateralAvailable: true, version: 4 });

      it('подтверждение уходит с версией открытия окна, при конфликте окно закрыто и запрос перечитан', async () => {
        const { server, fetchMock } = openHead(objective({ unilateralAvailable: false }));
        const user = userEvent.setup();
        await user.click(await screen.findByTestId('action-cancellation-approve'));
        server.item = expired;
        await user.click(screen.getByTestId('action-cancellation-approve-confirm'));

        expect(await screen.findByText(texts.errors.VERSION_CONFLICT!)).toBeInTheDocument();
        await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
        expect(await screen.findByTestId('action-cancellation-approve-unilateral')).toBeInTheDocument();
        expect(bodies(fetchMock, '/approve')).toEqual([{ version: 3 }]);
      });

      it('обновление данных под открытым окном не подменяет версию', async () => {
        const { server, fetchMock } = openHead(objective({ unilateralAvailable: false }));
        const user = userEvent.setup();
        await user.click(await screen.findByTestId('action-cancellation-approve'));
        server.item = objective({ unilateralAvailable: false, version: 4, reasonComment: 'Новая версия' });
        await refreshCancellation();
        await screen.findByText('Новая версия');
        await user.click(screen.getByTestId('action-cancellation-approve-confirm'));
        await waitFor(() => expect(bodies(fetchMock, '/approve')).toEqual([{ version: 3 }]));
        await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
      });

      it('обычное утверждение стало недоступно — окно закрывается само', async () => {
        const { server, fetchMock } = openHead(objective({ unilateralAvailable: false }));
        const user = userEvent.setup();
        await user.click(await screen.findByTestId('action-cancellation-approve'));
        server.item = expired;
        await refreshCancellation();
        await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
        expect(screen.getByTestId('action-cancellation-approve-unilateral')).toBeInTheDocument();
        expect(posts(fetchMock, '/approve')).toHaveLength(0);
      });
    });

    it('при другой причине признак кнопку не открывает', async () => {
      open('B2B_HEAD', head, frozen(), [byOperator({ unilateralAvailable: true })]);
      expect(await screen.findByTestId('action-cancellation-approve')).toBeInTheDocument();
      expect(screen.queryByTestId('action-cancellation-approve-unilateral')).not.toBeInTheDocument();
    });
  });
});

describe('Итог отмены', () => {
  it('у отменённой заявки — принятый запрос с причиной, способом и суммой, без действий', async () => {
    open('CLIENT_OWNER', client, request({ status: 'CANCELLED' }), [
      cancellation({ id: 'x-2', status: 'ACCEPTED', resolvedAt: '2026-12-01T09:00:00Z', ...costs }),
      cancellation({ id: 'x-1', status: 'WITHDRAWN' }),
    ]);
    const panel = await screen.findByTestId('request-card-cancellation');
    expect(panel).toHaveAttribute('data-state', 'ACCEPTED');
    expect(await within(panel).findByText('Изменились планы компании')).toBeInTheDocument();
    expect(panel).toHaveTextContent(t.methods.AGREEMENT);
    expect(within(panel).queryByRole('button')).not.toBeInTheDocument();
  });

  it('без отмены запрос списка не отправляется', async () => {
    const fetchMock = open('CLIENT_OWNER', client, request());
    expect(await screen.findByTestId('action-cancel')).toHaveTextContent(t.requestAction);
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes('cancellation-requests'))).toBe(false);
  });
});
