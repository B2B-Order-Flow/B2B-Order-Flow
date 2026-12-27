import type { RequestView } from '../api/types';
import type { Session } from '../session/SessionProvider';
import { isCompanyRole } from '../session/roles';

type Access = Pick<Session, 'user' | 'activeRole' | 'company'>;

export function canInvite(request: RequestView, { user, activeRole, company }: Access) {
  if (!user || !isCompanyRole(activeRole) || company?.id !== request.companyId || company.status !== 'ACTIVE')
    return false;
  const roles = user.companyRoles ?? [];
  return roles.includes('CLIENT_OWNER') || (roles.includes('CLIENT_REQUESTER') && user.id === request.createdBy);
}

// У приглашённого нет отдельной роли в /me. Ядро отдаёт ему клиентскую проекцию
// даже при выбранной роли оператора. Права на запись всегда проверяет ядро.
export function isViewer(request: RequestView, { activeRole, company }: Access) {
  if (!activeRole || activeRole === 'ADMIN') return true;
  if (isCompanyRole(activeRole)) return company?.id !== request.companyId;
  if (activeRole === 'COORDINATOR' || activeRole === 'B2B_HEAD') return false;
  return (
    !request.managerId &&
    !request.crmManagerId &&
    request.segment == null &&
    request.debtAmount == null &&
    request.isGovCustomer == null &&
    request.capex == null &&
    request.constructionDays == null &&
    !request.stages?.some((s) => s.queueRole || s.assigneeId)
  );
}
