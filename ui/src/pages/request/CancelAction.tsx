import Button from '@mui/material/Button';
import Dialog from '@mui/material/Dialog';
import DialogActions from '@mui/material/DialogActions';
import DialogContent from '@mui/material/DialogContent';
import DialogTitle from '@mui/material/DialogTitle';
import Stack from '@mui/material/Stack';
import Typography from '@mui/material/Typography';
import { useRef, useState } from 'react';
import { newIdempotencyKey } from '../../api/client';
import { cancellationsApi } from '../../api/endpoints';
import { fieldErrors } from '../../api/errors';
import type { CancellationReasonPayload, RequestView } from '../../api/types';
import { SelectField, TextField } from '../../components/ui/FormField';
import { OptionCards } from '../../components/ui/OptionCards';
import { cancelMethods, reasonParty, type CancelMethod } from '../../lib/cancellation';
import { isCompanyRole } from '../../session/roles';
import { useSession } from '../../session/SessionProvider';
import { texts } from '../../texts/ru';
import { c } from '../../theme/tokens';
import { useCancelReasons } from './useCancelReasons';
import { useRequestAction } from './useRequestAction';

const t = texts.cancellation;

/** «Отменить заявку» или «Запросить отмену» в шапке: способ зависит от роли и уровня обязательств. */
export function CancelAction({ request }: { request: RequestView }) {
  const { activeRole, user } = useSession();
  const [open, setOpen] = useState(false);
  const methods = cancelMethods(request, activeRole, user?.id);
  if (methods.length === 0) return null;
  const onlyAgreement = methods.length === 1 && methods[0] === 'AGREEMENT';
  return (
    <>
      <Button variant="text" color="error" onClick={() => setOpen(true)} data-testid="action-cancel">
        {onlyAgreement ? t.requestAction : t.action}
      </Button>
      {open ? <CancelDialog request={request} methods={methods} onClose={() => setOpen(false)} /> : null}
    </>
  );
}

type Errors = Partial<Record<'method' | 'reasonCode' | 'comment', string>>;

function CancelDialog({
  request,
  methods,
  onClose,
}: {
  request: RequestView;
  methods: CancelMethod[];
  onClose: () => void;
}) {
  const { activeRole } = useSession();
  const client = isCompanyRole(activeRole);
  const [chosen, setChosen] = useState<CancelMethod | null>(null);
  const [reasonCode, setReasonCode] = useState('');
  const [comment, setComment] = useState('');
  const [errors, setErrors] = useState<Errors>({});
  // Пока окно открыто, уровень обязательств мог вырасти: выбранный раньше способ уже недоступен
  const method = methods.length === 1 ? methods[0]! : chosen && methods.includes(chosen) ? chosen : null;
  const party = method ? reasonParty(activeRole, method) : null;
  const reasons = useCancelReasons(party);
  // Причина другой стороны после смены способа не уходит в ядро
  const reason = reasons.options.some((option) => option.value === reasonCode) ? reasonCode : '';
  const level = request.commitmentLevel ?? 0;

  // Один ключ на одно содержимое: повтор после обрыва не создаст второй запрос, правка — новый ключ
  const attempt = useRef({ content: '', key: '' });
  const keyFor = (payload: CancellationReasonPayload) => {
    const content = JSON.stringify(payload);
    if (attempt.current.content !== content) attempt.current = { content, key: newIdempotencyKey() };
    return attempt.current.key;
  };

  const send = useRequestAction(
    request.id,
    ({ payload, agreement }: { payload: CancellationReasonPayload; agreement: boolean }): Promise<unknown> =>
      agreement
        ? cancellationsApi.create(request.id, payload, keyFor(payload))
        : cancellationsApi.cancel(request.id, payload),
    method === 'AGREEMENT' ? t.requested : t.cancelled,
    { onSuccess: onClose },
  );
  const serverErrors = fieldErrors(send.error) as Errors;
  const commentRequired = Boolean(reason) && reasons.requiresComment(reason);

  const submit = () => {
    const next: Errors = {};
    if (!method) next.method = t.chooseMethod;
    if (!reason) next.reasonCode = texts.common.required;
    if (commentRequired && !comment.trim()) next.comment = texts.common.required;
    setErrors(next);
    if (Object.keys(next).length > 0 || !method) return;
    send.mutate({
      agreement: method === 'AGREEMENT',
      payload: { reasonCode: reason, version: request.version, ...(comment.trim() ? { comment: comment.trim() } : {}) },
    });
  };

  return (
    <Dialog open onClose={onClose} maxWidth="sm" fullWidth>
      <DialogTitle>{method === 'AGREEMENT' ? t.requestTitle : t.cancelTitle}</DialogTitle>
      <DialogContent>
        <Stack sx={{ gap: '14px', pt: '4px' }} data-testid="cancel-dialog">
          {methods.length > 1 ? (
            <OptionCards<CancelMethod>
              name="cancelMethod"
              label={t.method}
              value={method}
              onChange={(value) => {
                setChosen(value);
                setErrors({});
              }}
              testId="cancel-method"
              options={methods.map((value) => ({
                value,
                label: t.managerMethod[value],
                hint: t.managerMethodHint[value],
              }))}
            />
          ) : method ? (
            <Typography variant="body1" sx={{ color: c('text-secondary') }} data-testid="cancel-explanation">
              {(client ? t.explainClient : t.explainOperator)[method](level)}
            </Typography>
          ) : null}
          {errors.method ? (
            <Typography variant="caption" role="alert" sx={{ color: c('sla-breach-text') }}>
              {errors.method}
            </Typography>
          ) : null}
          <SelectField
            label={t.reason}
            required
            value={reason}
            onChange={setReasonCode}
            disabled={!party || reasons.loading}
            placeholder={!party ? t.chooseMethodFirst : reasons.loading ? texts.common.loading : t.chooseReason}
            options={reasons.options}
            error={errors.reasonCode ?? serverErrors.reasonCode}
            testId="cancel-reason"
          />
          <TextField
            label={t.comment}
            required={commentRequired}
            value={comment}
            onChange={setComment}
            rows={3}
            maxLength={4000}
            error={errors.comment ?? serverErrors.comment}
            testId="cancel-comment"
          />
        </Stack>
      </DialogContent>
      <DialogActions>
        <Button variant="text" onClick={onClose}>
          {t.keep}
        </Button>
        <Button
          variant="contained"
          color="error"
          loading={send.isPending}
          onClick={submit}
          data-testid="action-cancel-confirm"
        >
          {method === 'AGREEMENT' ? t.requestConfirm : t.cancelConfirm}
        </Button>
      </DialogActions>
    </Dialog>
  );
}
