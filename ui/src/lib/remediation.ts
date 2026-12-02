import type { RequestView, StageView } from '../api/types';

// Претензия до приёмки (status-model.md T17): замечания устраняет инженер, затем акт отправляют заново.

export function activeRemediation(request: RequestView): StageView | undefined {
  return request.stages?.find((s) => s.type === 'REMEDIATION' && (s.status === 'QUEUED' || s.status === 'IN_PROGRESS'));
}

/** Замечания устранены после последней отправки акта — срок приёмки запустит только новый акт. */
export function needsNewAct(request: RequestView): boolean {
  const sentAt = request.actSentAt ? Date.parse(request.actSentAt) : NaN;
  return (request.stages ?? []).some(
    (s) => s.type === 'REMEDIATION' && s.status === 'DONE' && s.finishedAt && Date.parse(s.finishedAt) > sentAt,
  );
}
