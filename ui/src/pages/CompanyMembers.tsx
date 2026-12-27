import Box from '@mui/material/Box';
import Button from '@mui/material/Button';
import Stack from '@mui/material/Stack';
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { membersApi, queryKeys } from '../api/endpoints';
import { isApiError } from '../api/errors';
import type { CompanyMemberView } from '../api/types';
import { EmptyState, ErrorState, LoadingState } from '../components/states';
import { Avatar } from '../components/ui/Brand';
import { Cell, DataTable, TwoLineCell, type Column } from '../components/ui/DataTable';
import { Muted, PanelTitle } from '../components/ui/Panel';
import { Notice } from '../components/ui/Notice';
import { formatDate } from '../lib/format';
import { texts } from '../texts/ru';
import { c } from '../theme/tokens';
import { MemberDialog, type MemberAction } from './MemberDialog';

const t = texts.company;

export function CompanyMembers({
  companyId,
  activeRole,
}: {
  companyId: string;
  activeRole: 'CLIENT_OWNER' | 'CLIENT_ADMIN';
}) {
  const [action, setAction] = useState<MemberAction | null>(null);
  const list = useQuery({
    queryKey: queryKeys.members(companyId),
    queryFn: ({ signal }) => membersApi.list(companyId, signal),
    refetchOnMount: 'always',
  });
  const columns: Column<CompanyMemberView>[] = [
    {
      key: 'employee',
      title: t.employee,
      render: (member) => (
        <Stack direction="row" sx={{ alignItems: 'center', gap: '12px', overflowWrap: 'anywhere' }}>
          <Avatar name={member.fullName} size={36} />
          <TwoLineCell title={member.fullName} subtitle={member.login} />
        </Stack>
      ),
    },
    {
      key: 'roles',
      title: t.roles,
      width: 200,
      render: (member) => <Cell>{member.roles.map((role) => texts.roles[role]).join(', ')}</Cell>,
    },
    { key: 'addedAt', title: t.addedAt, width: 104, render: (member) => <Cell>{formatDate(member.addedAt)}</Cell> },
    {
      key: 'actions',
      title: t.actions,
      width: 380,
      render: (member) => {
        const owner = member.roles.includes('CLIENT_OWNER');
        if (owner && activeRole !== 'CLIENT_OWNER') return null;
        return (
          <Stack direction="row" sx={{ gap: '4px', flexWrap: 'wrap' }}>
            <Button size="small" onClick={() => setAction({ type: 'edit', member })}>
              {t.edit}
            </Button>
            {!owner && (
              <Button
                size="small"
                sx={{ color: c('status-red-fg') }}
                onClick={() => setAction({ type: 'remove', member })}
              >
                {t.remove}
              </Button>
            )}
          </Stack>
        );
      },
    },
  ];
  return (
    <Stack data-testid="company-members" sx={{ gap: '14px' }}>
      <Box sx={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '12px' }}>
        <Stack sx={{ gap: '4px' }}>
          <PanelTitle>{t.members}</PanelTitle>
          <Muted>{t.membersHint}</Muted>
        </Stack>
        {list.isSuccess && (
          <Button variant="contained" data-testid="member-add" onClick={() => setAction({ type: 'add' })}>
            {t.addMember}
          </Button>
        )}
      </Box>
      {list.isPending ? (
        <LoadingState />
      ) : list.isError ? (
        isApiError(list.error) && list.error.status === 404 ? (
          <Notice tone="error" action={<Button onClick={() => void list.refetch()}>{texts.common.refresh}</Button>}>
            {t.unavailable}
          </Notice>
        ) : (
          <ErrorState error={list.error} onRetry={() => void list.refetch()} />
        )
      ) : list.data.content.length === 0 ? (
        <EmptyState text={t.empty} />
      ) : (
        <DataTable
          label={t.members}
          rows={list.data.content}
          columns={columns}
          rowKey={(m) => m.userId}
          rowTestId={(m) => 'member-row-' + m.userId}
        />
      )}
      {action && <MemberDialog companyId={companyId} action={action} onClose={() => setAction(null)} />}
    </Stack>
  );
}
