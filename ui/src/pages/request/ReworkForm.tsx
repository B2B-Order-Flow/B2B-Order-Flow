import Box from '@mui/material/Box';
import Button from '@mui/material/Button';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useState, type FormEvent } from 'react';
import { queryKeys, requestsApi } from '../../api/endpoints';
import { fieldErrors } from '../../api/errors';
import type { ContractType, RequestView, TariffType, UpdateRequestDataPayload } from '../../api/types';
import { FieldRow, SelectField, TextField } from '../../components/ui/FormField';
import { Notice } from '../../components/ui/Notice';
import { OptionCards } from '../../components/ui/OptionCards';
import { Columns, Panel, PanelTitle } from '../../components/ui/Panel';
import { todayIso } from '../../lib/format';
import { isValidPhone } from '../../lib/requisites';
import { loadReturns, mergeForm, type FieldConflict } from '../../lib/rework';
import { contractTypeOf } from '../../lib/requestView';
import { texts } from '../../texts/ru';
import { normalizePercent } from './CommercialTermsForm';
import { ClientRequestPanel, ExternalDataPanel } from './InfoPanels';
import { actorLabel } from './labels';
import { RequestOverview } from './RequestOverview';
import { valueLabel } from './RevisionsPanel';
import { useRequestAction } from './useRequestAction';
import { useSession } from '../../session/SessionProvider';

const t = texts.rework;
const f = texts.requestForm;

interface Form {
  address: string;
  desiredDate: string;
  contactName: string;
  contactPhone: string;
  speed: string;
  tariffType: TariffType;
  discount: string;
  contractType: ContractType;
}

type Errors = Partial<Record<keyof Form, string>>;

function initialForm(request: RequestView): Form {
  const offer = request.offers?.find((o) => o.id === request.selectedOfferId) ?? request.offers?.[0];
  return {
    address: request.address ?? '',
    desiredDate: request.desiredDate ?? '',
    contactName: request.contactName ?? '',
    contactPhone: request.contactPhone ?? '',
    speed: String(offer?.speedMbps ?? request.requestedSpeedMbps ?? ''),
    tariffType: offer?.tariffType ?? 'STANDARD',
    discount: offer?.discountPercent ? offer.discountPercent.replace('.', ',') : '',
    contractType: contractTypeOf(request) ?? 'OFFER',
  };
}

/**
 * Необязательное поле для PATCH: заполнено — значение; очищено, а раньше было заполнено, — null
 * (явная очистка по правилу JSON Merge Patch, RFC 7396); пусто и было пусто — поле не передаётся,
 * по контракту оно сохраняет прежнее значение.
 */
function optionalValue(value: string, before: string): string | null | undefined {
  if (value.trim()) return value.trim();
  return before.trim() ? null : undefined;
}

/** Имя поля формы в ревизиях и подписях. */
const FIELD: Record<keyof Form, string> = {
  address: 'address',
  desiredDate: 'desiredDate',
  contactName: 'contactName',
  contactPhone: 'contactPhone',
  speed: 'speedMbps',
  tariffType: 'tariffType',
  discount: 'discountPercent',
  contractType: 'contractType',
};

/**
 * Проверки как в форме клиента (ui-requirements.md §6.7) и в коммерческих условиях (§7.3). Для повторной
 * отправки (T10, api-contract.md §10.11) обязательны ещё дата и контакты; при сохранении их можно очистить.
 */
function validate(
  form: Form,
  saved: Form,
  forSubmit: boolean,
): { errors: Errors; payload?: Omit<UpdateRequestDataPayload, 'version'> } {
  const errors: Errors = {};
  if (!form.address.trim()) errors.address = texts.common.required;
  else if (form.address.trim().length > 500) errors.address = f.errors.tooLong(500);
  const speed = form.speed.trim();
  if (!speed) errors.speed = texts.common.required;
  else if (!/^\d+$/.test(speed) || Number(speed) < 1 || Number(speed) > 100_000) errors.speed = f.errors.speed;
  if (forSubmit && !form.desiredDate) errors.desiredDate = texts.common.required;
  else if (form.desiredDate && form.desiredDate < todayIso()) errors.desiredDate = f.errors.date;
  if (forSubmit && !form.contactName.trim()) errors.contactName = texts.common.required;
  if (forSubmit && !form.contactPhone.trim()) errors.contactPhone = texts.common.required;
  else if (form.contactPhone.trim() && !isValidPhone(form.contactPhone.trim())) errors.contactPhone = f.errors.phone;
  let discountPercent: string | undefined;
  if (form.tariffType === 'INDIVIDUAL') {
    const normalized = form.discount.trim() ? normalizePercent(form.discount) : null;
    if (!normalized)
      errors.discount = form.discount.trim() ? texts.commercialTerms.discountInvalid : texts.common.required;
    else discountPercent = normalized;
  }
  if (Object.keys(errors).length > 0) return { errors };
  return {
    errors,
    payload: {
      address: form.address.trim(),
      desiredDate: optionalValue(form.desiredDate, saved.desiredDate),
      contactName: optionalValue(form.contactName, saved.contactName),
      contactPhone: optionalValue(form.contactPhone, saved.contactPhone),
      speedMbps: Number(speed),
      tariffType: form.tariffType,
      // Переход на типовой тариф снимает прежнюю скидку явно, иначе она осталась бы и держала финансовое согласование (R-03)
      discountPercent: form.tariffType === 'INDIVIDUAL' ? discountPercent : saved.discount.trim() ? null : undefined,
      contractType: form.contractType,
    },
  };
}

// Доработка заявки менеджером (T09, T09b, T12 → T10, ui-requirements.md §9.3): что исправить, правка данных
// и условий (PATCH /requests/{id}/data), повторная отправка (POST /requests/{id}/resubmit).
export function ReworkLayout({ request }: { request: RequestView }) {
  return (
    <>
      <ReturnReason request={request} />
      <Columns>
        <ReworkForm request={request} />
        <Columns sx={{ flex: 1, flexDirection: 'column', minWidth: 0, '& > *': { width: '100%' } }}>
          <ClientRequestPanel request={request} />
          <ExternalDataPanel request={request} />
        </Columns>
      </Columns>
      <RequestOverview request={request} />
    </>
  );
}

/** «Что исправить»: комментарии текущего возврата из истории — кто вернул и что написал. */
function ReturnReason({ request }: { request: RequestView }) {
  const { user } = useSession();
  const returns = useQuery({
    queryKey: queryKeys.history(request.id, { returns: true }),
    queryFn: () => loadReturns((query) => requestsApi.history(request.id, query)),
  });
  if (returns.isPending) return null;
  const entries = returns.data ?? [];
  return (
    <Notice tone="warning" title={t.reasonTitle} testId="rework-reason">
      {returns.isError
        ? t.reasonError
        : entries.length === 0
          ? t.reasonUnknown
          : entries.map((entry) => (
              <Box key={entry.id} data-testid="rework-reason-item">
                {`${entry.comment} — ${actorLabel(entry, user)}`}
              </Box>
            ))}
    </Notice>
  );
}

function ReworkForm({ request }: { request: RequestView }) {
  const [form, setForm] = useState<Form>(() => initialForm(request));
  const [saved, setSaved] = useState<Form>(() => initialForm(request));
  const [errors, setErrors] = useState<Errors>({});
  const queryClient = useQueryClient();
  const [conflicts, setConflicts] = useState<FieldConflict<Form>[]>([]);
  const [baseVersion, setBaseVersion] = useState(request.version);
  const dirty = JSON.stringify(form) !== JSON.stringify(saved);
  const resolve = (field: keyof Form) => setConflicts((prev) => prev.filter((item) => item.field !== field));
  const set =
    <K extends keyof Form>(key: K) =>
    (value: Form[K]) => {
      setForm((prev) => ({ ...prev, [key]: value }));
      resolve(key);
    };

  // Пришла новая версия заявки (после 409 карточка перечитывается): нетронутые поля обновляются, правки
  // пользователя остаются, расхождения с обеих сторон показываются и блокируют отправку до выбора.
  if (request.version !== baseVersion) {
    const theirs = initialForm(request);
    const merged = mergeForm(saved, form, theirs, conflicts);
    setBaseVersion(request.version);
    setForm(merged.form);
    setSaved(theirs);
    setConflicts(merged.conflicts);
  }

  const save = useRequestAction(
    request.id,
    async ({ payload, snapshot }: { payload: Omit<UpdateRequestDataPayload, 'version'>; snapshot: Form }) => {
      const updated = await requestsApi.updateData(request.id, { ...payload, version: request.version });
      setSaved(snapshot);
      return updated;
    },
    t.saved,
  );
  // Повторная отправка сначала сохраняет несохранённые изменения, затем отправляет (как форма клиента, §6.7).
  // Успешное сохранение фиксируется сразу: если resubmit упадёт, повторный клик не сохранит ещё раз
  // со старой версией (409), а только отправит заявку с новой версией.
  const resubmit = useRequestAction(
    request.id,
    async ({ payload, snapshot }: { payload: Omit<UpdateRequestDataPayload, 'version'> | null; snapshot: Form }) => {
      let version = request.version;
      if (payload) {
        const updated = await requestsApi.updateData(request.id, { ...payload, version });
        setSaved(snapshot);
        queryClient.setQueryData(queryKeys.request(request.id), updated);
        version = updated.version;
      }
      return requestsApi.resubmit(request.id, version);
    },
    t.resubmitted,
  );
  const serverErrors = fieldErrors(save.error ?? resubmit.error) as Errors & Record<string, string>;

  const checked = (forSubmit: boolean) => {
    const result = validate(form, saved, forSubmit);
    setErrors(result.errors);
    return result.payload;
  };
  const onSave = (event: FormEvent) => {
    event.preventDefault();
    const payload = checked(false);
    if (payload) save.mutate({ payload, snapshot: form });
  };
  const onResubmit = () => {
    const payload = checked(true);
    if (payload) resubmit.mutate({ payload: dirty ? payload : null, snapshot: form });
  };
  const busy = save.isPending || resubmit.isPending || conflicts.length > 0;

  return (
    <Panel component="form" noValidate onSubmit={onSave} gap={16} sx={{ flex: 1 }} data-testid="rework-form">
      <PanelTitle>{t.title}</PanelTitle>
      {conflicts.length > 0 ? (
        <Notice tone="warning" title={t.conflictTitle} testId="rework-conflicts">
          {t.conflictText}
          {conflicts.map(({ field, theirs }) => (
            <Box key={field} sx={{ pt: '8px' }} data-testid={`rework-conflict-${field}`}>
              {t.conflictLine(
                t.fields[FIELD[field]] ?? field,
                valueLabel(FIELD[field], theirs),
                valueLabel(FIELD[field], form[field]),
              )}
              <Box sx={{ display: 'flex', gap: '8px', pt: '4px' }}>
                <Button
                  variant="outlined"
                  sx={{ height: 32 }}
                  onClick={() => resolve(field)}
                  data-testid="action-keep-mine"
                >
                  {t.keepMine}
                </Button>
                <Button
                  variant="outlined"
                  sx={{ height: 32 }}
                  onClick={() => {
                    setForm((prev) => ({ ...prev, [field]: theirs }));
                    resolve(field);
                  }}
                  data-testid="action-take-theirs"
                >
                  {t.takeTheirs}
                </Button>
              </Box>
            </Box>
          ))}
        </Notice>
      ) : null}
      <TextField
        label={f.address}
        required
        value={form.address}
        onChange={set('address')}
        maxLength={500}
        error={errors.address ?? serverErrors.address}
        testId="rework-address"
      />
      <FieldRow>
        <TextField
          label={t.speed}
          required
          value={form.speed}
          onChange={set('speed')}
          inputMode="numeric"
          error={errors.speed ?? serverErrors.speedMbps}
          testId="rework-speed"
        />
        <TextField
          label={f.desiredDate}
          type="date"
          value={form.desiredDate}
          onChange={set('desiredDate')}
          error={errors.desiredDate ?? serverErrors.desiredDate}
          testId="rework-date"
        />
      </FieldRow>
      <FieldRow>
        <TextField
          label={f.contactName}
          value={form.contactName}
          onChange={set('contactName')}
          maxLength={255}
          error={errors.contactName ?? serverErrors.contactName}
          testId="rework-contact-name"
        />
        <TextField
          label={f.contactPhone}
          value={form.contactPhone}
          onChange={set('contactPhone')}
          placeholder={f.phonePlaceholder}
          error={errors.contactPhone ?? serverErrors.contactPhone}
          testId="rework-contact-phone"
        />
      </FieldRow>
      <OptionCards<TariffType>
        name="reworkTariff"
        label={texts.commercialTerms.tariff}
        value={form.tariffType}
        onChange={set('tariffType')}
        direction="row"
        testId="rework-tariff"
        options={[
          { value: 'STANDARD', label: texts.tariffType.STANDARD, hint: texts.commercialTerms.standardHint },
          { value: 'INDIVIDUAL', label: texts.tariffType.INDIVIDUAL, hint: texts.commercialTerms.individualHint },
        ]}
      />
      {form.tariffType === 'INDIVIDUAL' ? (
        <TextField
          label={texts.commercialTerms.discount}
          required
          value={form.discount}
          onChange={set('discount')}
          inputMode="decimal"
          error={errors.discount ?? serverErrors.discountPercent}
          testId="rework-discount"
        />
      ) : null}
      <SelectField
        label={texts.commercialTerms.contract}
        required
        value={form.contractType}
        onChange={(value) => set('contractType')(value as ContractType)}
        options={(['OFFER', 'STANDARD', 'CLIENT_FORM'] as const).map((value) => ({
          value,
          label: texts.contractType[value],
        }))}
        testId="rework-contract"
      />
      <Box sx={{ display: 'flex', gap: '12px', flexWrap: 'wrap', pt: '4px' }}>
        <Button
          variant="contained"
          loading={resubmit.isPending}
          disabled={busy}
          onClick={onResubmit}
          data-testid="action-resubmit"
        >
          {t.resubmit}
        </Button>
        <Button
          type="submit"
          variant="outlined"
          loading={save.isPending}
          disabled={busy || !dirty}
          data-testid="action-save-data"
        >
          {t.save}
        </Button>
      </Box>
    </Panel>
  );
}
