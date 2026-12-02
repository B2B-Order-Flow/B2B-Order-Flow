import Box from '@mui/material/Box';
import Typography from '@mui/material/Typography';
import { texts } from '../../texts/ru';
import { c, radius, textStyles } from '../../theme/tokens';

/**
 * Логотип из презентации защиты: знак маршрута — три узла на светлом круге — и название. Знак нарисован
 * векторно цветами темы, поэтому одинаково чёткий в светлой и тёмной теме.
 */
export function Brand() {
  return (
    <Box sx={{ display: 'flex', alignItems: 'center', gap: '10px', flexShrink: 0 }}>
      <BrandMark size={30} />
      <Typography variant="subtitle1" component="span" sx={{ color: c('text-primary') }}>
        {texts.app.name}
      </Typography>
    </Box>
  );
}

export function BrandMark({ size }: { size: number }) {
  return (
    <Box
      component="svg"
      viewBox="0 0 512 512"
      aria-hidden="true"
      focusable="false"
      data-testid="brand-mark"
      sx={{ width: size, height: size, flexShrink: 0, display: 'block' }}
    >
      <circle cx="256" cy="256" r="256" fill={c('action-primary-soft')} />
      <g stroke={c('action-primary')} strokeWidth="30" strokeLinecap="round">
        <line x1="140" y1="315" x2="236" y2="212" />
        <line x1="276" y1="212" x2="372" y2="315" />
      </g>
      <circle cx="256" cy="192" r="34" fill="none" stroke={c('action-primary')} strokeWidth="27" />
      <circle cx="140" cy="315" r="43" fill={c('action-primary')} />
      <circle cx="372" cy="315" r="43" fill={c('action-primary')} />
    </Box>
  );
}

/** Инициалы: «Алексей Соколов» → «АС». */
export function initials(fullName: string | undefined): string {
  if (!fullName) return '?';
  const parts = fullName.trim().split(/\s+/).filter(Boolean);
  return parts
    .slice(0, 2)
    .map((part) => part[0]!.toUpperCase())
    .join('');
}

export function Avatar({ name, size = 40 }: { name: string | undefined; size?: number }) {
  return (
    <Box
      aria-hidden
      sx={{
        ...textStyles.label,
        width: size,
        height: size,
        flexShrink: 0,
        borderRadius: `${radius.full}px`,
        bgcolor: c('action-primary-soft'),
        color: c('action-primary-text'),
        display: 'grid',
        placeItems: 'center',
      }}
    >
      {initials(name)}
    </Box>
  );
}
