import Button from '@mui/material/Button';
import Stack from '@mui/material/Stack';
import { useQuery } from '@tanstack/react-query';
import { Navigate, useNavigate, useSearchParams } from 'react-router';
import { archiveApi, queryKeys } from '../../api/endpoints';
import { ARCHIVE_STATUSES, ARCHIVE_SEGMENTS, type ArchiveFilters, type RequestView } from '../../api/types';
import { StatusBadge } from '../../components/StatusBadge';
import { LoadingState, ErrorState, EmptyState } from '../../components/states';
import { Cell, DataTable, type Column } from '../../components/ui/DataTable';
import { TextField, SelectField } from '../../components/ui/FormField';
import { Page, PageTitle, Panel, Muted } from '../../components/ui/Panel';
import { formatDate, formatSpeed } from '../../lib/format';
import { isCompanyRole } from '../../session/roles';
import { useSession } from '../../session/SessionProvider';
import { texts } from '../../texts/ru';
import { ExportButton } from './ExportButton';

const t = texts.archive;
const labels = texts.requests.columns;
const size = 20;
// Дата в колонке «Дата закрытия» показывается в поясе браузера; фильтр по ней
// должен считать границы в том же поясе, иначе полночь «съезжает» на соседний день.
const timezone = Intl.DateTimeFormat().resolvedOptions().timeZone;

export function ArchivePage() {
  const { activeRole } = useSession();
  const navigate = useNavigate();
  const [params, setParams] = useSearchParams();
  const status = ARCHIVE_STATUSES.find((s) => s === params.get('status'));
  const segment = ARCHIVE_SEGMENTS.find((s) => s === params.get('segment'));
  const closedFrom = params.get('closedFrom') || undefined;
  const closedTo = params.get('closedTo') || undefined;
  const invalid = Boolean(closedFrom && closedTo && closedFrom > closedTo);
  const current = Number(params.get('page'));
  const page = Number.isSafeInteger(current) && current > 0 ? current : 0;
  // Один набор фильтров для выдачи и полной выгрузки, без page и size в CSV.
  const filters: ArchiveFilters = {
    status: status ? [status] : undefined,
    segment: segment ? [segment] : undefined,
    closedFrom,
    closedTo,
    timezone,
  };
  const list = { ...filters, page, size };
  const query = useQuery({
    queryKey: queryKeys.archive(list),
    queryFn: ({ signal }) => archiveApi.list(list, signal),
    enabled: !invalid,
  });
  const change = (key: keyof ArchiveFilters | 'page') => (value: string) => {
    const next = new URLSearchParams(params);
    next.delete('page');
    if (value) next.set(key, value);
    else next.delete(key);
    setParams(next, { replace: true });
  };
  const columns: Column<RequestView>[] = [
    { key: 'number', title: labels.number, width: 166, render: (r) => <Cell strong>{r.number}</Cell> },
    { key: 'address', title: labels.address, render: (r) => <Cell>{r.address ?? '—'}</Cell> },
    { key: 'speed', title: labels.speed, width: 106, render: (r) => <Cell>{formatSpeed(r.requestedSpeedMbps)}</Cell> },
    { key: 'status', title: labels.status, width: 185, render: (r) => <StatusBadge status={r.status} /> },
    {
      key: 'closed',
      title: t.closed,
      width: 130,
      render: (r) => <Cell>{r.closedAt ? formatDate(r.closedAt) : '—'}</Cell>,
    },
  ];
  if (!isCompanyRole(activeRole))
    columns.splice(1, 0, {
      key: 'company',
      title: labels.company,
      width: 190,
      render: (r) => <Cell>{r.companyName ?? '—'}</Cell>,
    });
  const data = query.data;
  const total = data?.page.totalElements ?? 0;
  // Сохранённая ссылка может указывать за конец изменившейся выборки.
  if (!invalid && query.isSuccess && total > 0 && page >= query.data.page.totalPages && page > 0) {
    const last = Math.max(0, query.data.page.totalPages - 1);
    const corrected = new URLSearchParams(params);
    if (last) corrected.set('page', String(last));
    else corrected.delete('page');
    return <Navigate replace to={{ search: corrected.toString() }} />;
  }
  const start = data ? data.page.number * data.page.size : 0;
  return (
    <Page testId="archive-page">
      <Stack direction="row" sx={{ alignItems: 'center', justifyContent: 'space-between' }}>
        <Stack sx={{ gap: '4px' }}>
          <PageTitle>{t.title}</PageTitle>
          <Muted>{t.subtitle}</Muted>
        </Stack>
        <ExportButton command={{ format: 'CSV', filters }} disabled={invalid || total === 0 || query.isError} />
      </Stack>
      <Panel direction="row" sx={{ alignItems: 'flex-start' }}>
        <SelectField
          testId="archive-status"
          label={labels.status}
          value={status ?? ''}
          onChange={change('status')}
          placeholder={t.all}
          options={ARCHIVE_STATUSES.map((value) => ({ value, label: texts.requestStatus[value].label }))}
        />
        <SelectField
          testId="archive-segment"
          label={t.segment}
          value={segment ?? ''}
          onChange={change('segment')}
          placeholder={t.allSegments}
          options={ARCHIVE_SEGMENTS.map((value) => ({ value, label: texts.segment[value] ?? value }))}
        />
        <TextField
          testId="archive-from"
          type="date"
          label={t.from}
          value={closedFrom ?? ''}
          onChange={change('closedFrom')}
        />
        <TextField
          testId="archive-to"
          type="date"
          label={t.to}
          value={closedTo ?? ''}
          onChange={change('closedTo')}
          error={invalid ? t.invalidDates : undefined}
        />
        <Button
          variant="text"
          sx={{ mt: '26px' }}
          data-testid="archive-reset"
          disabled={!params.size}
          onClick={() => setParams({}, { replace: true })}
        >
          {t.reset}
        </Button>
      </Panel>
      {invalid ? null : query.isPending ? (
        <LoadingState />
      ) : query.isError ? (
        <ErrorState error={query.error} onRetry={() => void query.refetch()} />
      ) : data && total > 0 ? (
        <>
          <DataTable
            label={t.title}
            testId="archive-table"
            columns={columns}
            rows={data.content}
            rowKey={(r) => r.id}
            rowTestId={(r) => 'archive-row-' + r.number}
            onRowClick={(r) => void navigate('/requests/' + r.id, { state: { archiveSearch: params.toString() } })}
          />
          <Stack direction="row" sx={{ gap: '12px', alignItems: 'center' }}>
            {data.content.length > 0 && (
              <Muted variant="caption">{texts.requests.shown(start + 1, start + data.content.length, total)}</Muted>
            )}
            {data.page.totalPages > 1 && (
              <>
                <Button disabled={!page} onClick={() => change('page')(page === 1 ? '' : String(page - 1))}>
                  {texts.requests.prev}
                </Button>
                <Button disabled={page + 1 >= data.page.totalPages} onClick={() => change('page')(String(page + 1))}>
                  {texts.requests.next}
                </Button>
              </>
            )}
          </Stack>
        </>
      ) : (
        <EmptyState text={params.size ? t.noResults : t.empty} />
      )}
    </Page>
  );
}
