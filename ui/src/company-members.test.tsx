import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, it, expect, vi } from 'vitest';
import { queryKeys } from './api/endpoints';
import type { CompanyRole, CompanyStatus, CompanyMemberView } from './api/types';
import { sessionStore } from './session/storage';
import { jsonResponse, mockApi, renderApp } from './test/utils';
import { texts } from './texts/ru';

const t = texts.company;
const owner: CompanyMemberView = {
  userId: 'owner',
  login: 'owner',
  fullName: 'Нина Ветрова',
  roles: ['CLIENT_OWNER'],
  addedAt: '2026-01-15T12:00:00Z',
};
const member: CompanyMemberView = {
  ...owner,
  userId: 'worker',
  login: 'ivan',
  fullName: 'Иван Волков',
  roles: ['CLIENT_REQUESTER'],
};
const company = { id: 'c', name: 'Вектор', inn: '9977004455', legalAddress: 'Москва', confirmedAt: owner.addedAt };
const path = '/companies/c/members';
function setup(role: CompanyRole, extra: Parameters<typeof mockApi>[0] = {}, status: CompanyStatus = 'ACTIVE') {
  const user = userEvent.setup();
  sessionStore.setToken('jwt', 28800);
  sessionStore.setActiveRole(role);
  const list = vi.fn(() => jsonResponse(200, { content: [owner, member] }));
  const me = {
    id: role === 'CLIENT_OWNER' ? 'owner' : 'admin',
    fullName: 'Мария',
    login: 'maria',
    companyRoles: [role],
    companies: [{ ...company, status }],
  };
  mockApi({
    'GET /me': () => jsonResponse(200, me),
    'GET /companies/c': () => jsonResponse(200, { ...company, status }),
    'GET /notifications': () => jsonResponse(200, { content: [], page: { totalElements: 0 } }),
    ['GET ' + path]: list,
    ...extra,
  });
  const { queryClient, router } = renderApp('/company');
  return { user, list, queryClient, router };
}
describe('UI-04. Сотрудники компании', () => {
  it.each([
    ['CLIENT_REQUESTER', 'ACTIVE'],
    ['CLIENT_OWNER', 'PENDING'],
    ['CLIENT_OWNER', 'REJECTED'],
  ] as const)('нет запроса сотрудников для %s при %s', async (role, status) => {
    const { list } = setup(role, {}, status);
    await screen.findByTestId('company-page');
    expect(list).not.toHaveBeenCalled();
    expect(screen.queryByTestId('member-add')).toBeNull();
    if (status !== 'ACTIVE') expect(screen.getByText(t.inactive)).toBeVisible();
  });
  it('администратор не управляет владельцем и добавляет сотрудника с двумя ролями', async () => {
    const post = vi.fn((..._args: [URL, RequestInit]) => jsonResponse(201, member));
    const { user, list } = setup('CLIENT_ADMIN', { ['POST ' + path]: post });
    const row = await screen.findByTestId('member-row-owner');
    expect(within(row).queryByRole('button')).toBeNull();
    await user.click(screen.getByTestId('member-add'));
    expect(screen.queryByRole('checkbox', { name: texts.roles.CLIENT_OWNER })).toBeNull();
    await user.type(screen.getByTestId('member-login'), '  Demo.User ');
    await user.click(screen.getByRole('checkbox', { name: texts.roles.CLIENT_ADMIN }));
    await user.click(screen.getByTestId('member-submit'));
    await waitFor(() => expect(list).toHaveBeenCalledTimes(2));
    expect(post).toHaveBeenCalledOnce();
    const init = post.mock.calls[0]!;
    expect(new Headers(init[1].headers).get('X-Active-Role')).toBe('CLIENT_ADMIN');
    expect(JSON.parse(String(init[1].body))).toEqual({
      login: 'Demo.User',
      roles: ['CLIENT_REQUESTER', 'CLIENT_ADMIN'],
    });
  });
  it.each(['USER_NOT_FOUND', 'USER_ALREADY_IN_COMPANY', 'MEMBER_ALREADY_EXISTS'])(
    'оставляет логин в форме при %s',
    async (code) => {
      const { user, list } = setup('CLIENT_OWNER', {
        ['POST ' + path]: () => jsonResponse(code === 'USER_NOT_FOUND' ? 422 : 409, { code }),
      });
      await user.click(await screen.findByTestId('member-add'));
      await user.type(screen.getByTestId('member-login'), 'alex');
      await user.click(screen.getByTestId('member-submit'));
      expect(await screen.findByText(texts.errors[code]!)).toBeVisible();
      expect(screen.getByTestId('member-login')).toHaveValue('alex');
      expect(list).toHaveBeenCalledOnce();
      expect(screen.queryByText(t.added)).toBeNull();
    },
  );
  it('владелец сохраняет свою роль при редактировании, удалить его нельзя', async () => {
    const { user } = setup('CLIENT_OWNER');
    const row = within(await screen.findByTestId('member-row-owner'));
    expect(row.queryByText(t.remove)).toBeNull();
    await user.click(row.getByText(t.edit));
    const checkbox = screen.getByRole('checkbox', { name: texts.roles.CLIENT_OWNER });
    expect(checkbox).toBeChecked();
    expect(checkbox).toBeDisabled();
  });
  it('отправляет полный новый набор ролей и показывает ошибку поля', async () => {
    const put = vi.fn((..._args: [URL, RequestInit]) =>
      jsonResponse(422, {
        code: 'VALIDATION_FAILED',
        violations: [{ field: 'roles', code: 'INVALID', message: 'Проверьте выбранные роли' }],
      }),
    );
    const { user } = setup('CLIENT_ADMIN', { ['PUT ' + path + '/worker/roles']: put });
    await user.click(within(await screen.findByTestId('member-row-worker')).getByText(t.edit));
    await user.click(screen.getByRole('checkbox', { name: texts.roles.CLIENT_REQUESTER }));
    await user.click(screen.getByTestId('member-submit'));
    expect(screen.getByText(t.roleRequired)).toBeVisible();
    expect(put).not.toHaveBeenCalled();
    await user.click(screen.getByRole('checkbox', { name: texts.roles.CLIENT_ADMIN }));
    await user.click(screen.getByTestId('member-submit'));
    expect(await screen.findByText('Проверьте выбранные роли')).toBeVisible();
    expect(JSON.parse(String(put.mock.calls[0]![1].body))).toEqual({ roles: ['CLIENT_ADMIN'] });
  });
  it('перечитывает изменённые роли после успешного ответа', async () => {
    const updated = { ...member, roles: ['CLIENT_ADMIN', 'CLIENT_REQUESTER'] };
    const { user, list } = setup('CLIENT_OWNER', {
      ['PUT ' + path + '/worker/roles']: () => jsonResponse(200, updated),
    });
    await user.click(within(await screen.findByTestId('member-row-worker')).getByText(t.edit));
    await user.click(screen.getByRole('checkbox', { name: texts.roles.CLIENT_ADMIN }));
    list.mockImplementation(() => jsonResponse(200, { content: [owner, updated] }));
    await user.click(screen.getByTestId('member-submit'));
    await waitFor(() => expect(screen.getByTestId('member-row-worker')).toHaveTextContent(texts.roles.CLIENT_ADMIN));
    expect(list).toHaveBeenCalledTimes(2);
  });
  it('удаляет только после подтверждения и перечитывает список', async () => {
    const remove = vi.fn(() => jsonResponse(204));
    const { user, list } = setup('CLIENT_OWNER', { ['DELETE ' + path + '/worker']: remove });
    await user.click(within(await screen.findByTestId('member-row-worker')).getByText(t.remove));
    expect(screen.getByRole('dialog')).toHaveTextContent(member.login);
    expect(screen.getByRole('dialog')).toHaveTextContent(t.removeHint);
    expect(remove).not.toHaveBeenCalled();
    list.mockImplementation(() => jsonResponse(200, { content: [owner] }));
    await user.click(screen.getByTestId('member-submit'));
    await waitFor(() => expect(screen.queryByTestId('member-row-worker')).toBeNull());
    expect(remove).toHaveBeenCalledOnce();
  });
  it('обновляет профиль при отзыве членства и скрывает список', async () => {
    const me = vi
      .fn(() => jsonResponse(200, { id: 'admin', login: 'maria', companyRoles: [], companies: [] }))
      .mockImplementationOnce(() =>
        jsonResponse(200, {
          id: 'admin',
          login: 'maria',
          companyRoles: ['CLIENT_ADMIN'],
          companies: [{ ...company, status: 'ACTIVE' }],
        }),
      );
    const { user, queryClient, router } = setup('CLIENT_ADMIN', {
      'GET /me': me,
      ['DELETE ' + path + '/worker']: () => jsonResponse(403, { code: 'MEMBERSHIP_REVOKED' }),
    });
    await user.click(within(await screen.findByTestId('member-row-worker')).getByText(t.remove));
    await user.click(screen.getByTestId('member-submit'));
    await screen.findByTestId('company-new');
    expect(router.state.location.pathname).toBe('/company/new');
    expect(screen.queryByRole('dialog')).toBeNull();
    const toast = await screen.findByTestId('toast');
    expect(toast).toHaveTextContent(texts.errors.MEMBERSHIP_REVOKED!);
    await waitFor(() => expect(toast).toBeVisible());
    expect(queryClient.getQueryData(queryKeys.members('c'))).toBeUndefined();
    expect(queryClient.getQueryData(queryKeys.company('c'))).toBeUndefined();
    expect(queryClient.getQueryData(queryKeys.me)).toMatchObject({ companies: [] });
    expect(screen.queryByTestId('company-members')).toBeNull();
    expect(screen.queryByText(t.removed)).toBeNull();
  });
  it('при ACCESS_DENIED и смене роли очищает данные администратора без сообщения об исключении', async () => {
    const profile = { id: 'admin', login: 'maria', companies: [{ ...company, status: 'ACTIVE' }] };
    const me = vi
      .fn(() => jsonResponse(200, { ...profile, companyRoles: ['CLIENT_REQUESTER'] }))
      .mockImplementationOnce(() => jsonResponse(200, { ...profile, companyRoles: ['CLIENT_ADMIN'] }));
    const { user, queryClient, router } = setup('CLIENT_ADMIN', {
      'GET /me': me,
      'GET /requests': () => jsonResponse(200, { content: [], page: { totalElements: 0 } }),
      ['DELETE ' + path + '/worker']: () => jsonResponse(403, { code: 'ACCESS_DENIED' }),
    });
    await user.click(within(await screen.findByTestId('member-row-worker')).getByText(t.remove));
    queryClient.setQueryData(queryKeys.request('old'), { id: 'old' });
    await user.click(screen.getByTestId('member-submit'));
    await waitFor(() => expect(sessionStore.getActiveRole()).toBe('CLIENT_REQUESTER'));
    await waitFor(() => expect(router.state.location.pathname).toBe('/requests'));
    expect(queryClient.getQueryData(queryKeys.members('c'))).toBeUndefined();
    expect(queryClient.getQueryData(queryKeys.request('old'))).toBeUndefined();
    expect(queryClient.getQueryData(queryKeys.me)).toMatchObject({ companyRoles: ['CLIENT_REQUESTER'] });
    expect(screen.queryByText(texts.errors.MEMBERSHIP_REVOKED!)).toBeNull();
  });
});
describe('Повторная регистрация', () => {
  it('при ошибке повторной подачи сохраняет исправления', async () => {
    const { user } = setup(
      'CLIENT_OWNER',
      { 'POST /companies': () => jsonResponse(409, { code: 'COMPANY_INN_EXISTS' }) },
      'REJECTED',
    );
    await user.click(await screen.findByTestId('company-new-resubmit'));
    await user.type(await screen.findByTestId('company-new-name'), ' Плюс');
    await user.click(screen.getByTestId('company-new-submit'));
    await screen.findByTestId('company-new-error');
    expect(screen.getByTestId('company-new-name')).toHaveValue('Вектор Плюс');
    expect(screen.queryByText(texts.companyNew.pendingIntro)).toBeNull();
  });
  it('владелец исправляет отклонённую компанию и сразу видит «На подтверждении»', async () => {
    const post = vi.fn(() => jsonResponse(201, { ...company, name: 'Вектор Плюс', status: 'PENDING' }));
    const { user } = setup('CLIENT_OWNER', { 'POST /companies': post }, 'REJECTED');
    await user.click(await screen.findByTestId('company-new-resubmit'));
    const input = await screen.findByTestId('company-new-name');
    expect(input).toHaveValue(company.name);
    await user.type(input, ' Плюс');
    await user.click(screen.getByTestId('company-new-submit'));
    expect(await screen.findByText(texts.companyNew.pendingIntro)).toBeVisible();
    expect(screen.getByText('Вектор Плюс')).toBeVisible();
    expect(screen.getByText(texts.companyStatus.PENDING)).toBeVisible();
    expect(screen.queryByTestId('company-new')).toBeNull();
    expect(screen.queryByTestId('company-new-resubmit')).toBeNull();
    expect(post).toHaveBeenCalledOnce();
  });
});
