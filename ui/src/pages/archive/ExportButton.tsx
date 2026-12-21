import Button from '@mui/material/Button';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from 'react-router';
import { archiveApi, queryKeys } from '../../api/endpoints';
import type { ExportCommand } from '../../api/types';
import { useNotify } from '../../components/Notifier';
import { exportPagePath } from '../../lib/exportPagePath';
import { texts } from '../../texts/ru';

export function ExportButton({
  command,
  disabled,
  restart = false,
}: {
  command: ExportCommand;
  disabled?: boolean;
  restart?: boolean;
}) {
  const navigate = useNavigate();
  const client = useQueryClient();
  const notify = useNotify();
  const create = useMutation({ mutationFn: archiveApi.create, onError: notify.error });
  const csv = command.format === 'CSV';
  const start = () =>
    create.mutate(command, {
      onSuccess: (job, body) => {
        // Параметры повтора живут только в кэше сессии. Сервер не возвращает их в статусе.
        client.setQueryData(queryKeys.exportCommand(job.id), body);
        void navigate(exportPagePath(job.id, body.format === 'PDF' ? body.requestId : undefined), { replace: restart });
      },
    });
  return (
    <Button
      data-testid={restart ? 'export-retry' : csv ? 'export-csv' : 'export-pdf'}
      variant={csv || restart ? 'contained' : 'outlined'}
      disabled={disabled}
      loading={create.isPending}
      onClick={start}
    >
      {restart ? texts.archive.retry : csv ? texts.archive.csv : texts.archive.pdf}
    </Button>
  );
}
