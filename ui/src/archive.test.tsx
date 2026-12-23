import { fireEvent, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';
import { exportPath } from './api/endpoints';
import type { ExportJob, RequestView, Role } from './api/types';
import { canAccess, menuFor, routeAccess } from './session/roles';
import { sessionStore } from './session/storage';
import { jsonResponse, mockApi, renderApp } from './test/utils';
import { texts } from './texts/ru';

const t = texts.archive;
const timezone = Intl.DateTimeFormat().resolvedOptions().timeZone;
const row: RequestView = {
  id: 'r-1',
  number: 'REQ-01',
  companyId: 'c-1',
  companyName: 'Склад',
  address: 'ул. Весенняя, 1',
  status: 'CLOSED',
  version: 9,
  createdAt: '2026-10-10T09:00:00Z',
  closedAt: '2026-11-02T10:00:00Z',
};
const ready: ExportJob = {
  id: 'job-1',
  format: 'CSV',
  status: 'READY',
  createdAt: row.createdAt,
  downloadUrl: '/api/v1/exports/job-1/download?token=token-1',
};
function page(content: unknown[]) {
  return { content, page: { number: 0, size: 20, totalElements: content.length, totalPages: 1 } };
}
function setup(extra: Parameters<typeof mockApi>[0] = {}, client = false) {
  const role = client ? 'CLIENT_OWNER' : 'SALES_MANAGER';
  sessionStore.setToken('jwt', 28800);
  sessionStore.setActiveRole(role);
  return mockApi({
    'GET /me': () =>
      jsonResponse(200, {
        id: 'user',
        login: 'user',
        fullName: 'Егор Иванов',
        companyRoles: client ? [role] : [],
        operatorRoles: client ? [] : [role],
        companies: client ? [{ id: 'c-1', name: 'Склад', status: 'ACTIVE' }] : [],
      }),
    'GET /notifications': () => jsonResponse(200, page([])),
    'GET /archive/requests': () => jsonResponse(200, page([row])),
    'GET /requests/r-1': () => jsonResponse(200, row),
    'GET /requests/r-1/history': () => jsonResponse(200, page([])),
    'POST /exports/requests': () => jsonResponse(202, { ...ready, status: 'QUEUED' }),
    'GET /exports/job-1': () => jsonResponse(200, ready),
    ...extra,
  });
}

describe('Архив и экспорт', () => {
  it('исправляет устаревший номер страницы, сохраняет фильтры и выгружает всю выборку', async () => {
    const user = userEvent.setup();
    const pages: number[] = [];
    const create = vi.fn(() => jsonResponse(202, ready));
    setup({
      'GET /archive/requests': (url) => {
        const number = Number(url.searchParams.get('page'));
        pages.push(number);
        return jsonResponse(200, {
          content: number === 1 ? [row] : [],
          page: { number, size: 20, totalElements: 21, totalPages: 2 },
        });
      },
      'POST /exports/requests': create,
    });
    const { router } = renderApp('/archive?status=CLOSED&segment=SMB&closedFrom=2026-11-01&page=8');
    await screen.findByText(row.number);
    expect(pages).toEqual([8, 1]);
    expect(new URLSearchParams(router.state.location.search).get('page')).toBe('1');
    expect(screen.getByText(texts.requests.prev)).toBeEnabled();
    expect(screen.getByText(texts.requests.next)).toBeDisabled();
    await user.click(screen.getByTestId('export-csv'));
    await waitFor(() =>
      expect(create).toHaveBeenCalledWith(
        expect.anything(),
        expect.objectContaining({
          body: JSON.stringify({
            format: 'CSV',
            filters: { status: ['CLOSED'], segment: ['SMB'], closedFrom: '2026-11-01', timezone },
          }),
        }),
      ),
    );
  });
  it('возвращается на первую страницу, если после фильтрации осталась только она', async () => {
    setup({
      'GET /archive/requests': (url) =>
        jsonResponse(200, {
          content: Number(url.searchParams.get('page')) === 0 ? [row] : [],
          page: { number: Number(url.searchParams.get('page')), size: 20, totalElements: 1, totalPages: 1 },
        }),
    });
    const { router } = renderApp('/archive?status=CLOSED&page=2');
    await screen.findByText(row.number);
    expect(router.state.location.search).toBe('?status=CLOSED');
    expect(screen.getByTestId('export-csv')).toBeEnabled();
  });
  it('не разрешает CSV для пустой выборки', async () => {
    setup({ 'GET /archive/requests': () => jsonResponse(200, page([])) });
    renderApp('/archive');
    await screen.findByText(t.empty);
    expect(screen.getByTestId('export-csv')).toBeDisabled();
  });
  it.each(['FAILED', 'EXPIRED', 'READY'])(
    'без параметров запуска предлагает новую выгрузку из архива (%s)',
    async (status) => {
      const user = userEvent.setup();
      const create = vi.fn(() => jsonResponse(202, ready));
      setup({
        'GET /exports/job-1': () => jsonResponse(200, { ...ready, status, downloadUrl: null }),
        'POST /exports/requests': create,
      });
      renderApp('/exports/job-1');
      await user.click(await screen.findByRole('button', { name: 'Начать новую выгрузку' }));
      expect(await screen.findByTestId('archive-page')).toBeVisible();
      expect(create).not.toHaveBeenCalled();
    },
  );
  it('после обновления страницы PDF без кэша сохраняется переход к заявке', async () => {
    setup({
      'GET /exports/job-1': () => jsonResponse(200, { ...ready, status: 'FAILED', format: 'PDF', downloadUrl: null }),
    });
    renderApp('/exports/job-1?requestId=r-1');
    await userEvent.click(await screen.findByRole('button', { name: 'Начать новую выгрузку' }));
    expect(await screen.findByTestId('request-card-number')).toHaveTextContent(row.number);
  });
  it('по уведомлению об истёкшем PDF можно вернуться к исходной заявке без кэша', async () => {
    const user = userEvent.setup();
    const note = {
      id: 'n-1',
      eventType: 'EXPORT_READY',
      requestId: row.id,
      payload: { exportId: ready.id },
      createdAt: row.createdAt,
    };
    setup({
      'GET /notifications': () => jsonResponse(200, page([note])),
      'POST /notifications/n-1/read': () => jsonResponse(204),
      'GET /exports/job-1': () => jsonResponse(200, { ...ready, status: 'EXPIRED', format: 'PDF', downloadUrl: null }),
    });
    renderApp('/notifications');
    await user.click(await screen.findByText('Экспорт готов к скачиванию'));
    await user.click(await screen.findByRole('button', { name: 'Начать новую выгрузку' }));
    expect(await screen.findByTestId('request-card-number')).toHaveTextContent(row.number);
  });
  it('обновляет состояние фоновой задачи до готовности без повторного запуска', async () => {
    const read = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse(200, { ...ready, status: 'RUNNING', downloadUrl: null }))
      .mockImplementation(() => jsonResponse(200, ready));
    const create = vi.fn(() => jsonResponse(202, ready));
    setup({ 'GET /exports/job-1': read, 'POST /exports/requests': create });
    const user = userEvent.setup();
    renderApp('/archive');
    await screen.findByText(row.number);
    await user.click(screen.getByTestId('export-csv'));
    expect(await screen.findByText(t.running)).toBeVisible();
    expect(await screen.findByTestId('export-download', {}, { timeout: 4000 })).toBeEnabled();
    expect(read).toHaveBeenCalledTimes(2);
    expect(create).toHaveBeenCalledOnce();
  }, 8000);
  it('сохраняет файл один раз после ухода со страницы во время скачивания', async () => {
    const user = userEvent.setup();
    let finish!: (response: Response) => void;
    const pending = new Promise<Response>((resolve) => {
      finish = resolve;
    });
    const download = vi.fn(() => pending);
    setup({ 'GET /exports/job-1/download': download });
    const save = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});
    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:test');
    renderApp('/exports/job-1');
    await user.click(await screen.findByTestId('export-download'));
    await waitFor(() => expect(download).toHaveBeenCalledOnce());
    await user.click(screen.getByText(t.back));
    await screen.findByTestId('archive-page');
    expect(screen.queryByTestId('export-page')).toBeNull();
    expect(save).not.toHaveBeenCalled();
    finish(new Response('abc', { headers: { 'Content-Type': 'text/csv' } }));
    await waitFor(() => expect(save).toHaveBeenCalledOnce());
    expect(save.mock.contexts[0]).toMatchObject({ download: 'export-job-1.csv' });
    expect(download).toHaveBeenCalledOnce();
  });
  it('повторно использованная ссылка не скачивается автоматически', async () => {
    const download = vi.fn(() => jsonResponse(404, { code: 'NOT_FOUND' }));
    setup({ 'GET /exports/job-1/download': download });
    renderApp('/exports/job-1');
    await userEvent.click(await screen.findByTestId('export-download'));
    expect(await screen.findByText(t.unavailable)).toBeVisible();
    expect(download).toHaveBeenCalledOnce();
    expect(screen.queryByTestId('export-download')).toBeNull();
  });
  it('не показывает данные чужого задания', async () => {
    setup({ 'GET /exports/job-1': () => jsonResponse(404, { code: 'NOT_FOUND' }) });
    renderApp('/exports/job-1');
    expect(await screen.findByText(t.missing)).toBeVisible();
    expect(screen.queryByTestId('export-download')).toBeNull();
  });
  it('переходит по страницам и сбрасывает номер при смене фильтра', async () => {
    const user = userEvent.setup();
    setup({
      'GET /archive/requests': (url) => {
        const number = Number(url.searchParams.get('page'));
        return jsonResponse(200, {
          content: [{ ...row, number: 'T-' + number }],
          page: { number, size: 20, totalElements: 21, totalPages: 2 },
        });
      },
    });
    renderApp('/archive');
    await user.click(await screen.findByText(texts.requests.next));
    expect(await screen.findByText('T-1')).toBeVisible();
    await user.selectOptions(screen.getByTestId('archive-status'), 'CANCELLED');
    expect(await screen.findByText('T-0')).toBeVisible();
    expect(screen.getByText(texts.requests.prev)).toBeDisabled();
  });
  it('меню и маршруты открыты только ролям из ArchiveService', () => {
    const allowed: Role[] = ['CLIENT_OWNER', 'CLIENT_REQUESTER', 'SALES_MANAGER', 'COORDINATOR', 'B2B_HEAD'];
    for (const role of [
      ...allowed,
      'ADMIN',
      'CLIENT_ADMIN',
      'TECH_SPECIALIST',
      'ENGINEER',
      'LAWYER',
      'FINANCE_CONTROLLER',
      'PROCUREMENT_SPECIALIST',
      null,
    ] as const) {
      const access = role !== null && allowed.includes(role);
      expect(menuFor(role).some((i) => i.path === '/archive')).toBe(access);
      expect(canAccess(routeAccess.archive, role)).toBe(access);
    }
  });
  it('передаёт в CSV те же фильтры, что в списке, без пагинации. Повторяет выгрузку после ошибки', async () => {
    const user = userEvent.setup();
    const lists: URL[] = [];
    const commands: RequestInit[] = [];
    setup({
      'GET /archive/requests': (url) => {
        lists.push(url);
        return jsonResponse(200, page([row]));
      },
      'POST /exports/requests': (_, init) => {
        commands.push(init);
        return jsonResponse(202, { ...ready, id: 'job-' + commands.length, status: 'QUEUED' });
      },
      'GET /exports/job-1': () => jsonResponse(200, { ...ready, status: 'FAILED' }),
      'GET /exports/job-2': () =>
        jsonResponse(200, { ...ready, id: 'job-2', downloadUrl: '/api/v1/exports/job-2/download?token=token-2' }),
    });
    renderApp('/archive');
    await screen.findByText(row.number);
    expect(lists[0]?.searchParams.has('status')).toBe(false);
    await user.selectOptions(screen.getByTestId('archive-status'), 'CLOSED');
    await user.selectOptions(screen.getByTestId('archive-segment'), 'SMB');
    fireEvent.change(screen.getByTestId('archive-from'), { target: { value: '2026-11-01' } });
    fireEvent.change(screen.getByTestId('archive-to'), { target: { value: '2026-10-01' } });
    expect(await screen.findByText(t.invalidDates)).toBeVisible();
    expect(screen.getByTestId('export-csv')).toBeDisabled();
    fireEvent.change(screen.getByTestId('archive-to'), { target: { value: '2026-11-30' } });
    await waitFor(() => expect(screen.getByTestId('export-csv')).toBeEnabled());
    const dates = { closedFrom: '2026-11-01', closedTo: '2026-11-30', timezone };
    expect(Object.fromEntries(lists.at(-1)!.searchParams)).toEqual({
      ...dates,
      status: 'CLOSED',
      segment: 'SMB',
      page: '0',
      size: '20',
    });
    await user.click(screen.getByTestId('export-csv'));
    await user.click(await screen.findByTestId('export-retry'));
    expect(await screen.findByTestId('export-download')).toBeEnabled();
    expect(commands).toHaveLength(2);
    for (const cmd of commands) {
      expect(JSON.parse(String(cmd.body))).toEqual({
        format: 'CSV',
        filters: { ...dates, status: ['CLOSED'], segment: ['SMB'] },
      });
      expect(new Headers(cmd.headers).get('Idempotency-Key')).toBeTruthy();
    }
  });
  it('клиент возвращается к фильтрам из карточки и запрашивает PDF одной заявки', async () => {
    const user = userEvent.setup();
    const create = vi.fn(() => jsonResponse(202, { ...ready, format: 'PDF' }));
    setup(
      { 'POST /exports/requests': create, 'GET /exports/job-1': () => jsonResponse(200, { ...ready, format: 'PDF' }) },
      true,
    );
    renderApp('/archive?status=CLOSED');
    await user.click(await screen.findByText(row.number));
    await user.click(await screen.findByText(t.back));
    expect(await screen.findByTestId('archive-status')).toHaveValue('CLOSED');
    await user.click(await screen.findByText(row.number));
    await user.click(await screen.findByTestId('export-pdf'));
    expect(await screen.findByText(t.pdfTitle)).toBeInTheDocument();
    expect(create).toHaveBeenCalledWith(
      expect.anything(),
      expect.objectContaining({ body: JSON.stringify({ format: 'PDF', requestId: 'r-1' }) }),
    );
  });
  it('из уведомления открывается статус выгрузки. Скачивание передаёт роль, токен и JWT один раз', async () => {
    const user = userEvent.setup();
    const note = {
      id: 'n-1',
      eventType: 'EXPORT_READY',
      requestId: row.id,
      payload: { exportId: ready.id },
      createdAt: row.createdAt,
    };
    const read = vi.fn(() => jsonResponse(204));
    const download = vi.fn((url: URL, init: RequestInit) => {
      expect(url.searchParams.get('token')).toBe('token-1');
      const headers = new Headers(init.headers);
      expect(headers.get('Authorization')).toBe('Bearer jwt');
      expect(headers.get('X-Active-Role')).toBe('SALES_MANAGER');
      return new Response('abc', { headers: { 'Content-Type': 'text/csv; charset=utf-8' } });
    });
    setup({
      'GET /notifications': () => jsonResponse(200, page([note])),
      'POST /notifications/n-1/read': read,
      'GET /exports/job-1/download': download,
    });
    const save = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});
    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:test');
    renderApp('/notifications');
    await user.click(await screen.findByText('Экспорт готов к скачиванию'));
    await user.click(await screen.findByTestId('export-download'));
    expect(await screen.findByText(t.downloaded)).toBeVisible();
    expect(screen.queryByTestId('export-download')).toBeNull();
    expect(read).toHaveBeenCalledOnce();
    expect(download).toHaveBeenCalledOnce();
    expect(save).toHaveBeenCalledOnce();
  });
  it.each(['EXPIRED', 'READY'] as const)('нет скачивания при недоступной ссылке (%s)', async (status) => {
    setup({ 'GET /exports/job-1': () => jsonResponse(200, { ...ready, status, downloadUrl: null }) });
    renderApp('/exports/job-1');
    expect(await screen.findByText(status === 'EXPIRED' ? t.expired : t.unavailable)).toBeVisible();
    expect(screen.queryByTestId('export-download')).toBeNull();
  });
  it('не использует внутренний адрес ядра, чужую ссылку или другой домен', () => {
    for (const downloadUrl of [
      '/internal/v1/exports/job-1/download?token=t',
      '/api/v1/exports/job-2/download?token=t',
      'https://example.test/api/v1/exports/job-1/download?token=t',
    ])
      expect(exportPath({ ...ready, downloadUrl })).toBeNull();
  });
});
