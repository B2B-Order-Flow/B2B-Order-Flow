import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, it, expect, vi } from 'vitest';
import { queryKeys } from './api/endpoints';
import type { CompanyRole } from './api/types';
import { sessionStore } from './session/storage';
import { jsonResponse, mockApi, renderApp } from './test/utils';
import { texts } from './texts/ru';

const t = texts.invitations;
const createdAt = '2026-12-10T10:00:00Z';
const item = {
  id: 'i',
  requestId: 'r',
  requestNumber: 'REQ-01',
  companyId: 'c',
  companyName: 'Вектор',
  invitedBy: 'owner',
  invitedByName: 'Иван',
  inviteeId: 'guest',
  inviteeLogin: 'guest',
  inviteeName: 'Анна',
  state: 'PENDING',
  accessRole: 'VIEWER',
  grantedAt: createdAt,
};
const row = {
  id: 'r',
  number: 'REQ-01',
  companyId: 'c',
  companyName: 'Вектор',
  createdBy: 'author',
  status: 'CLOSED',
  version: 1,
  createdAt,
};
const page = (content: unknown[]) => ({
  content,
  page: { number: 0, size: 20, totalElements: content.length, totalPages: 1 },
});
function setup(role: CompanyRole | null, extra: Parameters<typeof mockApi>[0] = {}, id = 'guest', cid = 'c') {
  sessionStore.setToken('jwt', 28800);
  sessionStore.setActiveRole(role);
  return mockApi({
    'GET /me': () =>
      jsonResponse(200, {
        id,
        login: id,
        fullName: 'Анна',
        operatorRoles: [],
        companyRoles: role ? [role] : [],
        companies: role ? [{ id: cid, status: 'ACTIVE', name: 'Вектор' }] : [],
      }),
    'GET /notifications': () => jsonResponse(200, page([])),
    'GET /requests': () => jsonResponse(200, page([row])),
    'GET /requests/r': () => jsonResponse(200, row),
    'GET /requests/r/route': () => jsonResponse(200, { stages: [] }),
    'GET /requests/r/history': () => jsonResponse(200, page([])),
    'GET /requests/r/invitations': () => jsonResponse(200, { content: [] }),
    'GET /invitations/i': () => jsonResponse(200, item),
    ...extra,
  });
}

describe('Приглашение в одну заявку', () => {
  it('из уведомления без компании открывает только приглашение, после принятия обновляет список и открывает просмотр', async () => {
    const user = userEvent.setup();
    const read = vi.fn(() => jsonResponse(204));
    const fetch = setup(null, {
      'GET /notifications': () =>
        jsonResponse(
          200,
          page([
            {
              id: 'n',
              requestId: 'r',
              payload: {
                invitationId: 'i',
                requestNumber: 'REQ-01',
                companyName: 'Вектор',
                invitedByName: 'Иван',
                state: 'PENDING',
                accessRole: 'VIEWER',
              },
              eventType: 'REQUEST_INVITED',
              createdAt,
            },
          ]),
        ),
      'POST /notifications/n/read': read,
      'POST /invitations/i/accept': () => jsonResponse(200, { ...item, state: 'ACCEPTED' }),
    });
    renderApp('/notifications');
    await user.click(within(await screen.findByTestId('notifications-row-n')).getByText(/REQ-01/));
    const accept = await screen.findByText(t.accept);
    expect(read).toHaveBeenCalledOnce();
    expect(fetch.mock.calls.some(([url]) => String(url).includes('/requests'))).toBe(false);
    expect(screen.queryByText(t.open)).toBeNull();
    await user.click(accept);
    await user.click(await screen.findByText(t.open));
    await screen.findByTestId('viewer-mode');
    expect(screen.getByTestId('request-card-history')).toBeInTheDocument();
    expect(screen.getByTestId('request-card-route')).toBeInTheDocument();
    expect(screen.queryByTestId('export-pdf')).toBeNull();
    const paths = fetch.mock.calls.map(([url]) => new URL(String(url), 'http://localhost').pathname);
    expect(paths).toContain('/api/v1/requests');
    expect(paths).not.toContain('/api/v1/requests/r/invitations');
    expect(paths).not.toContain('/api/v1/requests/r/revisions');
    const response = fetch.mock.calls.find(([url]) => String(url).endsWith('/accept'));
    expect(new Headers(response?.[1]?.headers).has('X-Active-Role')).toBe(false);
  });
  it('после отказа не предлагает открыть карточку', async () => {
    setup(null, { 'POST /invitations/i/reject': () => jsonResponse(200, { ...item, state: 'REJECTED' }) });
    renderApp('/invitations/i');
    await userEvent.click(await screen.findByText(t.reject));
    await screen.findByText(t.state.REJECTED);
    expect(screen.queryByText(t.open)).toBeNull();
    expect(screen.queryByText(t.accept)).toBeNull();
  });
  it('при конфликте перечитывает приглашение и убирает кнопки ответа', async () => {
    let revoked = false;
    setup(null, {
      'GET /invitations/i': () => jsonResponse(200, revoked ? { ...item, state: 'REVOKED' } : item),
      'POST /invitations/i/accept': () => {
        revoked = true;
        return jsonResponse(409, { code: 'INVITATION_NOT_PENDING', retryable: false });
      },
    });
    renderApp('/invitations/i');
    await userEvent.click(await screen.findByText(t.accept));
    await screen.findByText(t.state.REVOKED);
    expect(screen.queryByText(t.accept)).toBeNull();
    expect(screen.queryByText(t.open)).toBeNull();
  });
  it('при потере доступа скрывает открытую карточку и очищает список', async () => {
    let revoked = false;
    setup(
      'CLIENT_OWNER',
      {
        'GET /requests/r': () =>
          revoked ? jsonResponse(404, { code: 'NOT_FOUND', retryable: false }) : jsonResponse(200, row),
      },
      'guest',
      'other',
    );
    const { queryClient } = renderApp('/requests/r');
    await screen.findByTestId('viewer-mode');
    expect(screen.queryByTestId('invitations')).toBeNull();
    queryClient.setQueryData(queryKeys.requests({}), page([row]));
    revoked = true;
    await queryClient.invalidateQueries({ queryKey: queryKeys.request('r'), exact: true });
    await waitFor(() => expect(screen.queryByTestId('request-card')).toBeNull());
    await waitFor(() => expect(queryClient.getQueryData(queryKeys.requests({}))).toBeUndefined());
  });
  it('владелец исправляет неизвестный логин и отправляет приглашение с ключом идемпотентности', async () => {
    const user = userEvent.setup();
    let created = false;
    const fetch = setup(
      'CLIENT_OWNER',
      {
        'GET /requests/r/invitations': () => jsonResponse(200, { content: created ? [item] : [] }),
        'POST /requests/r/invitations': (_, init) => {
          created = JSON.parse(String(init.body)).login === 'guest';
          return created
            ? jsonResponse(201, item)
            : jsonResponse(422, {
                code: 'USER_NOT_FOUND',
                retryable: false,
                violations: [{ field: 'login', message: 'Неизвестный пользователь' }],
              });
        },
      },
      'owner',
    );
    renderApp('/requests/r');
    await screen.findByText(t.empty);
    await user.click(screen.getByText(t.invite));
    const input = await screen.findByTestId('invite-login');
    await user.type(input, 'absent');
    await user.click(screen.getByTestId('invite-confirm'));
    await screen.findByText(t.unknownLogin);
    expect(input).toHaveValue('absent');
    await user.clear(input);
    await user.type(input, ' guest ');
    await user.click(screen.getByTestId('invite-confirm'));
    await screen.findByText(t.state.PENDING);
    const post = fetch.mock.calls.filter(([, init]) => init?.method === 'POST').at(-1);
    expect(new Headers(post?.[1]?.headers).get('Idempotency-Key')).toBeTruthy();
  });
  it('при повторном приглашении показывает ошибку и обновляет список', async () => {
    const user = userEvent.setup();
    const create = vi.fn(() => jsonResponse(409, { code: 'INVITATION_ALREADY_EXISTS', retryable: false }));
    setup(
      'CLIENT_OWNER',
      {
        'GET /requests/r/invitations': () => jsonResponse(200, { content: create.mock.calls.length ? [item] : [] }),
        'POST /requests/r/invitations': create,
      },
      'owner',
    );
    renderApp('/requests/r');
    await screen.findByText(t.empty);
    await user.click(screen.getByText(t.invite));
    await user.type(await screen.findByTestId('invite-login'), 'guest');
    await user.click(screen.getByTestId('invite-confirm'));
    await screen.findByText(t.duplicate);
    await screen.findByText(t.state.PENDING);
    expect(create).toHaveBeenCalledOnce();
  });
  it('по прямой ссылке на чужой черновик открывает только просмотр', async () => {
    setup(
      'CLIENT_REQUESTER',
      { 'GET /requests/r': () => jsonResponse(200, { ...row, status: 'DRAFT' }) },
      'guest',
      'other',
    );
    const { router } = renderApp('/requests/r/edit');
    await screen.findByTestId('viewer-mode');
    expect(router.state.location.pathname).toBe('/requests/r');
  });
  it('после отзыва приглашения сохраняет самостоятельные права владельца', async () => {
    setup('CLIENT_OWNER', { 'GET /invitations/i': () => jsonResponse(200, { ...item, state: 'REVOKED' }) });
    const user = userEvent.setup();
    renderApp('/invitations/i');
    await screen.findByText(t.state.REVOKED);
    await user.click(screen.getByRole('link', { name: t.shared }));
    await user.click(await screen.findByTestId('requests-row-REQ-01'));
    await screen.findByTestId('invitations');
    expect(screen.queryByTestId('viewer-mode')).toBeNull();
  });
  it.each(['PENDING', 'ACCEPTED'])('автор отзывает %s только после подтверждения', async (state) => {
    const user = userEvent.setup();
    const revoke = vi.fn(() => jsonResponse(200, { ...item, state: 'REVOKED' }));
    setup(
      'CLIENT_REQUESTER',
      {
        'GET /requests/r/invitations': () =>
          jsonResponse(200, { content: [{ ...item, state: revoke.mock.calls.length ? 'REVOKED' : state }] }),
        'POST /invitations/i/revoke': revoke,
      },
      'author',
    );
    renderApp('/requests/r');
    await user.click(await screen.findByText(t.revoke));
    expect(revoke).not.toHaveBeenCalled();
    await user.click(within(await screen.findByRole('dialog')).getByTestId('invite-confirm'));
    await screen.findByText(t.state.REVOKED);
    expect(revoke).toHaveBeenCalledOnce();
    expect(screen.queryByTestId('invite-confirm')).toBeNull();
  });
  it.each(['CLIENT_ADMIN', 'CLIENT_REQUESTER'] as const)(
    'роль %s без права управления не получает список приглашений',
    async (role) => {
      const fetch = setup(role);
      renderApp('/requests/r');
      await screen.findByTestId('request-card');
      expect(screen.queryByTestId('invitations')).toBeNull();
      expect(fetch.mock.calls.some(([url]) => String(url).endsWith('/invitations'))).toBe(false);
    },
  );
});
