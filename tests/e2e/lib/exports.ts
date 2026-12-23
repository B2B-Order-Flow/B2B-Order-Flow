import { expect, type APIRequestContext } from '@playwright/test';
import { auth } from './api';
import { apiUrl } from './env';

const url = (path: string) => `${apiUrl}/api/v1${path}`;

type ExportCommand = { format: 'CSV'; filters: Record<string, never> } | { format: 'PDF'; requestId: string };

async function waitReady(request: APIRequestContext, exportId: string, headers: { Authorization: string }) {
  const deadline = Date.now() + 30_000;
  while (Date.now() < deadline) {
    const response = await request.get(url(`/exports/${exportId}`), { headers });
    if (response.status() !== 200) {
      throw new Error(`Не удалось проверить статус экспорта (HTTP ${response.status()})`);
    }
    const body = await response.json();
    if (body.status === 'READY') return body;
    if (body.status === 'FAILED') {
      throw new Error(`Экспорт ${exportId} завершился ошибкой (status=FAILED)`);
    }
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
  throw new Error(`Экспорт ${exportId} не стал READY за 30 секунд`);
}

export async function downloadExport(
  request: APIRequestContext,
  token: string,
  data: ExportCommand,
  outsiderToken?: string,
) {
  const headers = auth(token);
  const created = await request.post(url('/exports/requests'), { headers, data });
  if (created.status() !== 202) {
    throw new Error(`Не удалось создать экспорт (HTTP ${created.status()})`);
  }
  const job: { id: string } = await created.json();

  const ready = await waitReady(request, job.id, headers);
  expect(ready.status).toBe('READY');
  if (
    typeof ready.downloadUrl !== 'string' ||
    !new RegExp(`^/api/v1/exports/${job.id}/download\\?token=`).test(ready.downloadUrl)
  ) {
    throw new Error(`Экспорт ${job.id} вернул некорректную ссылку скачивания`);
  }

  const downloadUrl: string = `${apiUrl}${ready.downloadUrl}`;
  if (outsiderToken) {
    const outsider = await request.get(downloadUrl, { headers: auth(outsiderToken) });
    if (outsider.status() !== 404) {
      throw new Error(
        `Чужой пользователь получил неожиданный ответ на скачивание экспорта ${job.id} (HTTP ${outsider.status()})`,
      );
    }
  }
  const file = await request.get(downloadUrl, { headers });
  if (file.status() !== 200) {
    throw new Error(`Не удалось скачать экспорт ${job.id} (HTTP ${file.status()})`);
  }
  expect(file.headers()['content-disposition']).toContain('attachment;');
  return { file, downloadUrl, exportId: job.id };
}
