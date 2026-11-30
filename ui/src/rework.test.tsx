import { act, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import { queryKeys } from './api/endpoints';
import type { RequestRevisionView, RequestView, Role, StageView, UserView } from './api/types';
import { sessionStore } from './session/storage';
import { texts } from './texts/ru';
import { jsonResponse, mockApi, renderApp } from './test/utils';

// Доработка заявки недели 3: возврат с ТВ (T09b), правка данных и повторная отправка (T10), ревизии.

const t = texts.rework;

const person = (id: string, roles: Role[]): UserView => ({
  id,
  login: id,
  fullName: 'Анна Смирнова',
  email: `${id}@example.test`,
  operatorRoles: roles as UserView['operatorRoles'],
});
const manager = person('u-smirnova', ['SALES_MANAGER']);
const orlov = { ...person('u-orlov', ['TECH_SPECIALIST']), fullName: 'Павел Орлов' };

const techStage = (patch: Partial<StageView> = {}): StageView => ({
  id: 's-tech',
  requestId: 'r-1',
  requestNumber: 'REQ-2026-000150',
  type: 'TECH_CHECK',
  status: 'IN_PROGRESS',
  queueRole: 'TECH_SPECIALIST',
  assigneeId: 'u-orlov',
  version: 2,
  createdAt: '2026-11-26T09:00:00Z',
  ...patch,
});

const request = (patch: Partial<RequestView> = {}): RequestView => ({
  id: 'r-1',
  number: 'REQ-2026-000150',
  companyId: 'c-1',
  companyName: 'ООО «Логистик Плюс»',
  status: 'REWORK',
  version: 8,
  managerId: 'u-smirnova',
  createdAt: '2026-11-20T09:00:00Z',
  address: 'склад, ул. Складская, д. 5',
  requestedSpeedMbps: 500,
  desiredDate: '2099-12-15',
  contactName: 'Наталья Фёдорова',
  contactPhone: '+7 (900) 000-00-01',
  selectedOfferId: 'o-1',
  offers: [
    {
      id: 'o-1',
      status: 'SELECTED',
      tariffType: 'INDIVIDUAL',
      discountPercent: '15.00',
      contractType: 'CLIENT_FORM',
      speedMbps: 500,
    },
  ],
  stages: [techStage({ status: 'RETURNED' })],
  ...patch,
});

/** Ответ ядра после правки скорости: меняется скорость предложения, а не заявки клиента. */
const withSpeed = (speedMbps: number, version: number) =>
  request({ version, offers: request().offers!.map((o) => ({ ...o, speedMbps })) });

const page = <T,>(content: T[]) => ({
  content,
  page: { number: 0, size: 20, totalElements: content.length, totalPages: 1 },
});
const returnEntry = {
  id: 'h-1',
  createdAt: '2026-11-26T10:00:00Z',
  actorId: 'u-orlov',
  actorRole: 'TECH_SPECIALIST' as const,
  action: 'STAGE_RETURNED',
  fromStatus: 'TECH_CHECK',
  toStatus: 'REWORK',
  comment: 'Уточните адрес: в справочнике нет дома 5',
};
const bodyOf = (init: RequestInit) => JSON.parse(String(init.body));

let rendered: ReturnType<typeof renderApp>;
/** Кэш запросов открытой карточки: чтобы показать обновление, пришедшее само. */
const client = () => rendered.queryClient;

function open(role: Role, user: UserView, view: RequestView, extra: Parameters<typeof mockApi>[0] = {}) {
  sessionStore.setToken('jwt', 28800);
  sessionStore.setActiveRole(role);
  const fetchMock = mockApi({
    'GET /me': () => jsonResponse(200, user),
    'GET /requests/r-1': () => jsonResponse(200, view),
    'GET /requests/r-1/history': () => jsonResponse(200, page([returnEntry])),
    'GET /requests/r-1/sla': () => jsonResponse(200, { requestId: 'r-1', timers: [], pauses: [] }),
    'GET /requests/r-1/revisions': () => jsonResponse(200, page([])),
    ...extra,
  });
  rendered = renderApp('/requests/r-1');
  return fetchMock;
}

const calls = (fetchMock: ReturnType<typeof mockApi>, method: string, suffix: string) =>
  fetchMock.mock.calls.filter(([url, init]) => String(url).endsWith(suffix) && init?.method === method);

describe('Возврат с проверки ТВ (T09b)', () => {
  it('техспециалист возвращает заявку с обязательным комментарием', async () => {
    const view = request({ status: 'TECH_CHECK', stages: [techStage()] });
    const fetchMock = open('TECH_SPECIALIST', orlov, view, {
      'POST /stages/s-tech/return': () => jsonResponse(200, techStage({ status: 'RETURNED', version: 3 })),
    });
    const user = userEvent.setup();

    await user.click(await screen.findByTestId('action-tech-return'));
    await user.click(await screen.findByTestId('action-tech-return-confirm'));
    expect(await screen.findByText(texts.common.required)).toBeInTheDocument();
    expect(calls(fetchMock, 'POST', '/return')).toHaveLength(0);

    await user.type(screen.getByTestId('tech-return-comment'), 'Уточните адрес: в справочнике нет дома 5');
    await user.click(screen.getByTestId('action-tech-return-confirm'));
    await waitFor(() => expect(calls(fetchMock, 'POST', '/return')).toHaveLength(1));
    expect(bodyOf(calls(fetchMock, 'POST', '/return')[0]![1]!)).toEqual({
      comment: 'Уточните адрес: в справочнике нет дома 5',
      version: 2,
    });
    expect(await screen.findByText(t.returned)).toBeInTheDocument();
  });

  it('чужой этап ТВ вернуть нельзя', async () => {
    open('TECH_SPECIALIST', orlov, request({ status: 'TECH_CHECK', stages: [techStage({ assigneeId: 'u-other' })] }));
    expect(await screen.findByTestId('request-card-title')).toBeInTheDocument();
    expect(screen.queryByTestId('action-tech-return')).not.toBeInTheDocument();
  });
});

describe('Доработка у менеджера', () => {
  it('показывает, что исправить, и заполняет форму данными заявки и условий', async () => {
    open('SALES_MANAGER', manager, request());

    expect(await screen.findByTestId('rework-reason')).toHaveTextContent('Уточните адрес: в справочнике нет дома 5');
    const form = screen.getByTestId('rework-form');
    expect(within(form).getByTestId('rework-address')).toHaveValue('склад, ул. Складская, д. 5');
    expect(within(form).getByTestId('rework-speed')).toHaveValue('500');
    expect(within(form).getByTestId('rework-discount')).toHaveValue('15,00');
    expect(within(form).getByTestId('action-save-data')).toBeDisabled();
  });

  it('«Сохранить» отправляет данные и условия с версией заявки', async () => {
    const fetchMock = open('SALES_MANAGER', manager, request(), {
      'PATCH /requests/r-1/data': (_, init) => jsonResponse(200, request({ version: bodyOf(init).version + 1 })),
    });
    const user = userEvent.setup();

    const address = await screen.findByTestId('rework-address');
    await user.clear(address);
    await user.type(address, 'склад, ул. Складская, д. 5, стр. 2');
    await user.click(screen.getByTestId('rework-tariff-STANDARD'));
    await user.click(screen.getByTestId('action-save-data'));

    await waitFor(() => expect(calls(fetchMock, 'PATCH', '/data')).toHaveLength(1));
    expect(bodyOf(calls(fetchMock, 'PATCH', '/data')[0]![1]!)).toEqual({
      address: 'склад, ул. Складская, д. 5, стр. 2',
      desiredDate: '2099-12-15',
      contactName: 'Наталья Фёдорова',
      contactPhone: '+7 (900) 000-00-01',
      speedMbps: 500,
      tariffType: 'STANDARD',
      discountPercent: null,
      contractType: 'CLIENT_FORM',
      version: 8,
    });
    expect(calls(fetchMock, 'POST', '/resubmit')).toHaveLength(0);
  });

  it('«Отправить повторно» сначала сохраняет изменения, затем отправляет с новой версией', async () => {
    const fetchMock = open('SALES_MANAGER', manager, request(), {
      'PATCH /requests/r-1/data': () => jsonResponse(200, withSpeed(300, 9)),
      'POST /requests/r-1/resubmit': () => jsonResponse(200, request({ status: 'TECH_CHECK', version: 10 })),
    });
    const user = userEvent.setup();

    const speed = await screen.findByTestId('rework-speed');
    await user.clear(speed);
    await user.type(speed, '300');
    await user.click(screen.getByTestId('action-resubmit'));

    await waitFor(() => expect(calls(fetchMock, 'POST', '/resubmit')).toHaveLength(1));
    expect(bodyOf(calls(fetchMock, 'PATCH', '/data')[0]![1]!)).toMatchObject({ speedMbps: 300, version: 8 });
    expect(bodyOf(calls(fetchMock, 'POST', '/resubmit')[0]![1]!)).toEqual({ version: 9 });
    expect(await screen.findByText(t.resubmitted)).toBeInTheDocument();
  });

  it('если resubmit упал после сохранения, повтор отправляет только resubmit с новой версией', async () => {
    let resubmitFails = true;
    const fetchMock = open('SALES_MANAGER', manager, request(), {
      'PATCH /requests/r-1/data': (_, init) => jsonResponse(200, withSpeed(300, bodyOf(init).version + 1)),
      'POST /requests/r-1/resubmit': (_, init) =>
        resubmitFails
          ? jsonResponse(503, { code: 'SERVICE_UNAVAILABLE', retryable: true })
          : jsonResponse(200, request({ status: 'TECH_CHECK', version: bodyOf(init).version + 1 })),
    });
    const user = userEvent.setup();

    const speed = await screen.findByTestId('rework-speed');
    await user.clear(speed);
    await user.type(speed, '300');
    await user.click(screen.getByTestId('action-resubmit'));
    await waitFor(() => expect(calls(fetchMock, 'POST', '/resubmit')).toHaveLength(1));
    expect(calls(fetchMock, 'PATCH', '/data')).toHaveLength(1);
    await waitFor(() => expect(screen.getByTestId('action-save-data')).toBeDisabled());
    expect(screen.getByTestId('rework-speed')).toHaveValue('300');

    resubmitFails = false;
    await user.click(screen.getByTestId('action-resubmit'));
    await waitFor(() => expect(calls(fetchMock, 'POST', '/resubmit')).toHaveLength(2));
    expect(calls(fetchMock, 'PATCH', '/data')).toHaveLength(1);
    expect(bodyOf(calls(fetchMock, 'POST', '/resubmit')[1]![1]!)).toEqual({ version: 9 });
  });

  it('очищенное заполненное поле уходит как null, нетронутые пустые не передаются', async () => {
    const fetchMock = open('SALES_MANAGER', manager, request({ contactName: undefined }), {
      'PATCH /requests/r-1/data': (_, init) => jsonResponse(200, request({ version: bodyOf(init).version + 1 })),
    });
    const user = userEvent.setup();

    await user.clear(await screen.findByTestId('rework-contact-phone'));
    await user.clear(screen.getByTestId('rework-date'));
    await user.click(screen.getByTestId('action-save-data'));

    await waitFor(() => expect(calls(fetchMock, 'PATCH', '/data')).toHaveLength(1));
    const body = bodyOf(calls(fetchMock, 'PATCH', '/data')[0]![1]!);
    expect(body.contactPhone).toBeNull();
    expect(body.desiredDate).toBeNull();
    expect('contactName' in body).toBe(false);
    expect(body.discountPercent).toBe('15.00');
  });

  it('без изменений «Отправить повторно» не сохраняет, а сразу отправляет', async () => {
    const fetchMock = open('SALES_MANAGER', manager, request(), {
      'POST /requests/r-1/resubmit': () => jsonResponse(200, request({ status: 'TECH_CHECK', version: 9 })),
    });
    const user = userEvent.setup();

    await user.click(await screen.findByTestId('action-resubmit'));
    await waitFor(() => expect(calls(fetchMock, 'POST', '/resubmit')).toHaveLength(1));
    expect(calls(fetchMock, 'PATCH', '/data')).toHaveLength(0);
    expect(bodyOf(calls(fetchMock, 'POST', '/resubmit')[0]![1]!)).toEqual({ version: 8 });
  });

  it('проверки полей: индивидуальная цена требует скидку, адрес обязателен', async () => {
    const fetchMock = open('SALES_MANAGER', manager, request());
    const user = userEvent.setup();

    await user.clear(await screen.findByTestId('rework-address'));
    await user.clear(screen.getByTestId('rework-discount'));
    await user.click(screen.getByTestId('action-resubmit'));

    expect(await screen.findAllByText(texts.common.required)).toHaveLength(2);
    expect(calls(fetchMock, 'PATCH', '/data')).toHaveLength(0);
    expect(calls(fetchMock, 'POST', '/resubmit')).toHaveLength(0);
  });

  it('для повторной отправки обязательны дата и контакты, сохранение и отправка не уходят', async () => {
    const fetchMock = open('SALES_MANAGER', manager, request());
    const user = userEvent.setup();

    await user.clear(await screen.findByTestId('rework-date'));
    await user.clear(screen.getByTestId('rework-contact-name'));
    await user.clear(screen.getByTestId('rework-contact-phone'));
    await user.click(screen.getByTestId('action-resubmit'));

    expect(await screen.findAllByText(texts.common.required)).toHaveLength(3);
    expect(calls(fetchMock, 'PATCH', '/data')).toHaveLength(0);
    expect(calls(fetchMock, 'POST', '/resubmit')).toHaveLength(0);
  });

  it('ошибка ядра по имени контакта показывается у поля', async () => {
    open('SALES_MANAGER', manager, request(), {
      'POST /requests/r-1/resubmit': () =>
        jsonResponse(422, {
          code: 'VALIDATION_FAILED',
          retryable: false,
          violations: [{ field: 'contactName', code: 'REQUIRED', message: 'Имя обязательно' }],
        }),
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-resubmit'));
    await waitFor(() => expect(screen.getByTestId('rework-contact-name')).toHaveAttribute('aria-invalid', 'true'));
  });

  it('после 409 правки остаются, нетронутые поля обновляются, повтор уходит с новой версией', async () => {
    let current = request();
    const fetchMock = open('SALES_MANAGER', manager, current, {
      'GET /requests/r-1': () => jsonResponse(200, current),
      'PATCH /requests/r-1/data': (_, init) => {
        const body = bodyOf(init);
        if (body.version !== current.version) return jsonResponse(409, { code: 'VERSION_CONFLICT', retryable: false });
        current = { ...current, ...body, version: current.version + 1 };
        return jsonResponse(200, current);
      },
    });
    const user = userEvent.setup();
    const address = await screen.findByTestId('rework-address');
    await user.clear(address);
    await user.type(address, 'склад, стр. 2');
    current = request({ version: 9, contactName: 'Пётр Новый' });

    await user.click(screen.getByTestId('action-save-data'));
    await waitFor(() => expect(screen.getByTestId('rework-contact-name')).toHaveValue('Пётр Новый'));
    expect(screen.getByTestId('rework-address')).toHaveValue('склад, стр. 2');
    expect(screen.queryByTestId('rework-conflicts')).not.toBeInTheDocument();

    await user.click(screen.getByTestId('action-save-data'));
    await waitFor(() => expect(calls(fetchMock, 'PATCH', '/data')).toHaveLength(2));
    expect(bodyOf(calls(fetchMock, 'PATCH', '/data')[1]![1]!)).toMatchObject({
      address: 'склад, стр. 2',
      contactName: 'Пётр Новый',
      version: 9,
    });
  });

  it('одно поле изменили с обеих сторон: конфликт блокирует отправку до выбора', async () => {
    let current = request();
    open('SALES_MANAGER', manager, current, {
      'GET /requests/r-1': () => jsonResponse(200, current),
      'PATCH /requests/r-1/data': () => jsonResponse(409, { code: 'VERSION_CONFLICT', retryable: false }),
    });
    const user = userEvent.setup();
    const address = await screen.findByTestId('rework-address');
    await user.clear(address);
    await user.type(address, 'мой адрес');
    current = request({ version: 9, address: 'чужой адрес' });
    await user.click(screen.getByTestId('action-save-data'));

    const conflict = await screen.findByTestId('rework-conflict-address');
    expect(conflict).toHaveTextContent('Адрес: в заявке «чужой адрес», у вас «мой адрес»');
    expect(screen.getByTestId('rework-address')).toHaveValue('мой адрес');
    expect(screen.getByTestId('action-resubmit')).toBeDisabled();
    expect(screen.getByTestId('action-save-data')).toBeDisabled();

    await user.click(within(conflict).getByTestId('action-take-theirs'));
    expect(screen.getByTestId('rework-address')).toHaveValue('чужой адрес');
    expect(screen.queryByTestId('rework-conflicts')).not.toBeInTheDocument();
    expect(screen.getByTestId('action-resubmit')).toBeEnabled();
  });

  it('неразрешённый конфликт остаётся после второго обновления карточки', async () => {
    let current = request();
    const fetchMock = open('SALES_MANAGER', manager, current, {
      'GET /requests/r-1': () => jsonResponse(200, current),
      'PATCH /requests/r-1/data': () => jsonResponse(409, { code: 'VERSION_CONFLICT', retryable: false }),
    });
    const user = userEvent.setup();
    const address = await screen.findByTestId('rework-address');
    await user.clear(address);
    await user.type(address, 'мой адрес');
    current = request({ version: 9, address: 'чужой адрес' });
    await user.click(screen.getByTestId('action-save-data'));
    await screen.findByTestId('rework-conflict-address');

    // Версия 10 меняет только имя контакта: адрес менеджер ещё не выбрал
    current = request({ version: 10, address: 'чужой адрес', contactName: 'Пётр Новый' });
    await act(() => client().invalidateQueries({ queryKey: queryKeys.request('r-1') }));
    await waitFor(() => expect(screen.getByTestId('rework-contact-name')).toHaveValue('Пётр Новый'));
    expect(screen.getByTestId('rework-conflict-address')).toHaveTextContent(
      'Адрес: в заявке «чужой адрес», у вас «мой адрес»',
    );
    expect(screen.getByTestId('action-save-data')).toBeDisabled();
    expect(screen.getByTestId('action-resubmit')).toBeDisabled();

    // Версия 11 меняет сам спорный адрес: показывается свежее значение
    current = request({ version: 11, address: 'третий адрес', contactName: 'Пётр Новый' });
    await act(() => client().invalidateQueries({ queryKey: queryKeys.request('r-1') }));
    await waitFor(() =>
      expect(screen.getByTestId('rework-conflict-address')).toHaveTextContent(
        'Адрес: в заявке «третий адрес», у вас «мой адрес»',
      ),
    );

    await user.click(screen.getByTestId('action-keep-mine'));
    expect(screen.queryByTestId('rework-conflicts')).not.toBeInTheDocument();
    // После выбора обновление другого поля конфликт не возвращает
    current = request({ version: 12, address: 'третий адрес', contactName: 'Ольга Другая' });
    await act(() => client().invalidateQueries({ queryKey: queryKeys.request('r-1') }));
    await waitFor(() => expect(screen.getByTestId('rework-contact-name')).toHaveValue('Ольга Другая'));
    expect(screen.queryByTestId('rework-conflicts')).not.toBeInTheDocument();
    await user.click(screen.getByTestId('action-save-data'));
    await waitFor(() => expect(calls(fetchMock, 'PATCH', '/data')).toHaveLength(2));
    expect(bodyOf(calls(fetchMock, 'PATCH', '/data')[1]![1]!)).toMatchObject({ address: 'мой адрес', version: 12 });
  });

  it('конфликт снимается сам, если в заявке появилось то же значение', async () => {
    let current = request();
    open('SALES_MANAGER', manager, current, {
      'GET /requests/r-1': () => jsonResponse(200, current),
      'PATCH /requests/r-1/data': () => jsonResponse(409, { code: 'VERSION_CONFLICT', retryable: false }),
    });
    const user = userEvent.setup();
    const address = await screen.findByTestId('rework-address');
    await user.clear(address);
    await user.type(address, 'мой адрес');
    current = request({ version: 9, address: 'чужой адрес' });
    await user.click(screen.getByTestId('action-save-data'));
    await screen.findByTestId('rework-conflict-address');

    current = request({ version: 10, address: 'мой адрес' });
    await act(() => client().invalidateQueries({ queryKey: queryKeys.request('r-1') }));
    await waitFor(() => expect(screen.queryByTestId('rework-conflicts')).not.toBeInTheDocument());
    expect(screen.getByTestId('action-resubmit')).toBeEnabled();
  });

  it('форма доработки только у менеджера этой заявки', async () => {
    open('SALES_MANAGER', manager, request({ managerId: 'u-other' }));
    expect(await screen.findByTestId('request-card-title')).toBeInTheDocument();
    expect(screen.queryByTestId('rework-form')).not.toBeInTheDocument();
  });
});

describe('«Что исправить»', () => {
  const entry = (id: string, minute: number, patch: object) => ({
    id,
    createdAt: new Date(Date.UTC(2026, 10, 26, 10, minute)).toISOString(),
    actorId: 'u-orlov',
    actorRole: 'TECH_SPECIALIST' as const,
    action: 'REQUEST_STATUS_CHANGED',
    ...patch,
  });
  const old = entry('h-1', 1, { fromStatus: 'TECH_CHECK', toStatus: 'REWORK', comment: 'Старое замечание' });
  const edit = entry('h-2', 2, { fromStatus: 'REWORK', toStatus: 'REWORK', comment: 'Данные изменены' });
  const left = entry('h-3', 3, { fromStatus: 'REWORK', toStatus: 'TECH_CHECK' });
  const fresh = entry('h-4', 4, { fromStatus: 'TECH_CHECK', toStatus: 'REWORK', comment: 'Новое замечание' });

  it('после второго возврата показывает новый комментарий, порядок записей не важен', async () => {
    open('SALES_MANAGER', manager, request(), {
      'GET /requests/r-1/history': () =>
        jsonResponse(
          200,
          page([
            old,
            edit,
            left,
            fresh,
            { ...edit, id: 'h-5', createdAt: new Date(Date.UTC(2026, 10, 26, 10, 5)).toISOString() },
          ]),
        ),
    });
    const reason = await screen.findByTestId('rework-reason');
    expect(reason).toHaveTextContent('Новое замечание');
    expect(reason).not.toHaveTextContent('Старое замечание');
    expect(reason).not.toHaveTextContent('Данные изменены');
  });

  it('показывает замечания всех, кто вернул в этой волне', async () => {
    const lawyer = entry('h-5', 5, {
      actorId: 'u-l',
      actorRole: 'LAWYER',
      action: 'STAGE_RETURNED',
      comment: 'Нужен протокол',
    });
    const finance = entry('h-6', 6, {
      actorId: 'u-f',
      actorRole: 'FINANCE_CONTROLLER',
      fromStatus: 'IN_APPROVAL',
      toStatus: 'REWORK',
      comment: 'Снизьте скидку',
    });
    open('SALES_MANAGER', manager, request(), {
      'GET /requests/r-1/history': () => jsonResponse(200, page([old, left, lawyer, finance])),
    });
    const items = await screen.findAllByTestId('rework-reason-item');
    expect(items.map((el) => el.textContent)).toEqual([
      expect.stringContaining('Нужен протокол'),
      expect.stringContaining('Снизьте скидку'),
    ]);
  });

  it('длинная история читается с последней страницы', async () => {
    const filler = Array.from({ length: 100 }, (_, i) => entry(`f-${i}`, 0, { comment: 'шум' }));
    open('SALES_MANAGER', manager, request(), {
      'GET /requests/r-1/history': (url) => {
        const number = Number(url.searchParams.get('page') ?? 0);
        const pages = [filler, [left, fresh]];
        return jsonResponse(200, {
          content: pages[number] ?? [],
          page: { number, size: 100, totalElements: 102, totalPages: 2 },
        });
      },
    });
    expect(await screen.findByTestId('rework-reason')).toHaveTextContent('Новое замечание');
  });

  it('при ошибке истории — нейтральный текст, форма работает', async () => {
    open('SALES_MANAGER', manager, request(), {
      'GET /requests/r-1/history': () => jsonResponse(404, { code: 'NOT_FOUND', retryable: false }),
    });
    expect(await screen.findByTestId('rework-reason')).toHaveTextContent(t.reasonError);
    expect(screen.getByTestId('rework-form')).toBeInTheDocument();
  });
});

describe('Что изменилось между ревизиями', () => {
  const revisions: RequestRevisionView[] = [
    {
      id: 'rev-2',
      revisionNo: 2,
      reason: 'REWORK',
      createdAt: '2026-11-26T12:00:00Z',
      changes: [
        { field: 'tariffType', previousValue: 'INDIVIDUAL', newValue: 'STANDARD' },
        { field: 'discountPercent', previousValue: '15.00' },
      ],
    },
    {
      id: 'rev-1',
      revisionNo: 1,
      reason: 'SUBMIT',
      createdAt: '2026-11-20T09:00:00Z',
      changes: [{ field: 'address', newValue: 'склад' }],
    },
  ];

  it('менеджер видит изменённые поля «было → стало», первая ревизия не показывается', async () => {
    open('SALES_MANAGER', manager, request({ status: 'IN_APPROVAL', stages: [] }), {
      'GET /requests/r-1/revisions': () => jsonResponse(200, page(revisions)),
    });

    const panel = await screen.findByTestId('request-card-revisions');
    expect(within(panel).getByTestId('revision-2')).toHaveTextContent(t.revisionTitle(2, t.reasons.REWORK!));
    expect(within(panel).queryByTestId('revision-1')).not.toBeInTheDocument();
    const changes = within(panel).getAllByTestId('revision-change');
    expect(changes[0]).toHaveTextContent('Тариф:Индивидуальная цена→Типовой');
    expect(changes[1]).toHaveTextContent('Скидка:15,00 %→—');
  });

  it('другим ролям ревизии не запрашиваются', async () => {
    const fetchMock = open('LAWYER', person('u-volkova', ['LAWYER']), request({ status: 'IN_APPROVAL' }));
    expect(await screen.findByTestId('request-card-title')).toBeInTheDocument();
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes('/revisions'))).toBe(false);
  });

  it('если ядро не отдало ревизии, блока нет, карточка работает', async () => {
    open('COORDINATOR', person('u-kovaleva', ['COORDINATOR']), request({ status: 'IN_APPROVAL' }), {
      'GET /requests/r-1/revisions': () => jsonResponse(403, { code: 'ACCESS_DENIED', retryable: false }),
    });
    expect(await screen.findByTestId('request-card-history')).toBeInTheDocument();
    expect(screen.queryByTestId('request-card-revisions')).not.toBeInTheDocument();
  });
});
