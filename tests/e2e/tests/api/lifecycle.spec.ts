import { randomUUID } from 'node:crypto';
import { expect, test, type APIRequestContext } from '@playwright/test';
import { auth, demoPassword, get, login } from '../../lib/api';
import { apiUrl } from '../../lib/env';

const url = (path: string) => `${apiUrl}/api/v1${path}`;

async function registerAccount(request: APIRequestContext) {
  const suffix = randomUUID().replaceAll('-', '').slice(0, 12);
  const password = randomUUID();
  const response = await request.post(url('/auth/register'), {
    data: {
      login: `qa-lifecycle-${suffix}`,
      password,
      fullName: 'Тест жизненного цикла компании',
      email: `qa-lifecycle-${suffix}@demo.test`,
    },
  });
  expect(response.status()).toBe(201);
  const loginResponse = await request.post(url('/auth/login'), {
    data: { login: `qa-lifecycle-${suffix}`, password },
  });
  expect(loginResponse.status()).toBe(200);
  const user = (await loginResponse.json()) as { accessToken: string };
  return user.accessToken;
}

async function registerVectorCompany(request: APIRequestContext, ownerToken: string) {
  const response = await request.post(url('/companies'), {
    headers: { ...auth(ownerToken), 'Idempotency-Key': randomUUID() },
    data: {
      name: `ООО «Вектор QA ${randomUUID().slice(0, 8)}»`,
      inn: '7811001128',
      kpp: '781101001',
      ogrn: '1027811001129',
      legalAddress: 'г. Санкт-Петербург, ул. Тестовая, д. 1',
    },
  });
  expect(response.status()).toBe(201);
  const company = (await response.json()) as { id: string; status: string };
  expect(company.status).toBe('PENDING');
  return company.id;
}

async function companyEvents(request: APIRequestContext, token: string, companyId: string) {
  const page = await get<{ content: { eventType: string; payload?: { companyId?: string; reason?: string } }[] }>(
    request,
    token,
    '/notifications?page=0&size=100',
  );
  return page.content.filter((notice) => notice.payload?.companyId === companyId);
}

test.describe('SC-00 Регистрация компании', () => {
  test.skip(process.env.DEMO_FRESH !== '1' || !demoPassword, 'Регистрация требует чистого изолированного DEMO');

  test('SC-00: после отказа владелец повторно подаёт данные, администратор подтверждает компанию', async ({
    request,
  }) => {
    const ownerToken = await registerAccount(request);
    const companyId = await registerVectorCompany(request, ownerToken);
    const admin = await login(request, 'admin');
    const refusal = await request.post(url(`/admin/companies/${companyId}/reject`), {
      headers: auth(admin.token),
      data: { reason: 'Уточните реквизиты' },
    });
    expect(refusal.status()).toBe(200);
    expect(await refusal.json()).toMatchObject({ id: companyId, status: 'REJECTED' });
    expect(await registerVectorCompany(request, ownerToken)).toBe(companyId);

    const confirmation = await request.post(url(`/admin/companies/${companyId}/confirm`), {
      headers: auth(admin.token),
      data: { comment: 'Подтверждение новой компании SC-00' },
    });
    expect(confirmation.status()).toBe(200);
    expect(await confirmation.json()).toMatchObject({ id: companyId, status: 'ACTIVE' });

    const ownerProfile = await get<{
      companyRoles: string[];
      companies: Array<{ id: string; name: string; status: string }>;
    }>(request, ownerToken, '/me');
    expect(await companyEvents(request, ownerToken, companyId)).toContainEqual(
      expect.objectContaining({ eventType: 'COMPANY_CONFIRMED' }),
    );
    expect(ownerProfile.companyRoles).toContain('CLIENT_OWNER');
    expect(ownerProfile.companies).toContainEqual({ id: companyId, name: expect.any(String), status: 'ACTIVE' });
  });

  test('SC-00: администратор отклоняет компанию из сида, владелец видит причину', async ({ request }) => {
    const owner = await login(request, 'g.tikhonov');
    const admin = await login(request, 'admin');
    const profile = await get<{ companies: { id: string; status: string }[] }>(request, owner.token, '/me');
    expect(profile.companies).toHaveLength(1);
    const [company] = profile.companies;
    expect(company.status).toBe('PENDING');
    const reason = 'Документы не подтверждены';
    const rejected = await request.post(url(`/admin/companies/${company.id}/reject`), {
      headers: auth(admin.token),
      data: { reason },
    });
    expect(rejected.status()).toBe(200);
    expect(await rejected.json()).toMatchObject({ id: company.id, status: 'REJECTED', rejectReason: reason });
    expect(await companyEvents(request, owner.token, company.id)).toContainEqual(
      expect.objectContaining({ eventType: 'COMPANY_REJECTED', payload: expect.objectContaining({ reason }) }),
    );
  });

  test('SC-00: регистрация с ИНН, отсутствующим в справочнике, отклоняется', async ({ request }) => {
    const ownerToken = await registerAccount(request);
    const companyResponse = await request.post(url('/companies'), {
      headers: { ...auth(ownerToken), 'Idempotency-Key': randomUUID() },
      data: {
        name: `ООО «Фантом ${randomUUID().slice(0, 8)}»`,
        inn: '9977004455',
        legalAddress: 'г. Москва, тестовый адрес',
      },
    });
    expect(companyResponse.status()).toBe(422);
    expect(await companyResponse.json()).toMatchObject({ code: 'COMPANY_INN_NOT_FOUND' });
    const profile = await get<{ companies: unknown[] }>(request, ownerToken, '/me');
    expect(profile.companies).toHaveLength(0);
  });
});
