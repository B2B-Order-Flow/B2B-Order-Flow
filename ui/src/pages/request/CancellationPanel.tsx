import Box from '@mui/material/Box';
import Button from '@mui/material/Button';
import Dialog from '@mui/material/Dialog';
import DialogActions from '@mui/material/DialogActions';
import DialogContent from '@mui/material/DialogContent';
import DialogTitle from '@mui/material/DialogTitle';
import Stack from '@mui/material/Stack';
import Typography from '@mui/material/Typography';
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { cancellationsApi, queryKeys } from '../../api/endpoints';
import { fieldErrors } from '../../api/errors';
import type { CancellationRequestView, RequestView } from '../../api/types';
import { ErrorState, LoadingState } from '../../components/states';
import { CommentDialog } from '../../components/ui/CommentDialog';
import { Notice } from '../../components/ui/Notice';
import { KeyValueGrid, Panel, PanelTitle } from '../../components/ui/Panel';
import {
  canApproveTerms,
  canApproveUnilaterally,
  cancellationStep,
  isObjective,
  needsCosts,
} from '../../lib/cancellation';
import { formatMoney } from '../../lib/format';
import { canCreateRequest, isCompanyRole } from '../../session/roles';
import { useSession } from '../../session/SessionProvider';
import { texts } from '../../texts/ru';
import { c, radius } from '../../theme/tokens';
import { CancellationCostsForm } from './CancellationCostsForm';
import { dateAt } from './labels';
import { useCancelReasons } from './useCancelReasons';
import { isStale, useRequestAction } from './useRequestAction';

const t = texts.cancellation;
const VISIBLE = new Set(['CANCEL_REQUESTED', 'CANCELLED']);

/**
 * Запрос на отмену в карточке (ui-requirements.md §9.4): кто и почему отменяет, сумма затрат, чей ход
 * и действия активной роли. Для отменённой заявки — итог.
 */
export function CancellationPanel({ request }: { request: RequestView }) {
  const enabled = VISIBLE.has(request.status);
  const query = useQuery({
    queryKey: queryKeys.cancellations(request.id),
    queryFn: () => cancellationsApi.list(request.id),
    enabled,
  });
  if (!enabled) return null;
  if (query.isPending) return <LoadingState />;
  if (query.isError) return <ErrorState error={query.error} onRetry={() => void query.refetch()} />;

  // Новые сверху: у заявки в «Запросе на отмену» нужен открытый, у отменённой — принятый
  const wanted = request.status === 'CANCEL_REQUESTED' ? 'OPEN' : 'ACCEPTED';
  const item = query.data.content.find((entry) => entry.status === wanted);
  return item ? <CancellationDetails request={request} item={item} /> : null;
}

function CancellationDetails({ request, item }: { request: RequestView; item: CancellationRequestView }) {
  const { activeRole } = useSession();
  const reasons = useCancelReasons(item.initiator);
  const open = item.status === 'OPEN';
  const side = isCompanyRole(activeRole) ? 'client' : 'operator';
  const items = [
    { label: t.initiator, value: t.initiators[item.initiator] },
    { label: t.reason, value: reasons.loading ? texts.common.loading : reasons.title(item.reasonCode) },
    { label: open ? t.requestedAt : t.resolvedAt, value: dateAt(open ? item.requestedAt : item.resolvedAt) },
    ...(open ? [] : [{ label: t.method, value: t.methods[item.method] }]),
    ...(item.costAmount
      ? [{ label: t.costAmount, value: formatMoney(item.costAmount), testId: 'cancellation-amount' }]
      : []),
  ];
  return (
    <Panel gap={16} data-testid="request-card-cancellation" data-state={item.status}>
      <PanelTitle>{open ? t.panelTitle : t.resultTitle}</PanelTitle>
      {open ? (
        <Notice tone="waiting" testId="cancellation-step">
          {stepText(item, side)}
        </Notice>
      ) : null}
      <KeyValueGrid items={items} />
      {item.reasonComment ? (
        <Typography variant="body1" sx={{ color: c('text-secondary'), overflowWrap: 'anywhere' }}>
          {item.reasonComment}
        </Typography>
      ) : null}
      {item.costBreakdown?.length ? (
        <Stack
          sx={{ gap: '8px', px: '16px', py: '14px', bgcolor: c('bg-surface-2'), borderRadius: `${radius.md}px` }}
          data-testid="cancellation-breakdown"
        >
          <Typography variant="subtitle1">{t.breakdown}</Typography>
          {item.costBreakdown.map((line, index) => (
            <Box key={index} sx={{ display: 'flex', justifyContent: 'space-between', gap: '20px' }}>
              <Typography variant="body1" sx={{ minWidth: 0, overflowWrap: 'anywhere' }}>
                {line.description}
              </Typography>
              <Typography variant="subtitle2" sx={{ flexShrink: 0 }}>
                {formatMoney(line.amount)}
              </Typography>
            </Box>
          ))}
        </Stack>
      ) : null}
      {open ? <CancellationActions key={`${item.id}-${activeRole}`} request={request} item={item} /> : null}
    </Panel>
  );
}

function stepText(item: CancellationRequestView, side: 'client' | 'operator'): string {
  if (side === 'operator' && canApproveUnilaterally(item)) return t.unilateralStep;
  if (isObjective(item) && !item.termsReady) return t.objectiveStep[side];
  return t.step[side][cancellationStep(item)];
}

type RefusalKind = 'reject' | 'return';
type DecisionKind = 'accept' | 'withdraw' | 'approve' | 'approve-unilateral' | 'confirm';

function CancellationActions({ request, item }: { request: RequestView; item: CancellationRequestView }) {
  const { activeRole, user } = useSession();
  // Окна решения и отказа работают с запросом, каким он был при открытии: см. DecisionDialog
  const [dialog, setDialog] = useState<{
    kind: RefusalKind | DecisionKind;
    opened: CancellationRequestView;
  } | null>(null);

  const client = canCreateRequest(activeRole);
  const manager = activeRole === 'SALES_MANAGER' && Boolean(user) && request.managerId === user?.id;
  const head = activeRole === 'B2B_HEAD' && item.initiator === 'OPERATOR';
  const finance = activeRole === 'FINANCE_CONTROLLER' && needsCosts(item);
  const ready = Boolean(item.termsReady);
  // Расчёт, с которого открыли форму затрат: его версия и уйдёт в ядро. Первый расчёт вводится сразу
  const [costsOpened, setCostsOpened] = useState<CancellationRequestView | null>(
    manager && needsCosts(item) && !item.costAmount ? item : null,
  );

  if (manager && needsCosts(item) && costsOpened) {
    return (
      <CancellationCostsForm
        key={costsOpened.version}
        request={request}
        opened={costsOpened}
        current={item}
        onDone={() => setCostsOpened(null)}
        onReload={() => setCostsOpened(item)}
        onCancel={item.costAmount ? () => setCostsOpened(null) : undefined}
      />
    );
  }

  const buttons: { kind: RefusalKind | DecisionKind | 'edit'; label: string; primary?: boolean }[] = [];
  if (manager && needsCosts(item)) buttons.push({ kind: 'edit', label: item.costAmount ? t.editCosts : t.addCosts });
  if (manager && item.initiator === 'OPERATOR') buttons.push({ kind: 'withdraw', label: t.withdraw });
  if (finance && item.costAmount && !ready) {
    buttons.push({ kind: 'return', label: t.returnCosts });
    buttons.push({ kind: 'confirm', label: t.confirmCosts, primary: true });
  }
  if (head) {
    buttons.push({ kind: 'reject', label: t.headReject });
    if (canApproveUnilaterally(item)) {
      buttons.push({ kind: 'approve-unilateral', label: t.approveUnilateral, primary: true });
    } else if (canApproveTerms(item)) {
      buttons.push({ kind: 'approve', label: t.approve, primary: true });
    }
  }
  if (client) {
    if (item.initiator === 'CLIENT') buttons.push({ kind: 'withdraw', label: t.withdraw });
    // Отказ — только после утверждения условий, в том числе при объективной причине (business-process.md §11.5)
    else if (ready) buttons.push({ kind: 'reject', label: t.clientReject });
    if (ready) buttons.push({ kind: 'accept', label: t.accept, primary: true });
  }
  // Действие стало недоступно, пока окно было открыто (например, истёк срок ответа) — окно закрывается
  if (dialog && !buttons.some((button) => button.kind === dialog.kind)) setDialog(null);
  if (buttons.length === 0) return null;

  const close = () => setDialog(null);
  return (
    <>
      <Box sx={{ display: 'flex', gap: '12px', flexWrap: 'wrap' }}>
        {buttons.map(({ kind, label, primary }) => (
          <Button
            key={kind}
            variant={primary ? 'contained' : 'outlined'}
            onClick={() => (kind === 'edit' ? setCostsOpened(item) : setDialog({ kind, opened: item }))}
            data-testid={kind === 'edit' ? 'action-cancellation-edit-costs' : `action-cancellation-${kind}`}
          >
            {label}
          </Button>
        ))}
      </Box>
      {dialog?.kind === 'reject' || dialog?.kind === 'return' ? (
        <RefusalDialog request={request} item={dialog.opened} kind={dialog.kind} onClose={close} />
      ) : dialog ? (
        <DecisionDialog request={request} item={dialog.opened} kind={dialog.kind} onClose={close} />
      ) : null}
    </>
  );
}

interface DialogProps<K> {
  request: RequestView;
  item: CancellationRequestView;
  kind: K;
  onClose: () => void;
}

/**
 * Отказ клиента или руководителя и возврат суммы финансовым контролёром — с обязательным комментарием.
 * Как и в DecisionDialog, item — запрос на момент открытия: комментарий к старым условиям не уйдёт с новой версией.
 */
function RefusalDialog({ request, item, kind, onClose }: DialogProps<RefusalKind>) {
  const { activeRole } = useSession();
  const client = isCompanyRole(activeRole);
  const objective = client && isObjective(item);
  const send = useRequestAction(
    request.id,
    (comment: string) =>
      kind === 'reject'
        ? cancellationsApi.reject(item.id, { comment, version: item.version })
        : cancellationsApi.confirmCosts(item.id, { confirmed: false, comment, version: item.version }),
    kind === 'return' ? t.costsReturned : objective ? t.rejectedObjective : t.rejected,
    {
      onSuccess: onClose,
      onError: (error) => {
        if (isStale(error)) onClose();
        return false;
      },
    },
  );
  const view =
    kind === 'return' ? t.returnDialog : objective ? t.objectiveDialog : client ? t.rejectDialog : t.headRejectDialog;
  return (
    <CommentDialog
      title={view.title}
      text={view.text}
      label={t.refusalComment}
      confirm={view.confirm}
      pending={send.isPending}
      serverError={fieldErrors(send.error).comment}
      testId="cancellation-comment"
      confirmTestId={`action-cancellation-${kind}-confirm`}
      onSubmit={(comment) => send.mutate(comment)}
      onClose={onClose}
    />
  );
}

const DECISIONS: Record<DecisionKind, (item: CancellationRequestView) => Promise<CancellationRequestView>> = {
  accept: (item) => cancellationsApi.accept(item.id, item.version),
  withdraw: (item) => cancellationsApi.withdraw(item.id, item.version),
  approve: (item) => cancellationsApi.approve(item.id, item.version),
  // Та же операция: T21 или T21b выбирает ядро
  'approve-unilateral': (item) => cancellationsApi.approve(item.id, item.version),
  confirm: (item) => cancellationsApi.confirmCosts(item.id, { confirmed: true, version: item.version }),
};

function decisionText(kind: DecisionKind, item: CancellationRequestView): string {
  switch (kind) {
    case 'accept':
      return item.costAmount ? t.acceptWithCosts(formatMoney(item.costAmount)) : t.acceptText;
    case 'approve':
      return t.approveText;
    case 'approve-unilateral':
      return t.approveUnilateralText;
    case 'confirm':
      return t.confirmCostsText(formatMoney(item.costAmount));
    case 'withdraw':
      return t.withdrawText;
  }
}

/**
 * Подтверждение решения. item — запрос на момент открытия окна: пользователь подтверждает то, что прочитал.
 * Тело approve одно для T21 и T21b, поэтому от односторонней отмены из окна «Утвердить отмену» защищает
 * версия: если запрос с тех пор изменился, ядро ответит конфликтом, окно закроется, запрос перечитается.
 */
function DecisionDialog({ request, item, kind, onClose }: DialogProps<DecisionKind>) {
  const send = useRequestAction(request.id, () => DECISIONS[kind](item), t.done[kind], {
    onSuccess: onClose,
    onError: (error) => {
      if (isStale(error)) onClose();
      return false;
    },
  });
  return (
    <Dialog open onClose={onClose} maxWidth="xs" fullWidth>
      <DialogTitle>{t.confirmTitle[kind]}</DialogTitle>
      <DialogContent>
        <Typography variant="body1" sx={{ color: c('text-secondary') }}>
          {decisionText(kind, item)}
        </Typography>
      </DialogContent>
      <DialogActions>
        <Button variant="text" onClick={onClose}>
          {texts.common.close}
        </Button>
        <Button
          variant="contained"
          color={kind === 'accept' || kind === 'approve-unilateral' ? 'error' : 'primary'}
          loading={send.isPending}
          onClick={() => send.mutate(undefined)}
          data-testid={`action-cancellation-${kind}-confirm`}
        >
          {t.confirmLabel[kind]}
        </Button>
      </DialogActions>
    </Dialog>
  );
}
