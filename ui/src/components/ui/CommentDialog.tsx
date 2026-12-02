import Button from '@mui/material/Button';
import Dialog from '@mui/material/Dialog';
import DialogActions from '@mui/material/DialogActions';
import DialogContent from '@mui/material/DialogContent';
import DialogTitle from '@mui/material/DialogTitle';
import Stack from '@mui/material/Stack';
import Typography from '@mui/material/Typography';
import { useState } from 'react';
import { texts } from '../../texts/ru';
import { c } from '../../theme/tokens';
import { TextField } from './FormField';

/** Окно с обязательным текстом: претензия, просьба клиента, причина отказа. */
export function CommentDialog({
  title,
  text,
  label,
  confirm,
  pending,
  serverError,
  testId,
  confirmTestId,
  onSubmit,
  onClose,
}: {
  title: string;
  text: string;
  label: string;
  confirm: string;
  pending: boolean;
  serverError?: string;
  testId: string;
  confirmTestId: string;
  onSubmit: (comment: string) => void;
  onClose: () => void;
}) {
  const [comment, setComment] = useState('');
  const [error, setError] = useState<string>();

  const submit = () => {
    if (!comment.trim()) {
      setError(texts.common.required);
      return;
    }
    setError(undefined);
    onSubmit(comment.trim());
  };

  return (
    <Dialog open onClose={onClose} maxWidth="sm" fullWidth>
      <DialogTitle>{title}</DialogTitle>
      <DialogContent>
        <Stack sx={{ gap: '14px', pt: '4px' }}>
          <Typography variant="body1" sx={{ color: c('text-secondary') }}>
            {text}
          </Typography>
          <TextField
            label={label}
            required
            value={comment}
            onChange={setComment}
            rows={4}
            maxLength={4000}
            autoFocus
            error={error ?? serverError}
            testId={testId}
          />
        </Stack>
      </DialogContent>
      <DialogActions>
        <Button variant="text" onClick={onClose}>
          {texts.common.close}
        </Button>
        <Button variant="contained" loading={pending} onClick={submit} data-testid={confirmTestId}>
          {confirm}
        </Button>
      </DialogActions>
    </Dialog>
  );
}
