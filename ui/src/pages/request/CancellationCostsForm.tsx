import Box from '@mui/material/Box';
import Button from '@mui/material/Button';
import Typography from '@mui/material/Typography';
import { useState, type FormEvent } from 'react';
import { cancellationsApi } from '../../api/endpoints';
import { fieldErrors } from '../../api/errors';
import type {
  CancellationCostItem,
  CancellationCostsPayload,
  CancellationRequestView,
  RequestView,
} from '../../api/types';
import { FieldRow, TextField } from '../../components/ui/FormField';
import { sumMoney } from '../../lib/cancellation';
import { exceedsMoneyLimit, formatMoney } from '../../lib/format';
import { texts } from '../../texts/ru';
import { c } from '../../theme/tokens';
import { normalizeMoney } from './TechResultForm';
import { useRequestAction } from './useRequestAction';

const t = texts.cancellation;

interface Row {
  id: number;
  description: string;
  amount: string;
}
type RowErrors = Record<number, { description?: string; amount?: string }>;

/**
 * Фактические затраты к компенсации (business-process.md §11.4): менеджер вводит позиции, сумма
 * считается по ним. Новый расчёт сбрасывает подтверждение финансового контролёра.
 */
export function CancellationCostsForm({
  request,
  item,
  onDone,
  onCancel,
}: {
  request: RequestView;
  item: CancellationRequestView;
  onDone: () => void;
  onCancel?: () => void;
}) {
  const [rows, setRows] = useState<Row[]>(() =>
    item.costBreakdown?.length
      ? item.costBreakdown.map((line, id) => ({
          id,
          description: line.description,
          amount: line.amount.replace('.', ','),
        }))
      : [{ id: 0, description: '', amount: '' }],
  );
  const [comment, setComment] = useState('');
  const [errors, setErrors] = useState<RowErrors>({});
  const save = useRequestAction(
    request.id,
    (payload: CancellationCostsPayload) => cancellationsApi.costs(item.id, payload),
    t.costsSaved,
    { onSuccess: onDone },
  );
  const serverErrors = fieldErrors(save.error);
  const serverError = serverErrors.amount ?? serverErrors.breakdown;

  const patch = (id: number, change: Partial<Row>) =>
    setRows((list) => list.map((row) => (row.id === id ? { ...row, ...change } : row)));
  const total = sumMoney(rows.map((row) => normalizeMoney(row.amount)).filter((value) => value !== null));

  const totalTooBig = exceedsMoneyLimit(total);

  const onSubmit = (event: FormEvent) => {
    event.preventDefault();
    const next: RowErrors = {};
    const breakdown: CancellationCostItem[] = [];
    rows.forEach((row) => {
      const amount = normalizeMoney(row.amount);
      const rowErrors: { description?: string; amount?: string } = {};
      if (!row.description.trim()) rowErrors.description = texts.common.required;
      if (!row.amount.trim()) rowErrors.amount = texts.common.required;
      else if (!amount) rowErrors.amount = texts.techResult.capexInvalid;
      else if (exceedsMoneyLimit(amount)) rowErrors.amount = texts.common.moneyTooBig;
      if (rowErrors.description || rowErrors.amount || !amount) next[row.id] = rowErrors;
      else breakdown.push({ description: row.description.trim(), amount });
    });
    setErrors(next);
    if (Object.keys(next).length > 0 || totalTooBig) return;
    save.mutate({
      amount: sumMoney(breakdown.map((line) => line.amount)),
      breakdown,
      version: item.version,
      ...(comment.trim() ? { comment: comment.trim() } : {}),
    });
  };

  return (
    <Box
      component="form"
      noValidate
      onSubmit={onSubmit}
      sx={{ display: 'flex', flexDirection: 'column', gap: '14px' }}
      data-testid="cancellation-costs"
    >
      <Typography variant="subtitle1">{t.costsTitle}</Typography>
      <Typography variant="body1" sx={{ color: c('text-secondary') }}>
        {t.costsIntro}
      </Typography>
      {rows.map((row, index) => (
        <Box key={row.id} sx={{ display: 'flex', flexDirection: 'column', gap: '6px' }}>
          <FieldRow>
            <TextField
              label={t.costItem}
              required
              value={row.description}
              onChange={(description) => patch(row.id, { description })}
              maxLength={500}
              error={errors[row.id]?.description}
              testId={`cost-description-${index}`}
            />
            <TextField
              label={t.costItemAmount}
              required
              value={row.amount}
              onChange={(amount) => patch(row.id, { amount })}
              inputMode="decimal"
              error={errors[row.id]?.amount}
              testId={`cost-amount-${index}`}
            />
          </FieldRow>
          {rows.length > 1 ? (
            <Box>
              <Button
                variant="text"
                sx={{ height: 32, px: '8px' }}
                onClick={() => setRows((list) => list.filter((other) => other.id !== row.id))}
                data-testid={`cost-remove-${index}`}
              >
                {t.removeCost}
              </Button>
            </Box>
          ) : null}
        </Box>
      ))}
      <Box>
        <Button
          variant="text"
          sx={{ height: 32, px: '8px' }}
          onClick={() =>
            setRows((list) => [...list, { id: Math.max(...list.map((r) => r.id)) + 1, description: '', amount: '' }])
          }
          data-testid="cost-add"
        >
          {t.addCost}
        </Button>
      </Box>
      <Typography
        variant="subtitle1"
        role={totalTooBig ? 'alert' : undefined}
        sx={totalTooBig ? { color: c('sla-breach-text') } : undefined}
        data-testid="cost-total"
      >
        {totalTooBig ? t.totalTooBig : t.total(formatMoney(total))}
      </Typography>
      {serverError ? (
        <Typography variant="caption" role="alert" sx={{ color: c('sla-breach-text') }}>
          {serverError}
        </Typography>
      ) : null}
      <TextField
        label={t.comment}
        value={comment}
        onChange={setComment}
        rows={2}
        maxLength={4000}
        error={serverErrors.comment}
        testId="cost-comment"
      />
      <Box sx={{ display: 'flex', gap: '12px' }}>
        {onCancel ? (
          <Button variant="text" onClick={onCancel}>
            {texts.common.cancel}
          </Button>
        ) : null}
        <Button type="submit" variant="contained" loading={save.isPending} data-testid="action-cancellation-costs">
          {t.saveCosts}
        </Button>
      </Box>
    </Box>
  );
}
