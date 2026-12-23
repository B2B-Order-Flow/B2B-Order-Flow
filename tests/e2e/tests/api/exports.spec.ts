import { expect, test } from '@playwright/test';
import { auth, createDraft, demoPassword, login } from '../../lib/api';
import { apiUrl } from '../../lib/env';
import { downloadExport } from '../../lib/exports';

const url = (path: string) => `${apiUrl}/api/v1${path}`;

// Полный путь через BFF: постановка задания, READY, публичная ссылка, одноразовое скачивание.
test.describe('Архив и экспорт через BFF', () => {
  test.skip(!demoPassword, 'Нужны стенд DEMO и переменная DEMO_PASSWORD');

  test('CSV и PDF скачиваются по публичной ссылке, повторное скачивание — 404', async ({ request }) => {
    const client = await login(request, 'a.sokolov');
    const headers = auth(client.token);
    const other = await login(request, 'm.kovaleva');
    // Черновик нужен для PDF-досье. В CSV по умолчанию выгружаются завершённые заявки.
    const draft = await createDraft(request, client.token);

    for (const format of ['CSV', 'PDF'] as const) {
      const body = format === 'CSV' ? { format, filters: {} } : { format, requestId: draft.id };
      const { file, downloadUrl, exportId } = await downloadExport(request, client.token, body, other.token);
      const bytes = await file.body();
      if (format === 'CSV') {
        expect(file.headers()['content-type']).toContain('text/csv');
        expect(bytes.subarray(0, 3)).toEqual(Buffer.from([0xef, 0xbb, 0xbf]));
        expect(bytes.toString('utf8')).toContain('number;status');
      } else {
        expect(file.headers()['content-type']).toContain('application/pdf');
        expect(bytes.subarray(0, 4).toString()).toBe('%PDF');
      }

      const afterDownload = await request.get(url(`/exports/${exportId}`), { headers });
      expect(afterDownload.status()).toBe(200);
      expect((await afterDownload.json()).downloadUrl).toBeUndefined();

      const repeated = await request.get(downloadUrl, { headers });
      expect(repeated.status()).toBe(404);
    }
  });
});
