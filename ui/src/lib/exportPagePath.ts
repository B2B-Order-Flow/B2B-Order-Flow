// Статус выгрузки не содержит requestId. Сохраняем адрес карточки и при перезагрузке страницы.
export function exportPagePath(exportId: string, requestId?: string): string {
  const search = requestId ? '?' + new URLSearchParams({ requestId }) : '';
  return '/exports/' + encodeURIComponent(exportId) + search;
}
