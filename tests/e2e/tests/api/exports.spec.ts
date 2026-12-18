import { expect, test } from '@playwright/test';
import { createDraft, demoPassword, login } from '../../lib/api';
import { apiUrl } from '../../lib/env';

const url = (path: string) => `${apiUrl}/api/v1${path}`;

async function waitReady(request: Parameters<typeof login>[0], exportId: string, headers: { Authorization: string }) {
  const deadline = Date.now() + 30_000;
  while (Date.now() < deadline) {
    const response = await request.get(url(`/exports/${exportId}`), { headers });
    expect(response.status()).toBe(200);
    const body = await response.json();
    if (body.status === 'READY') return body;
    if (body.status === 'FAILED') {
      throw new Error(`Экспорт ${exportId} завершился ошибкой: ${JSON.stringify(body)}`);
    }
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
  throw new Error(`Экспорт ${exportId} не стал READY за 30 секунд`);
}

// Полный путь через BFF: постановка задания, READY, публичная ссылка, одноразовое скачивание.
test.describe('Архив и экспорт через BFF', () => {
  test.skip(!demoPassword, 'Нужны стенд DEMO и переменная DEMO_PASSWORD');

  test('CSV и PDF скачиваются по публичной ссылке, повторное скачивание — 404', async ({ request }) => {
    const client = await login(request, 'a.sokolov');
    const headers = { Authorization: `Bearer ${client.token}` };
    // Черновик гарантирует, что у клиента есть хотя бы одна видимая заявка для CSV и PDF.
    const draft = await createDraft(request, client.token);

    for (const format of ['CSV', 'PDF'] as const) {
      const body = format === 'CSV' ? { format, filters: {} } : { format, requestId: draft.id };
      const created = await request.post(url('/exports/requests'), { headers, data: body });
      expect(created.status()).toBe(202);
      const job = await created.json();

      const ready = await waitReady(request, job.id, headers);
      expect(ready.status).toBe('READY');
      expect(ready.downloadUrl).toMatch(new RegExp(`^/api/v1/exports/${job.id}/download\\?token=`));

      const file = await request.get(`${apiUrl}${ready.downloadUrl}`, { headers });
      expect(file.status()).toBe(200);
      expect(file.headers()['content-disposition']).toContain('attachment;');
      const bytes = await file.body();
      if (format === 'CSV') {
        expect(file.headers()['content-type']).toContain('text/csv');
        expect(bytes.subarray(0, 3)).toEqual(Buffer.from([0xef, 0xbb, 0xbf]));
        expect(bytes.toString('utf8')).toContain('number;status');
      } else {
        expect(file.headers()['content-type']).toContain('application/pdf');
        expect(bytes.subarray(0, 4).toString()).toBe('%PDF');
      }

      const afterDownload = await request.get(url(`/exports/${job.id}`), { headers });
      expect(afterDownload.status()).toBe(200);
      expect((await afterDownload.json()).downloadUrl).toBeUndefined();

      const repeated = await request.get(`${apiUrl}${ready.downloadUrl}`, { headers });
      expect(repeated.status()).toBe(404);
    }
  });
});
