import { expect, test } from '@playwright/test';
import { auth, createDraft, demoPassword, login } from '../../lib/api';
import { apiUrl } from '../../lib/env';

const url = (path: string) => `${apiUrl}/api/v1${path}`;

test.describe('EC-16 Доступ клиента только к заявкам своей компании', () => {
  test.skip(!demoPassword, 'Нужны стенд DEMO и переменная DEMO_PASSWORD');

  test('чужая заявка отсутствует в списке, карточке, истории и PDF-экспорте', async ({ request }) => {
    const owner = await login(request, 'a.sokolov');
    const outsider = await login(request, 'n.fedorova');
    const draft = await createDraft(request, owner.token);
    const ownerHeaders = auth(owner.token);
    const outsiderHeaders = auth(outsider.token);

    const ownCard = await request.get(url(`/requests/${draft.id}`), { headers: ownerHeaders });
    expect(ownCard.status()).toBe(200);

    const ownListResponse = await request.get(url('/requests?page=0&size=100'), { headers: ownerHeaders });
    expect(ownListResponse.status()).toBe(200);
    const ownList = await ownListResponse.json();
    expect(ownList.content.map((item: { id: string }) => item.id)).toContain(draft.id);

    const outsiderIds: string[] = [];
    let totalPages = 1;
    for (let page = 0; page < totalPages; page += 1) {
      const listResponse = await request.get(url(`/requests?page=${page}&size=100`), { headers: outsiderHeaders });
      expect(listResponse.status()).toBe(200);
      const list = await listResponse.json();
      expect(Array.isArray(list.content)).toBe(true);
      totalPages = list.page.totalPages;
      outsiderIds.push(...list.content.map((item: { id: string }) => item.id));
    }
    expect(outsiderIds).not.toContain(draft.id);

    const card = await request.get(url(`/requests/${draft.id}`), { headers: outsiderHeaders });
    expect(card.status()).toBe(404);

    const history = await request.get(url(`/requests/${draft.id}/history`), { headers: outsiderHeaders });
    expect(history.status()).toBe(404);

    const pdf = await request.post(url('/exports/requests'), {
      headers: outsiderHeaders,
      data: { format: 'PDF', requestId: draft.id },
    });
    expect(pdf.status()).toBe(404);
  });
});
