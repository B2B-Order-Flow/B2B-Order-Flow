import Button from '@mui/material/Button';
import Checkbox from '@mui/material/Checkbox';
import Dialog from '@mui/material/Dialog';
import DialogActions from '@mui/material/DialogActions';
import DialogContent from '@mui/material/DialogContent';
import DialogTitle from '@mui/material/DialogTitle';
import FormControl from '@mui/material/FormControl';
import FormControlLabel from '@mui/material/FormControlLabel';
import FormHelperText from '@mui/material/FormHelperText';
import FormLabel from '@mui/material/FormLabel';
import Stack from '@mui/material/Stack';
import Typography from '@mui/material/Typography';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { membersApi, queryKeys } from '../api/endpoints';
import { errorMessage, fieldErrors, isApiError } from '../api/errors';
import { COMPANY_ROLES, type CompanyMemberView, type CompanyRole } from '../api/types';
import { useNotify } from '../components/Notifier';
import { TextField } from '../components/ui/FormField';
import { Notice } from '../components/ui/Notice';
import { useSession } from '../session/SessionProvider';
import { texts } from '../texts/ru';

const t = texts.company;
export type MemberAction = { type: 'add' } | { type: 'edit' | 'remove'; member: CompanyMemberView };

export function MemberDialog({
  companyId,
  action,
  onClose,
}: {
  companyId: string;
  action: MemberAction;
  onClose: () => void;
}) {
  const { user } = useSession();
  const client = useQueryClient();
  const notify = useNotify();
  const member = action.type === 'add' ? undefined : action.member;
  const removing = action.type === 'remove';
  const owner = member?.roles.includes('CLIENT_OWNER');
  const [login, setLogin] = useState('');
  const [roles, setRoles] = useState<CompanyRole[]>(member?.roles ?? ['CLIENT_REQUESTER']);
  const [submitted, setSubmitted] = useState(false);
  const title = removing ? t.confirmRemove : member ? t.edit : t.add;
  const refresh = () => client.invalidateQueries({ queryKey: queryKeys.members(companyId) });
  const mutation = useMutation({
    mutationFn: async () => {
      switch (action.type) {
        case 'add':
          await membersApi.add(companyId, login.trim(), roles);
          break;
        case 'edit':
          await membersApi.update(companyId, action.member.userId, roles);
          break;
        case 'remove':
          await membersApi.remove(companyId, action.member.userId);
          break;
      }
    },
    onSuccess: async () => {
      notify.success(removing ? t.removed : member ? t.updated : t.added);
      onClose();
      if (member && member.userId === user?.id) {
        await client.invalidateQueries({ queryKey: queryKeys.me });
      }
      await refresh();
    },
  });
  const { error, isPending } = mutation;
  const code = isApiError(error) ? error.code : undefined;
  const fields = fieldErrors(error);
  const loginError =
    submitted && !login.trim()
      ? texts.common.required
      : fields.login ||
        (code && ['USER_NOT_FOUND', 'MEMBER_ALREADY_EXISTS', 'USER_ALREADY_IN_COMPANY'].includes(code)
          ? errorMessage(error)
          : undefined);
  const rolesError = submitted && !roles.length ? t.roleRequired : fields.roles;
  const stale =
    isApiError(error) &&
    (error.status === 404 ||
      error.outcomeUnknown ||
      ['ACCESS_DENIED', 'MEMBERSHIP_REVOKED', 'COMPANY_NOT_CONFIRMED', 'ACTIVE_ROLE_REQUIRED'].includes(error.code));
  const hasFieldError = !removing && ((!member && loginError) || rolesError);
  const submit = () => {
    setSubmitted(true);
    if (isPending || stale || (!member && !login.trim()) || (!removing && !roles.length)) return;
    mutation.mutate();
  };

  return (
    <Dialog open fullWidth maxWidth="sm" onClose={isPending ? undefined : onClose}>
      <DialogTitle>{title}</DialogTitle>
      <DialogContent>
        <Stack sx={{ gap: '16px', pt: '4px' }}>
          {member ? (
            <Typography variant="subtitle1" sx={{ overflowWrap: 'anywhere' }}>
              {member.fullName} · {member.login}
            </Typography>
          ) : (
            <TextField
              autoFocus
              required
              label={t.login}
              value={login}
              maxLength={100}
              disabled={isPending || stale}
              error={loginError}
              testId="member-login"
              onChange={(value) => {
                mutation.reset();
                setLogin(value);
              }}
            />
          )}
          {removing ? (
            <Typography>{t.removeHint}</Typography>
          ) : (
            <FormControl component="fieldset" error={Boolean(rolesError)} disabled={isPending || stale}>
              <FormLabel component="legend">{t.roles}</FormLabel>
              {COMPANY_ROLES.filter((role) => role !== 'CLIENT_OWNER' || owner).map((role) => (
                <FormControlLabel
                  key={role}
                  label={texts.roles[role]}
                  control={
                    <Checkbox
                      checked={roles.includes(role)}
                      disabled={role === 'CLIENT_OWNER' || isPending || stale}
                      onChange={(_, checked) => {
                        mutation.reset();
                        setRoles((current) => (checked ? [...current, role] : current.filter((r) => r !== role)));
                      }}
                    />
                  }
                />
              ))}
              {rolesError || owner ? <FormHelperText>{rolesError || t.ownerHint}</FormHelperText> : null}
            </FormControl>
          )}
          {error && !hasFieldError ? (
            <Notice tone="error">
              {isApiError(error) && error.status === 404 ? t.missing : errorMessage(error, { mutation: true })}
            </Notice>
          ) : null}
        </Stack>
      </DialogContent>
      <DialogActions>
        <Button disabled={isPending} onClick={onClose}>
          {texts.common.cancel}
        </Button>
        {stale ? (
          <Button
            onClick={() => {
              onClose();
              void refresh();
            }}
          >
            {texts.common.refresh}
          </Button>
        ) : (
          <Button
            data-testid="member-submit"
            variant="contained"
            color={removing ? 'error' : 'primary'}
            loading={isPending}
            onClick={submit}
          >
            {removing ? t.remove : member ? texts.common.save : t.add}
          </Button>
        )}
      </DialogActions>
    </Dialog>
  );
}
