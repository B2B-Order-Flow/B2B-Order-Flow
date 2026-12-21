import Button from '@mui/material/Button';
import Stack from '@mui/material/Stack';
import { skipToken, useMutation, useQuery } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { useNavigate, useParams, useSearchParams } from 'react-router';
import { archiveApi, exportPath, queryKeys } from '../../api/endpoints';
import { buildQuery } from '../../api/client';
import { isApiError } from '../../api/errors';
import type { ExportCommand, ExportJob } from '../../api/types';
import { LoadingState, ErrorState } from '../../components/states';
import { BackLink } from '../../components/ui/BackLink';
import { Page, Panel, PageTitle, KeyValueGrid } from '../../components/ui/Panel';
import { Notice } from '../../components/ui/Notice';
import { formatDateTime } from '../../lib/format';
import { texts } from '../../texts/ru';
import { ExportButton } from './ExportButton';

const t = texts.archive;

export function ExportPage() {
  const { exportId = '' } = useParams();
  const [params] = useSearchParams();
  // В памяти вкладки остаются только параметры запуска. Ссылку для скачивания всегда запрашиваем заново.
  const { data: command } = useQuery<ExportCommand>({
    queryKey: queryKeys.exportCommand(exportId),
    queryFn: skipToken,
    gcTime: 24 * 60 * 60 * 1000,
  });
  const query = useQuery({
    queryKey: queryKeys.exportJob(exportId),
    queryFn: ({ signal }) => archiveApi.status(exportId, signal),
    gcTime: 0,
    retry: false,
    refetchInterval: ({ state }) =>
      !state.error && (state.data?.status === 'QUEUED' || state.data?.status === 'RUNNING') ? 2000 : false,
  });
  const job = query.data;
  const requestId =
    command?.format === 'PDF' ? command.requestId : job?.format === 'PDF' ? params.get('requestId') : null;
  const back =
    requestId && /^[\w-]+$/.test(requestId)
      ? '/requests/' + requestId
      : '/archive' + (command?.format === 'CSV' ? buildQuery({ ...command.filters }) : '');
  return (
    <Page testId="export-page">
      <BackLink to={back}>{back.startsWith('/requests/') ? t.backToRequest : t.back}</BackLink>
      {query.isPending ? (
        <LoadingState />
      ) : query.isError ? (
        isApiError(query.error) && [403, 404].includes(query.error.status) ? (
          <Notice tone="error">{t.missing}</Notice>
        ) : (
          <ErrorState error={query.error} onRetry={() => void query.refetch()} />
        )
      ) : job ? (
        <ExportResult key={exportId} job={job} command={command} back={back} refresh={() => void query.refetch()} />
      ) : null}
    </Page>
  );
}

function saveFile(file: Blob, job: ExportJob) {
  const url = URL.createObjectURL(file);
  const link = document.createElement('a');
  link.href = url;
  link.download = `export-${job.id}.${job.format.toLowerCase()}`;
  document.body.append(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

function exportProblem(job: ExportJob, expired: boolean, error: unknown) {
  if (job.status === 'FAILED') return job.errorCode === 'EXPORT_TOO_LARGE' ? texts.errors.EXPORT_TOO_LARGE : t.failed;
  if (expired) return t.expired;
  if (error && !(isApiError(error) && error.status === 404)) return t.downloadError;
  return t.unavailable;
}

function ExportResult({
  job,
  command,
  back,
  refresh,
}: {
  job: ExportJob;
  command?: ExportCommand;
  back: string;
  refresh: () => void;
}) {
  const navigate = useNavigate();
  const download = useMutation({ mutationFn: archiveApi.download, retry: false });
  const [elapsed, setElapsed] = useState(false);
  const expires = job.expiresAt ? Date.parse(job.expiresAt) : NaN;
  useEffect(() => {
    if (job.status !== 'READY' || !Number.isFinite(expires)) return;
    const timer = setTimeout(() => setElapsed(true), Math.max(0, expires - Date.now()));
    return () => clearTimeout(timer);
  }, [expires, job.status]);
  const meta = [{ label: t.created, value: formatDateTime(job.createdAt) }];
  if (job.format === 'CSV' && job.rowCount != null) meta.push({ label: t.rows, value: String(job.rowCount) });
  if (job.expiresAt) meta.push({ label: t.expires, value: formatDateTime(job.expiresAt) });
  const status = () => {
    if (job.status === 'QUEUED' || job.status === 'RUNNING')
      return (
        <Notice tone="waiting" title={job.status === 'QUEUED' ? t.queued : t.running}>
          {t.waiting}
        </Notice>
      );
    if (download.isSuccess) return <Notice tone="info">{t.downloaded}</Notice>;
    if (download.isError && isApiError(download.error) && download.error.status === 403)
      return <Notice tone="error">{t.forbidden}</Notice>;
    const expired = job.status === 'EXPIRED' || elapsed || expires <= Date.now();
    if (job.status === 'FAILED' || expired || !exportPath(job) || download.isError) {
      const reason = exportProblem(job, expired, download.error);
      return (
        <>
          <Notice tone="error">{reason}</Notice>
          <Stack direction="row" sx={{ gap: '12px' }}>
            {command ? (
              <ExportButton command={command} restart />
            ) : (
              <Button variant="contained" data-testid="export-start-new" onClick={() => void navigate(back)}>
                {t.startNew}
              </Button>
            )}
            {download.isError && (
              <Button
                onClick={() => {
                  download.reset();
                  refresh();
                }}
              >
                {texts.common.refresh}
              </Button>
            )}
          </Stack>
        </>
      );
    }
    return (
      <Notice
        tone="info"
        title={t.ready}
        action={
          <Button
            variant="contained"
            loading={download.isPending}
            data-testid="export-download"
            onClick={() => download.mutate(job, { onSuccess: (file) => saveFile(file, job) })}
          >
            {t.download}
          </Button>
        }
      >
        {t.once}
      </Notice>
    );
  };
  return (
    <>
      <PageTitle>{job.format === 'CSV' ? t.csvTitle : t.pdfTitle}</PageTitle>
      <Panel>
        <KeyValueGrid items={meta} />
        {status()}
      </Panel>
    </>
  );
}
