import Button from '@mui/material/Button';
import Stack from '@mui/material/Stack';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect } from 'react';
import { Link, useParams } from 'react-router';
import { initialRequestList, invitationsApi, queryKeys, requestsApi } from '../../api/endpoints';
import { errorMessage, isApiError } from '../../api/errors';
import { ErrorState, LoadingState } from '../../components/states';
import { BackLink } from '../../components/ui/BackLink';
import { Notice } from '../../components/ui/Notice';
import { KeyValueGrid, Page, PageTitle, Panel, Muted } from '../../components/ui/Panel';
import { formatDateTime } from '../../lib/format';
import { useSession } from '../../session/SessionProvider';
import { texts } from '../../texts/ru';

const t = texts.invitations;

export function InvitationPage() {
  const { invitationId = '' } = useParams();
  return <InvitationDetails key={invitationId} id={invitationId} />;
}

function InvitationDetails({ id }: { id: string }) {
  const { user } = useSession();
  const cache = useQueryClient();
  const queryKey = queryKeys.invitation(id);
  const query = useQuery({
    queryKey,
    queryFn: ({ signal }) => invitationsApi.get(id, signal),
    gcTime: 0,
    staleTime: 0,
    refetchOnWindowFocus: true,
    refetchInterval: (q) => (q.state.data?.state === 'PENDING' || q.state.data?.state === 'ACCEPTED' ? 30_000 : false),
  });
  const item = query.data;
  // После смены состояния все основания доступа заново проверяет ядро.
  useEffect(() => {
    if (!item || item.inviteeId !== user?.id || item.state === 'PENDING') return;
    cache.removeQueries({ queryKey: queryKeys.request(item.requestId), type: 'inactive' });
    cache.removeQueries({ queryKey: queryKeys.requestsAll, type: 'inactive' });
    if (item.state === 'ACCEPTED') {
      void cache.prefetchQuery({
        queryKey: queryKeys.requests(initialRequestList),
        queryFn: () => requestsApi.list(initialRequestList),
      });
    }
  }, [cache, item?.requestId, item?.state, item?.inviteeId, user?.id]);
  const answer = useMutation({
    mutationFn: (action: 'accept' | 'reject') => invitationsApi.respond(id, action),
    onMutate: () => cache.cancelQueries({ queryKey }),
    onSuccess: (data) => cache.setQueryData(queryKey, data),
    onError: async (error) => {
      if (isApiError(error) && (error.status === 409 || error.status === 404 || error.outcomeUnknown))
        await query.refetch();
    },
  });
  if (query.isPending) return <LoadingState />;
  if (query.isError || !item)
    return isApiError(query.error) && query.error.status === 404 ? (
      <Page>
        <Notice tone="error">{t.missing}</Notice>
      </Page>
    ) : (
      <ErrorState error={query.error} onRetry={() => void query.refetch()} />
    );
  const recipient = item.inviteeId === user?.id;
  const conflict = isApiError(answer.error) && answer.error.code === 'INVITATION_NOT_PENDING';
  return (
    <Page testId="invitation-page">
      <BackLink to="/notifications">{texts.screens.notifications}</BackLink>
      <PageTitle>
        {t.recipientTitle} {item.requestNumber}
      </PageTitle>
      <Panel sx={{ maxWidth: 760 }}>
        <KeyValueGrid
          items={[
            { label: t.company, value: item.companyName },
            { label: t.sender, value: item.invitedByName },
            { label: t.sent, value: formatDateTime(item.grantedAt) },
          ]}
        />
        <Muted>{t.scope}</Muted>
        <Notice
          tone={item.state === 'PENDING' ? 'waiting' : 'info'}
          testId="invitation-state"
          title={t.state[item.state]}
        >
          {item.state === 'REVOKED' || item.state === 'REJECTED' ? t.unavailable : null}
        </Notice>
        {answer.error && (
          <Notice tone="error">{conflict ? t.changed : errorMessage(answer.error, { mutation: true })}</Notice>
        )}
        <Stack direction="row" sx={{ gap: '12px' }}>
          {recipient && item.state === 'PENDING' && (
            <>
              <Button variant="contained" disabled={answer.isPending} onClick={() => answer.mutate('accept')}>
                {t.accept}
              </Button>
              <Button variant="outlined" disabled={answer.isPending} onClick={() => answer.mutate('reject')}>
                {t.reject}
              </Button>
            </>
          )}
          {recipient && item.state === 'ACCEPTED' && (
            <Button component={Link} to={'/requests/' + item.requestId} variant="contained">
              {t.open}
            </Button>
          )}
          {item.state !== 'PENDING' && (
            <Button component={Link} to="/requests">
              {t.shared}
            </Button>
          )}
        </Stack>
      </Panel>
    </Page>
  );
}
