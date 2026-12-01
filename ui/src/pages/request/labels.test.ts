import { describe, expect, it } from 'vitest';
import type { AuditEntry } from '../../api/types';
import { texts } from '../../texts/ru';
import { actionLabel } from './labels';

const entry = (action: string, fromStatus: string, toStatus: string): AuditEntry => ({
  id: action,
  createdAt: '2026-12-01T09:00:00Z',
  action,
  fromStatus,
  toStatus,
});

describe('Подписи истории SC-01', () => {
  it('фиксация условий и смена статуса не выглядят одним и тем же переходом', () => {
    const terms = actionLabel(entry('REQUEST_COMMERCIAL_TERMS_SET', 'WITH_MANAGER', 'TECH_CHECK'));
    const status = actionLabel(entry('REQUEST_STATUS_CHANGED', 'WITH_MANAGER', 'TECH_CHECK'));
    expect(terms).toBe('· коммерческие условия зафиксированы');
    expect(status).toBe(texts.requestCard.transition('У менеджера', 'Проверка ТВ'));
  });

  it('завершение проверки данных не показывается переходом статуса в самого себя', () => {
    expect(actionLabel(entry('REQUEST_DATA_CHECK_COMPLETED', 'DATA_CHECK', 'DATA_CHECK'))).toBe(
      '· проверка данных завершена',
    );
  });
});
