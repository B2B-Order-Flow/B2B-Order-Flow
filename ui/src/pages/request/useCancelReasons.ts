import { useQuery } from '@tanstack/react-query';
import { dictionariesApi, queryKeys } from '../../api/endpoints';
import type { CancellationInitiator, DictionaryItem } from '../../api/types';
import { texts } from '../../texts/ru';

/**
 * Причины отмены своей стороны (GET /dictionaries/cancel-reasons; business-process.md §11.5).
 * Комментарий обязателен там, где его требует справочник: это же правило проверяет ядро.
 * При сбое справочника остаётся только «Другая причина» своей стороны.
 */
export function useCancelReasons(party: CancellationInitiator | null) {
  const query = useQuery({
    queryKey: queryKeys.cancelReasons,
    queryFn: dictionariesApi.cancelReasons,
    retry: false,
    staleTime: 10 * 60_000,
  });
  // Пока сторона не известна (не выбран способ отмены), список пуст
  const own = party ? (query.data?.items ?? []).filter((item) => item.party === party) : [];
  const other: DictionaryItem = { code: `${party}_OTHER`, title: texts.reasons.other, requiresComment: true };
  const items = !party ? [] : own.length > 0 ? own : [other];
  return {
    loading: query.isPending,
    options: items.map((item) => ({ value: item.code, label: item.title })),
    requiresComment: (code: string) => Boolean(items.find((item) => item.code === code)?.requiresComment),
    /** Название любой причины, в том числе другой стороны. */
    title: (code: string) => query.data?.items.find((item) => item.code === code)?.title ?? code,
  };
}
