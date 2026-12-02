import Button from '@mui/material/Button';
import Dialog from '@mui/material/Dialog';
import DialogActions from '@mui/material/DialogActions';
import DialogContent from '@mui/material/DialogContent';
import DialogTitle from '@mui/material/DialogTitle';
import Stack from '@mui/material/Stack';
import Typography from '@mui/material/Typography';
import { useState } from 'react';
import { requestsApi, stagesApi } from '../../api/endpoints';
import { fieldErrors } from '../../api/errors';
import type { RequestView, StageProblem, StageProblemPayload, StageView } from '../../api/types';
import { CommentDialog } from '../../components/ui/CommentDialog';
import { TextField } from '../../components/ui/FormField';
import { OptionCards } from '../../components/ui/OptionCards';
import { texts } from '../../texts/ru';
import { c } from '../../theme/tokens';
import { useRequestAction } from './useRequestAction';

// Отклонения от основного пути (ui-requirements.md §9.5): проблема на объекте, претензия, изменение условий.

const t = texts.exceptions;

/** «Проблема на объекте» (T15, EC-11, EC-22): исполнитель этапа исполнения. */
export function ProblemAction({ request, stage }: { request: RequestView; stage: StageView }) {
  const [open, setOpen] = useState(false);
  return (
    <>
      <Button variant="outlined" onClick={() => setOpen(true)} data-testid="action-problem">
        {t.problem}
      </Button>
      {open ? <ProblemDialog request={request} stage={stage} onClose={() => setOpen(false)} /> : null}
    </>
  );
}

function ProblemDialog({ request, stage, onClose }: { request: RequestView; stage: StageView; onClose: () => void }) {
  const [problem, setProblem] = useState<StageProblem | null>(null);
  const [comment, setComment] = useState('');
  const [errors, setErrors] = useState<{ problem?: string; comment?: string }>({});
  const send = useRequestAction(
    request.id,
    (payload: StageProblemPayload) => stagesApi.problem(stage.id, payload),
    t.problemDone[problem ?? 'NO_ACCESS'],
    { onSuccess: onClose },
  );
  const serverErrors = fieldErrors(send.error);

  const submit = () => {
    const next: typeof errors = {};
    if (!problem) next.problem = t.chooseProblem;
    if (!comment.trim()) next.comment = texts.common.required;
    setErrors(next);
    if (!problem || next.comment) return;
    send.mutate({ problem, comment: comment.trim(), version: stage.version });
  };

  return (
    <Dialog open onClose={onClose} maxWidth="sm" fullWidth>
      <DialogTitle>{t.problem}</DialogTitle>
      <DialogContent>
        <Stack sx={{ gap: '14px', pt: '4px' }}>
          <OptionCards<StageProblem>
            name="stageProblem"
            label={t.problem}
            value={problem}
            onChange={(value) => {
              setProblem(value);
              setErrors({});
            }}
            testId="problem-option"
            options={(['NO_ACCESS', 'CONNECTION_IMPOSSIBLE'] as const).map((value) => ({
              value,
              label: t.problems[value],
              hint: t.problemHints[value],
            }))}
          />
          {errors.problem ? (
            <Typography variant="caption" role="alert" sx={{ color: c('sla-breach-text') }}>
              {errors.problem}
            </Typography>
          ) : null}
          <TextField
            label={t.whatHappened}
            required
            value={comment}
            onChange={setComment}
            rows={4}
            maxLength={4000}
            error={errors.comment ?? serverErrors.comment}
            testId="problem-comment"
          />
        </Stack>
      </DialogContent>
      <DialogActions>
        <Button variant="text" onClick={onClose}>
          {texts.common.cancel}
        </Button>
        <Button variant="contained" loading={send.isPending} onClick={submit} data-testid="action-problem-confirm">
          {t.problemConfirm}
        </Button>
      </DialogActions>
    </Dialog>
  );
}

/** Претензия клиента до приёмки (T17). */
export function DefectClaimAction({ request }: { request: RequestView }) {
  const [open, setOpen] = useState(false);
  const send = useRequestAction(
    request.id,
    (reason: string) => requestsApi.defectClaim(request.id, { reason, version: request.version }),
    t.claimDone,
    { onSuccess: () => setOpen(false) },
  );
  return (
    <>
      <Button variant="outlined" onClick={() => setOpen(true)} data-testid="action-defect-claim">
        {t.claim}
      </Button>
      {open ? (
        <CommentDialog
          title={t.claim}
          text={t.claimText}
          label={t.claimReason}
          confirm={t.claimConfirm}
          pending={send.isPending}
          serverError={fieldErrors(send.error).reason}
          testId="defect-reason"
          confirmTestId="action-defect-claim-confirm"
          onSubmit={(reason) => send.mutate(reason)}
          onClose={() => setOpen(false)}
        />
      ) : null}
    </>
  );
}

/** Клиент просит изменить условия до подписания (T12): заявка уходит на доработку. */
export function ContractChangeAction({ request }: { request: RequestView }) {
  const [open, setOpen] = useState(false);
  const send = useRequestAction(
    request.id,
    (comment: string) => requestsApi.contractChangeRequest(request.id, { comment, version: request.version }),
    t.changeDone,
    { onSuccess: () => setOpen(false) },
  );
  return (
    <>
      <Button variant="outlined" onClick={() => setOpen(true)} data-testid="action-contract-change">
        {t.change}
      </Button>
      {open ? (
        <CommentDialog
          title={t.change}
          text={t.changeText}
          label={t.changeComment}
          confirm={t.changeConfirm}
          pending={send.isPending}
          serverError={fieldErrors(send.error).comment}
          testId="contract-change-comment"
          confirmTestId="action-contract-change-confirm"
          onSubmit={(comment) => send.mutate(comment)}
          onClose={() => setOpen(false)}
        />
      ) : null}
    </>
  );
}
