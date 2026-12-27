import { expect, test, type APIRequestContext } from '@playwright/test';
import { act, auth, createDraft, demoPassword, login, stageOf, type Req, type Stage } from '../../lib/api';
import { apiUrl } from '../../lib/env';

const activeHeaders = (token: string, role: string) => ({ ...auth(token), 'X-Active-Role': role });
const apiPath = (path: string) => `${apiUrl}/api/v1${path}`;

async function postAsRole<T>(
  request: APIRequestContext,
  token: string,
  role: string,
  path: string,
  data: Record<string, unknown>,
): Promise<T> {
  const response = await request.post(apiPath(path), {
    headers: activeHeaders(token, role),
    data,
  });
  if (!response.ok()) throw new Error(`POST ${path}: ${response.status()} ${await response.text()}`);
  return response.json() as Promise<T>;
}

test.describe('EC-18 Менеджер не согласует свою заявку', () => {
  test.skip(
    process.env.DEMO_FRESH !== '1' || !demoPassword,
    'Нужны одноразовая БД DEMO_FRESH=1 и переменная DEMO_PASSWORD',
  );

  test('запрещает самосогласование финансового этапа и оставляет его в очереди', async ({ request }) => {
    const client = await login(request, 'i.pavlova');
    const dualManager = await login(request, 'qa.dual');
    const tech = await login(request, 'p.orlov');
    const financier = await login(request, 's.belov');
    const draft = await createDraft(request, client.token, {
      address: 'Свердловская область, логистический центр Заря',
      requestedSpeedMbps: 1000,
      contactName: 'Ирина Павлова',
      contractPreference: 'CLIENT_FORM',
    });
    const path = `/requests/${draft.id}`;
    const submitted = await act(request, client.token, `${path}/submit`, { version: draft.version });
    expect(submitted.status).toBe('DATA_CHECK');

    const claimed = await postAsRole<Req>(request, dualManager.token, 'SALES_MANAGER', `${path}/claim`, {
      version: submitted.version,
    });
    expect(claimed.managerId).toBe(dualManager.userId);
    const terms = await postAsRole<Req>(request, dualManager.token, 'SALES_MANAGER', `${path}/commercial-terms`, {
      tariffType: 'INDIVIDUAL',
      discountPercent: '10.00',
      contractType: 'CLIENT_FORM',
      version: claimed.version,
    });
    const techStage = stageOf(terms, 'TECH_CHECK');
    const techClaim = await act<Stage>(request, tech.token, `/stages/${techStage.id}/claim`, {
      version: techStage.version,
    });
    await act(request, tech.token, `/stages/${techStage.id}/tech-result`, {
      result: 'AVAILABLE',
      version: techClaim.version,
    });

    const card = await getRequestWithRole(request, dualManager.token, 'SALES_MANAGER', draft.id);
    expect(card.status).toBe('IN_APPROVAL');
    const financeStage = stageOf(card, 'FINANCE_APPROVAL');
    expect(financeStage.status).toBe('QUEUED');

    const selfDecision = await request.post(apiPath(`/stages/${financeStage.id}/decision`), {
      headers: activeHeaders(dualManager.token, 'FINANCE_CONTROLLER'),
      data: { decision: 'APPROVE', version: financeStage.version },
    });
    expect(selfDecision.status()).toBe(403);
    expect(await selfDecision.json()).toMatchObject({ code: 'SELF_APPROVAL_FORBIDDEN' });

    const afterRefusal = await getRequestWithRole(request, dualManager.token, 'SALES_MANAGER', draft.id);
    expect(afterRefusal.status).toBe('IN_APPROVAL');
    expect(stageOf(afterRefusal, 'FINANCE_APPROVAL')).toMatchObject({
      id: financeStage.id,
      status: 'QUEUED',
    });

    const availableToOtherFinancier = await request.post(apiPath(`/stages/${financeStage.id}/claim`), {
      headers: activeHeaders(financier.token, 'FINANCE_CONTROLLER'),
      data: { version: financeStage.version },
    });
    expect(availableToOtherFinancier.status()).toBe(200);
    expect(await availableToOtherFinancier.json()).toMatchObject({ id: financeStage.id, status: 'IN_PROGRESS' });
  });
});

async function getRequestWithRole(
  request: APIRequestContext,
  token: string,
  role: string,
  requestId: string,
): Promise<Req> {
  const response = await request.get(apiPath(`/requests/${requestId}`), { headers: activeHeaders(token, role) });
  if (!response.ok()) throw new Error(`GET /requests/${requestId}: ${response.status()} ${await response.text()}`);
  return response.json() as Promise<Req>;
}
