import type { AuditEntry, Page, PageQuery } from '../api/types';

// Доработка заявки: слияние правок при конфликте версии и поиск комментариев возврата.

export interface FieldConflict<F> {
  field: keyof F;
  theirs: string;
}

/**
 * Трёхстороннее слияние формы. base — что было сохранено, когда пользователь начал правку, mine — его
 * форма, theirs — свежие данные сервера. Нетронутые поля обновляются, правки пользователя остаются,
 * поле, изменённое с обеих сторон по-разному, попадает в конфликты (в форме остаётся своё значение).
 * pending — конфликты, по которым пользователь ещё не выбрал: они остаются и при следующих обновлениях
 * карточки (чужое значение уже стало базой, поэтому само сравнение их не увидит) и берут свежее значение.
 */
export function mergeForm<F extends { [K in keyof F]: string }>(
  base: F,
  mine: F,
  theirs: F,
  pending: FieldConflict<F>[] = [],
): { form: F; conflicts: FieldConflict<F>[] } {
  const form = { ...mine };
  const conflicts: FieldConflict<F>[] = [];
  const unresolved = new Set(pending.map((item) => item.field));
  for (const key of Object.keys(theirs) as (keyof F)[]) {
    const own = mine[key].trim();
    const before = base[key].trim();
    const fresh = theirs[key].trim();
    if (unresolved.has(key)) {
      if (fresh !== own) conflicts.push({ field: key, theirs: theirs[key] });
    } else if (own === before) form[key] = theirs[key];
    else if (fresh !== before && fresh !== own) conflicts.push({ field: key, theirs: theirs[key] });
  }
  return { form, conflicts };
}

// Запись о правке данных на доработке может идти как REWORK → REWORK: это не возврат и не выход.
// Запрос на отмену заявку лишь приостанавливает: после отзыва замечания возврата остаются в силе
const isReturn = (entry: AuditEntry) =>
  entry.fromStatus !== 'REWORK' &&
  entry.fromStatus !== 'CANCEL_REQUESTED' &&
  !entry.action.startsWith('CANCELLATION_') &&
  (entry.toStatus === 'REWORK' || /RETURN/.test(entry.action) || entry.details?.decision === 'RETURN');
const leavesRework = (entry: AuditEntry) =>
  entry.fromStatus === 'REWORK' &&
  Boolean(entry.toStatus) &&
  entry.toStatus !== 'REWORK' &&
  entry.toStatus !== 'CANCEL_REQUESTED';

/**
 * Комментарии текущего возврата. В одной волне вернуть могли несколько согласующих, менеджеру нужны все
 * замечания, поэтому берутся возвраты после последнего выхода заявки из «На доработке».
 */
export function currentReturns(entries: AuditEntry[]): AuditEntry[] {
  const ordered = [...entries].sort((a, b) => Date.parse(a.createdAt) - Date.parse(b.createdAt));
  const left = ordered.reduce((last, entry, index) => (leavesRework(entry) ? index : last), -1);
  const seen = new Set<string>();
  return ordered.slice(left + 1).filter((entry) => {
    const comment = entry.comment?.trim();
    const key = `${entry.actorId ?? ''}|${comment ?? ''}`;
    if (!comment || !isReturn(entry) || seen.has(key)) return false;
    seen.add(key);
    return true;
  });
}

const PAGE_SIZE = 100;

/**
 * История с конца: ядро отдаёт записи от старых к новым и сортировку не принимает. Страницы читаются
 * с последней, пока не найдётся выход из «На доработке» или начало истории.
 */
export async function loadReturns(load: (query: PageQuery) => Promise<Page<AuditEntry>>): Promise<AuditEntry[]> {
  const first = await load({ page: 0, size: PAGE_SIZE });
  const entries = [...first.content];
  for (let page = first.page.totalPages - 1; page > 0; page -= 1) {
    const { content } = await load({ page, size: PAGE_SIZE });
    entries.push(...content);
    if (content.some(leavesRework)) break;
  }
  return currentReturns(entries);
}
