import { expect, test } from '@playwright/test';
import { randomUUID } from 'node:crypto';
import { act, auth, createDraft, demoPassword, get, login } from '../../lib/api';
import { apiUrl } from '../../lib/env';

const api = (path: string) => `${apiUrl}/api/v1${path}`;

test.describe('Приглашение наблюдателя через BFF', () => {
  test.skip(!demoPassword, 'Нужны стенд DEMO и переменная DEMO_PASSWORD');

  test('адресат без компании получает доступ к одной заявке только после принятия и до отзыва', async ({ request }) => {
    const owner = await login(request, 'a.sokolov');
    const ownerHeaders = { ...auth(owner.token), 'X-Active-Role': 'CLIENT_OWNER' };
    const loginName = `observer-${randomUUID()}`;
    const registered = await request.post(api('/auth/register'), {
      data: { login: loginName, fullName: 'Наблюдатель DEMO', email: `${loginName}@demo.test`, password: demoPassword },
    });
    expect(registered.status()).toBe(201);
    const observer = await login(request, loginName);
    const observerHeaders = auth(observer.token);
    const profile = await get<{ companies: unknown[] }>(request, observer.token, '/me');
    expect(profile.companies).toEqual([]);

    const draft = await createDraft(request, owner.token);
    await act(request, owner.token, `/requests/${draft.id}/submit`, { version: draft.version });
    const other = await createDraft(request, owner.token);
    const requestPath = `/requests/${draft.id}`;

    const invite = () =>
      request.post(api(`${requestPath}/invitations`), { headers: ownerHeaders, data: { login: loginName } });
    const created = await invite();
    expect(created.status()).toBe(201);
    const invitation = await created.json();
    expect(invitation.state).toBe('PENDING');
    const invitationPath = `/invitations/${invitation.id}`;
    expect(created.headers().location).toBe(`/api/v1${invitationPath}`);

    const notifications = await request.get(api('/notifications?unread=true'), { headers: observerHeaders });
    expect(notifications.status()).toBe(200);
    expect((await notifications.json()).content).toEqual(
      expect.arrayContaining([
        expect.objectContaining({
          eventType: 'REQUEST_INVITED',
          payload: expect.objectContaining({ invitationId: invitation.id, state: 'PENDING' }),
        }),
      ]),
    );
    const opened = await request.get(api(invitationPath), { headers: observerHeaders });
    expect(opened.status()).toBe(200);
    expect(await opened.json()).toMatchObject({ state: 'PENDING', requestId: draft.id });

    const reads = [requestPath, `${requestPath}/route`, `${requestPath}/history`];
    for (const path of reads) {
      expect((await request.get(api(path), { headers: observerHeaders })).status()).toBe(404);
    }

    const accepted = await request.post(api(`${invitationPath}/accept`), { headers: observerHeaders });
    expect(accepted.status()).toBe(200);
    expect(await accepted.json()).toMatchObject({ state: 'ACCEPTED' });
    for (const path of reads) {
      expect((await request.get(api(path), { headers: observerHeaders })).status()).toBe(200);
    }
    expect((await request.get(api(`/requests/${other.id}`), { headers: observerHeaders })).status()).toBe(404);

    const list = await request.get(api(`${requestPath}/invitations`), { headers: ownerHeaders });
    expect(list.status()).toBe(200);
    expect((await list.json()).content).toEqual(
      expect.arrayContaining([expect.objectContaining({ id: invitation.id, state: 'ACCEPTED' })]),
    );

    const revoked = await request.post(api(`${invitationPath}/revoke`), { headers: ownerHeaders });
    expect(revoked.status()).toBe(200);
    expect(await revoked.json()).toMatchObject({ state: 'REVOKED' });
    for (const path of reads) {
      expect((await request.get(api(path), { headers: observerHeaders })).status()).toBe(404);
    }

    const reinvited = await invite();
    expect(reinvited.status()).toBe(201);
    const next = await reinvited.json();
    const rejected = await request.post(api(`/invitations/${next.id}/reject`), { headers: observerHeaders });
    expect(rejected.status()).toBe(200);
    expect(await rejected.json()).toMatchObject({ state: 'REJECTED' });
    expect((await request.get(api(requestPath), { headers: observerHeaders })).status()).toBe(404);
  });
});
