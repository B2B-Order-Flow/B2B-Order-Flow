import type { CancellationInitiator, CancellationRequestView, RequestView, Role } from '../api/types';
import { canCreateRequest } from '../session/roles';

// Отмена заявки по уровням обязательств (status-model.md §6.2–6.3, roles.md §6.3).
// Здесь решается только видимость кнопок, окончательную проверку делает ядро.

export type CancelMethod = 'UNILATERAL' | 'AGREEMENT';

const NOT_CANCELLABLE = new Set(['DRAFT', 'ACTIVATED', 'CANCEL_REQUESTED', 'CLOSED', 'REJECTED', 'CANCELLED']);

/** Доступные способы отмены для активной роли; пустой список — отменить нельзя. */
export function cancelMethods(request: RequestView, role: Role | null, userId: string | undefined): CancelMethod[] {
  if (NOT_CANCELLABLE.has(request.status) || request.activatedAt) return [];
  const level = request.commitmentLevel ?? 0;
  if (canCreateRequest(role)) return level <= 1 ? ['UNILATERAL'] : level === 2 ? ['AGREEMENT'] : [];
  if (role === 'SALES_MANAGER' && userId !== undefined && request.managerId === userId) {
    if (level === 0) return ['UNILATERAL'];
    // Договор заключён: по просьбе клиента — сразу, по инициативе оператора — через руководителя и клиента
    if (level === 1) return ['UNILATERAL', 'AGREEMENT'];
    return level === 2 ? ['AGREEMENT'] : [];
  }
  return role === 'COORDINATOR' && level === 0 ? ['UNILATERAL'] : [];
}

/**
 * Чьи причины показывать (business-process.md §11.3, roles.md сноска 6). Менеджер в одностороннем порядке
 * отменяет только по просьбе клиента — причины клиента; запрос по инициативе оператора и служебная отмена
 * координатора — причины оператора.
 */
export function reasonParty(role: Role | null, method: CancelMethod): CancellationInitiator {
  if (canCreateRequest(role)) return 'CLIENT';
  return role === 'SALES_MANAGER' && method === 'UNILATERAL' ? 'CLIENT' : 'OPERATOR';
}

/** Отмена с компенсацией затрат: инициатива клиента после начала работ (EC-20). */
export const needsCosts = (item: CancellationRequestView) => item.initiator === 'CLIENT' && item.levelAtRequest === 2;

/** Объективная причина оператора: отказ клиента её не снимает, решает руководитель B2B (T21b, EC-22). */
export const isObjective = (item: CancellationRequestView) =>
  item.initiator === 'OPERATOR' && item.reasonCode === 'CONNECTION_IMPOSSIBLE';

/** Окончательная отмена руководителем без согласия клиента (T21b): доступность считает ядро. */
export const canApproveUnilaterally = (item: CancellationRequestView) =>
  isObjective(item) && item.unilateralAvailable === true;

/**
 * Обычное утверждение условий (T21): дальше решает клиент. При объективной причине ядро без признака
 * unilateralAvailable отменяет заявку сразу, до ответа клиента, поэтому без него кнопки нет.
 */
export const canApproveTerms = (item: CancellationRequestView) =>
  item.initiator === 'OPERATOR' && !item.termsReady && (!isObjective(item) || item.unilateralAvailable === false);

export type CancellationStep = 'COSTS' | 'CONFIRM_COSTS' | 'HEAD' | 'CLIENT';

/** Чей ход в открытом запросе. */
export function cancellationStep(item: CancellationRequestView): CancellationStep {
  if (item.termsReady) return 'CLIENT';
  if (item.initiator === 'OPERATOR') return 'HEAD';
  return needsCosts(item) && !item.costAmount ? 'COSTS' : 'CONFIRM_COSTS';
}

/** Сумма денежных строк «123.45» без ошибок округления. */
export function sumMoney(values: string[]): string {
  const kopecks = values.reduce((total, value) => total + BigInt(value.replace('.', '')), BigInt(0));
  const digits = kopecks.toString().padStart(3, '0');
  return `${digits.slice(0, -2)}.${digits.slice(-2)}`;
}
