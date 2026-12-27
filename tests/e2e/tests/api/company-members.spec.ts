import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { auth, createDraft, demoPassword, get, getRequest, login } from '../../lib/api';
import { apiUrl } from '../../lib/env';

const url = (path: string) => `${apiUrl}/api/v1${path}`;

test.describe('EC-17 Удаление сотрудника компании', () => {
  test.skip(!demoPassword, 'Нужны стенд DEMO и переменная DEMO_PASSWORD');

  test('новый участник получает и теряет доступ по членству, история заявки сохраняется', async ({ request }) => {
    const owner = await login(request, 't.morozova');
    const foreign = await login(request, 'n.fedorova');
    const company = (
      await get<{ companies: Array<{ id: string; name: string }> }>(request, owner.token, '/me')
    ).companies.find((item) => item.name === 'АО «Агрохолдинг Заря»');
    expect(company).toBeDefined();
    if (!company) return;

    const suffix = randomUUID().replaceAll('-', '').slice(0, 12);
    const temporaryPassword = randomUUID();
    const loginName = `qa-member-${suffix}`;
    const registered = await request.post(url('/auth/register'), {
      data: {
        login: loginName,
        password: temporaryPassword,
        fullName: 'Тест EC-17',
        email: `${loginName}@demo.test`,
      },
    });
    expect(registered.status()).toBe(201);
    const memberLogin = await request.post(url('/auth/login'), {
      data: { login: loginName, password: temporaryPassword },
    });
    expect(memberLogin.status()).toBe(200);
    const memberBody = (await memberLogin.json()) as { accessToken: string; user: { id: string } };
    const memberUser = memberBody.user;

    const membersPath = `/companies/${company.id}/members`;
    const added = await request.post(url(membersPath), {
      headers: auth(owner.token),
      data: { login: loginName, roles: ['CLIENT_ADMIN'] },
    });
    expect(added.status()).toBe(201);
    expect(await added.json()).toMatchObject({ userId: memberUser.id, roles: ['CLIENT_ADMIN'] });

    const roleSet = await request.put(url(`${membersPath}/${memberUser.id}/roles`), {
      headers: auth(owner.token),
      data: { roles: ['CLIENT_REQUESTER'] },
    });
    expect(roleSet.status()).toBe(200);
    expect(await roleSet.json()).toMatchObject({ userId: memberUser.id, roles: ['CLIENT_REQUESTER'] });

    const activeMemberLogin = await request.post(url('/auth/login'), {
      data: { login: loginName, password: temporaryPassword },
    });
    expect(activeMemberLogin.status()).toBe(200);
    const memberToken = ((await activeMemberLogin.json()) as { accessToken: string }).accessToken;
    const existing = await createDraft(request, owner.token);
    expect((await getRequest(request, memberToken, existing.id)).id).toBe(existing.id);
    const ownDraft = await createDraft(request, memberToken);
    expect((await getRequest(request, memberToken, ownDraft.id)).id).toBe(ownDraft.id);
    const foreignDraft = await createDraft(request, foreign.token);
    const foreignCard = await request.get(url(`/requests/${foreignDraft.id}`), { headers: auth(memberToken) });
    expect(foreignCard.status()).toBe(404);

    const history = () =>
      get<{ content: Array<{ id: string; action: string }> }>(request, owner.token, `/requests/${ownDraft.id}/history`);
    const before = await history();
    expect(before.content).toContainEqual(expect.objectContaining({ action: 'REQUEST_CREATED' }));
    const removed = await request.delete(url(`${membersPath}/${memberUser.id}`), { headers: auth(owner.token) });
    expect(removed.status()).toBe(204);
    for (const path of [`/requests/${ownDraft.id}`, `/requests/${ownDraft.id}/history`, `/requests/${existing.id}`]) {
      const denied = await request.get(url(path), { headers: auth(memberToken) });
      expect(denied.status()).toBe(403);
      expect(await denied.json()).toMatchObject({ code: 'MEMBERSHIP_REVOKED' });
    }

    const after = await history();
    expect(after.content).toEqual(expect.arrayContaining(before.content));
    const remaining = await get<{ content: Array<{ userId: string }> }>(request, owner.token, membersPath);
    expect(remaining.content.some((item) => item.userId === memberUser.id)).toBe(false);
  });
});
