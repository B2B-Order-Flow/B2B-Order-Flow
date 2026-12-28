import Button from '@mui/material/Button';
import Dialog from '@mui/material/Dialog';
import DialogTitle from '@mui/material/DialogTitle';
import DialogContent from '@mui/material/DialogContent';
import DialogActions from '@mui/material/DialogActions';
import Stack from '@mui/material/Stack';
import Typography from '@mui/material/Typography';
import Divider from '@mui/material/Divider';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { invitationsApi, queryKeys } from '../../api/endpoints';
import type { RequestInvitation } from '../../api/types';
import { errorMessage, fieldErrors, isApiError } from '../../api/errors';
import { useNotify } from '../../components/Notifier';
import { LoadingState, ErrorState } from '../../components/states';
import { TextField } from '../../components/ui/FormField';
import { Notice } from '../../components/ui/Notice';
import { Muted, Panel, PanelTitle } from '../../components/ui/Panel';
import { formatDateTime } from '../../lib/format';
import { texts } from '../../texts/ru';

const t = texts.invitations;
type Action = { type: 'invite' } | { type: 'revoke'; item: RequestInvitation };

export function InvitationPanel({ requestId }: { requestId: string }) {
  const [action, setAction] = useState<Action | null>(null);
  const [login, setLogin] = useState('');
  const [required, setRequired] = useState(false);
  const cache = useQueryClient();
  const notify = useNotify();
  const queryKey = queryKeys.invitations(requestId);
  const list = useQuery({
    queryKey,
    queryFn: ({ signal }) => invitationsApi.list(requestId, signal),
    refetchOnMount: 'always',
    refetchOnWindowFocus: 'always',
    refetchInterval: 30_000,
    retry: false,
  });
  const change = useMutation({
    mutationFn: (cmd: Action) =>
      cmd.type === 'invite'
        ? invitationsApi.create(requestId, login.trim())
        : invitationsApi.respond(cmd.item.id, 'revoke'),
    onSuccess: (result, cmd) => {
      setAction(null);
      notify.success(cmd.type === 'invite' ? t.created : t.revoked);
      cache.setQueryData(queryKey, (old: { content: RequestInvitation[] } | undefined) => ({
        content:
          cmd.type === 'invite'
            ? [result, ...(old?.content ?? [])]
            : (old?.content.map((row) => (row.id === result.id ? result : row)) ?? []),
      }));
      void cache.invalidateQueries({ queryKey });
    },
    onError: (error) => {
      if (isApiError(error) && (error.status === 409 || error.status === 404 || error.outcomeUnknown))
        void list.refetch();
    },
  });
  const open = (cmd: Action) => {
    setAction(cmd);
    setLogin('');
    setRequired(false);
    change.reset();
  };
  const error = change.error;
  const code = isApiError(error) ? error.code : '';
  const loginError = required
    ? texts.common.required
    : code === 'USER_NOT_FOUND'
      ? t.unknownLogin
      : code === 'INVITATION_ALREADY_EXISTS'
        ? t.duplicate
        : fieldErrors(error).login;
  const revoke = action?.type === 'revoke' ? action.item : null;
  const stale =
    revoke && !list.data?.content.some((i) => i.id === revoke.id && (i.state === 'PENDING' || i.state === 'ACCEPTED'));
  const close = () => {
    if (!change.isPending) setAction(null);
  };
  return (
    <Panel data-testid="invitations">
      <Stack direction="row" sx={{ justifyContent: 'space-between', alignItems: 'center' }}>
        <PanelTitle>{t.title}</PanelTitle>
        <Button variant="outlined" onClick={() => open({ type: 'invite' })} disabled={!list.isSuccess}>
          {t.invite}
        </Button>
      </Stack>
      {list.isPending ? (
        <LoadingState />
      ) : list.isError ? (
        <ErrorState error={list.error} onRetry={() => void list.refetch()} />
      ) : list.data.content.length === 0 ? (
        <Muted>{t.empty}</Muted>
      ) : (
        list.data.content.map((item) => (
          <Stack key={item.id} sx={{ gap: '10px' }}>
            <Divider />
            <Stack direction="row" sx={{ alignItems: 'center', gap: '18px' }}>
              <Stack sx={{ flex: 1, minWidth: 0, overflowWrap: 'anywhere' }}>
                <Typography variant="subtitle1">
                  {item.inviteeName} · {item.inviteeLogin}
                </Typography>
                <Muted>{formatDateTime(item.grantedAt)}</Muted>
              </Stack>
              <Typography>{t.state[item.state]}</Typography>
              {(item.state === 'PENDING' || item.state === 'ACCEPTED') && (
                <Button onClick={() => open({ type: 'revoke', item })}>{t.revoke}</Button>
              )}
            </Stack>
          </Stack>
        ))
      )}
      {action && (
        <Dialog open fullWidth maxWidth="sm" onClose={close}>
          <DialogTitle>{revoke ? t.confirm : t.invite}</DialogTitle>
          <DialogContent>
            <Stack sx={{ gap: '16px', pt: '4px' }}>
              {revoke ? (
                <>
                  <Typography>
                    {revoke.inviteeName} · {revoke.inviteeLogin}
                  </Typography>
                  <Muted>{t.revokeHint}</Muted>
                </>
              ) : (
                <>
                  <Muted>{t.scope}</Muted>
                  <TextField
                    autoFocus
                    required
                    label={t.login}
                    testId="invite-login"
                    maxLength={100}
                    disabled={change.isPending}
                    value={login}
                    onChange={(v) => {
                      setLogin(v);
                      setRequired(false);
                      change.reset();
                    }}
                    error={loginError}
                  />
                </>
              )}
              {stale || code === 'INVITATION_NOT_ACTIVE' ? (
                <Notice tone="warning">{t.changed}</Notice>
              ) : error && !loginError ? (
                <Notice tone="error">{errorMessage(error, { mutation: true })}</Notice>
              ) : null}
            </Stack>
          </DialogContent>
          <DialogActions>
            <Button disabled={change.isPending} onClick={close}>
              {texts.common.cancel}
            </Button>
            {!stale && code !== 'INVITATION_NOT_ACTIVE' && (
              <Button
                data-testid="invite-confirm"
                variant="contained"
                disabled={!list.isSuccess}
                loading={change.isPending}
                onClick={() => {
                  if (!revoke && !login.trim()) {
                    setRequired(true);
                    return;
                  }
                  change.mutate(action);
                }}
              >
                {revoke ? t.revoke : t.invite}
              </Button>
            )}
          </DialogActions>
        </Dialog>
      )}
    </Panel>
  );
}
