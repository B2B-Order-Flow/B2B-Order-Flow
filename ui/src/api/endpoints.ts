import { api, downloadFile, newIdempotencyKey } from './client';
import type {
  ArchiveFilters,
  ExportCommand,
  ExportJob,
  AuditEntry,
  CancellationCostsPayload,
  CancellationReasonPayload,
  CancellationRejectPayload,
  CancellationRequestView,
  CommercialTermsPayload,
  OperatorUserView,
  CompanyDecisionRequest,
  CompanyMemberView,
  CompanyRole,
  CompanyStatus,
  CompanyView,
  ConfirmCostsPayload,
  ContractChangeRequestPayload,
  ContractConcludedPayload,
  DefectClaimPayload,
  DictionaryView,
  LoginRequest,
  LoginResponse,
  NotificationQuery,
  NotificationView,
  Page,
  PageQuery,
  RegisterCompanyRequest,
  RegisterUserRequest,
  RequestListQuery,
  RequestPayload,
  RequestRevisionView,
  StageReturnPayload,
  UpdateRequestDataPayload,
  RequestView,
  RequestInvitation,
  RouteView,
  SlaView,
  StageDecisionPayload,
  StageProblemPayload,
  Role,
  StageQueueQuery,
  StageType,
  StageView,
  TechResultPayload,
  UserView,
} from './types';

// Операции недели 1 (api-contract.md §4.1, 6.1, 6.2). Пути — внешние, без префикса /api/v1.

export const authApi = {
  login: (body: LoginRequest) => api.post<LoginResponse>('/auth/login', { body, skipAuthHandling: true }),
  register: (body: RegisterUserRequest) => api.post<UserView>('/auth/register', { body, skipAuthHandling: true }),
  me: () => api.get<UserView>('/me'),
};

export const membersApi = {
  list: (companyId: string, signal?: AbortSignal) =>
    api.get<{ content: CompanyMemberView[] }>(`/companies/${companyId}/members`, { signal }),
  add: (companyId: string, login: string, roles: CompanyRole[]) =>
    api.post<CompanyMemberView>(`/companies/${companyId}/members`, {
      body: { login, roles },
      idempotencyKey: newIdempotencyKey(),
    }),
  update: (companyId: string, userId: string, roles: CompanyRole[]) =>
    api.put<CompanyMemberView>(`/companies/${companyId}/members/${userId}/roles`, { body: { roles } }),
  remove: (companyId: string, userId: string) => api.delete<void>(`/companies/${companyId}/members/${userId}`),
};

export const companiesApi = {
  register: (body: RegisterCompanyRequest, idempotencyKey = newIdempotencyKey()) =>
    api.post<CompanyView>('/companies', { body, idempotencyKey }),
  get: (companyId: string) => api.get<CompanyView>(`/companies/${companyId}`),
  listForConfirmation: (query: PageQuery & { status?: CompanyStatus } = { status: 'PENDING' }) =>
    api.get<Page<CompanyView>>('/admin/companies', { query: { ...query } }),
  confirm: (companyId: string, body: CompanyDecisionRequest = {}) =>
    api.post<CompanyView>(`/admin/companies/${companyId}/confirm`, { body }),
  reject: (companyId: string, body: CompanyDecisionRequest) =>
    api.post<CompanyView>(`/admin/companies/${companyId}/reject`, { body }),
};

export const invitationsApi = {
  list: (requestId: string, signal: AbortSignal) =>
    api.get<{ content: RequestInvitation[] }>(`/requests/${requestId}/invitations`, { signal }),
  create: (requestId: string, login: string) =>
    api.post<RequestInvitation>(`/requests/${requestId}/invitations`, {
      body: { login },
      idempotencyKey: newIdempotencyKey(),
    }),
  get: (id: string, signal: AbortSignal) => api.get<RequestInvitation>(`/invitations/${id}`, { signal }),
  respond: (id: string, action: 'accept' | 'reject' | 'revoke') =>
    api.post<RequestInvitation>(`/invitations/${id}/${action}`),
};

export const initialRequestList = { page: 0, size: 20, sort: 'createdAt,desc' } as const;

export const requestsApi = {
  list: (query: RequestListQuery = {}) => api.get<Page<RequestView>>('/requests', { query: { ...query } }),
  get: (requestId: string) => api.get<RequestView>(`/requests/${requestId}`),
  history: (requestId: string, query: PageQuery = {}) =>
    api.get<Page<AuditEntry>>(`/requests/${requestId}/history`, { query: { ...query } }),
  create: (body: RequestPayload, idempotencyKey: string) =>
    api.post<RequestView>('/requests', { body, idempotencyKey }),
  updateDraft: (requestId: string, body: RequestPayload & { version: number }) =>
    api.patch<RequestView>(`/requests/${requestId}`, { body }),
  deleteDraft: (requestId: string, version: number) =>
    api.delete<void>(`/requests/${requestId}`, { query: { version } }),
  submit: (requestId: string, version: number) =>
    api.post<RequestView>(`/requests/${requestId}/submit`, { body: { version } }),
  recheckData: (requestId: string, version: number) =>
    api.post<RequestView>(`/requests/${requestId}/recheck-data`, { body: { version } }),
  claim: (requestId: string, version: number) =>
    api.post<RequestView>(`/requests/${requestId}/claim`, { body: { version } }),
  assignManager: (requestId: string, managerId: string, version: number) =>
    api.post<RequestView>(`/requests/${requestId}/assign-manager`, { body: { managerId, version } }),
  // Неделя 2 (api-contract.md §6.2, 6.5, 6.13)
  commercialTerms: (requestId: string, body: CommercialTermsPayload) =>
    api.post<RequestView>(`/requests/${requestId}/commercial-terms`, { body }),
  acceptOffer: (requestId: string, version: number) =>
    api.post<RequestView>(`/requests/${requestId}/contract/accept-offer`, { body: { version } }),
  contractSent: (requestId: string, version: number) =>
    api.post<RequestView>(`/requests/${requestId}/contract/sent`, { body: { version } }),
  contractConcluded: (requestId: string, body: ContractConcludedPayload) =>
    api.post<RequestView>(`/requests/${requestId}/contract/concluded`, { body }),
  actSent: (requestId: string, version: number) =>
    api.post<RequestView>(`/requests/${requestId}/act/sent`, { body: { version } }),
  actSigned: (requestId: string, version: number) =>
    api.post<RequestView>(`/requests/${requestId}/act/signed`, { body: { version } }),
  closeByDefault: (requestId: string, version: number) =>
    api.post<RequestView>(`/requests/${requestId}/close-by-default`, { body: { version } }),
  // Доработка — неделя 3 (api-contract.md §6.2): правка данных, повторная отправка (T10), ревизии
  updateData: (requestId: string, body: UpdateRequestDataPayload) =>
    api.patch<RequestView>(`/requests/${requestId}/data`, { body }),
  resubmit: (requestId: string, version: number) =>
    api.post<RequestView>(`/requests/${requestId}/resubmit`, { body: { version } }),
  revisions: (requestId: string, query: PageQuery = {}) =>
    api.get<Page<RequestRevisionView>>(`/requests/${requestId}/revisions`, { query: { ...query } }),
  /** T12: просьба клиента изменить условия до подписания — заявка уходит на доработку. */
  contractChangeRequest: (requestId: string, body: ContractChangeRequestPayload) =>
    api.post<RequestView>(`/requests/${requestId}/contract/change-request`, { body }),
  /** T17: претензия клиента до приёмки. */
  defectClaim: (requestId: string, body: DefectClaimPayload) =>
    api.post<RequestView>(`/requests/${requestId}/defect-claim`, { body }),
  /** Таймеры этапов и контрольные сроки (оператору; клиенту SLA не отдаётся). */
  sla: (requestId: string) => api.get<SlaView>(`/requests/${requestId}/sla`),
  /** План маршрута с волнами и ещё не созданными этапами (неделя 3). */
  route: (requestId: string) => api.get<RouteView>(`/requests/${requestId}/route`),
};

// Этапы — неделя 2 (api-contract.md §6.4, 6.13).
export const stagesApi = {
  decide: (stageId: string, body: StageDecisionPayload) => api.post<StageView>(`/stages/${stageId}/decision`, { body }),
  queue: (query: StageQueueQuery) => api.get<Page<StageView>>('/stages', { query: { ...query } }),
  my: () => api.get<Page<StageView>>('/stages/my'),
  claim: (stageId: string, version: number) => api.post<StageView>(`/stages/${stageId}/claim`, { body: { version } }),
  assign: (stageId: string, assigneeId: string, version: number) =>
    api.post<StageView>(`/stages/${stageId}/assign`, { body: { assigneeId, version } }),
  techResult: (stageId: string, body: TechResultPayload) =>
    api.post<StageView>(`/stages/${stageId}/tech-result`, { body }),
  complete: (stageId: string, version: number) =>
    api.post<StageView>(`/stages/${stageId}/complete`, { body: { version } }),
  activate: (stageId: string, version: number) =>
    api.post<StageView>(`/stages/${stageId}/activate`, { body: { version } }),
  /** T15: проблема на объекте. */
  problem: (stageId: string, body: StageProblemPayload) => api.post<StageView>(`/stages/${stageId}/problem`, { body }),
  /** T09b: вернуть заявку менеджеру с проверки ТВ. */
  returnToRework: (stageId: string, body: StageReturnPayload) =>
    api.post<StageView>(`/stages/${stageId}/return`, { body }),
};

// Отмена заявки — неделя 3 (api-contract.md §6.6). Действия над запросом передают версию запроса, а не заявки.
export const cancellationsApi = {
  /** T19: односторонняя отмена. */
  cancel: (requestId: string, body: CancellationReasonPayload) =>
    api.post<RequestView>(`/requests/${requestId}/cancel`, { body }),
  /** T20: запрос на отмену по соглашению. */
  create: (requestId: string, body: CancellationReasonPayload, idempotencyKey: string) =>
    api.post<CancellationRequestView>(`/requests/${requestId}/cancellation-requests`, { body, idempotencyKey }),
  /** Новые сверху. */
  list: (requestId: string) => api.get<Page<CancellationRequestView>>(`/requests/${requestId}/cancellation-requests`),
  costs: (cancellationId: string, body: CancellationCostsPayload) =>
    api.post<CancellationRequestView>(`/cancellation-requests/${cancellationId}/costs`, { body }),
  confirmCosts: (cancellationId: string, body: ConfirmCostsPayload) =>
    api.post<CancellationRequestView>(`/cancellation-requests/${cancellationId}/confirm-costs`, { body }),
  approve: (cancellationId: string, version: number) =>
    api.post<CancellationRequestView>(`/cancellation-requests/${cancellationId}/approve`, { body: { version } }),
  accept: (cancellationId: string, version: number) =>
    api.post<CancellationRequestView>(`/cancellation-requests/${cancellationId}/accept`, { body: { version } }),
  reject: (cancellationId: string, body: CancellationRejectPayload) =>
    api.post<CancellationRequestView>(`/cancellation-requests/${cancellationId}/reject`, { body }),
  withdraw: (cancellationId: string, version: number) =>
    api.post<CancellationRequestView>(`/cancellation-requests/${cancellationId}/withdraw`, { body: { version } }),
};

// Справочники (api-contract.md §6.11): причины отклонения сужаются по шагу.
export const dictionariesApi = {
  rejectionReasons: (stageType: StageType) =>
    api.get<DictionaryView>('/dictionaries/rejection-reasons', { query: { stageType } }),
  cancelReasons: () => api.get<DictionaryView>('/dictionaries/cancel-reasons'),
};

// Сотрудники оператора с ролью — для назначения менеджера и исполнителя (api-contract.md §6.1).
export const usersApi = {
  byRole: (role: Role) => api.get<Page<OperatorUserView>>('/users', { query: { role, size: 100 } }),
};

// Уведомления (api-contract.md §6.9, notifications.md §7): прочтение — без тела, ответ 204.
export const notificationsApi = {
  list: (query: NotificationQuery = {}) => api.get<Page<NotificationView>>('/notifications', { query: { ...query } }),
  read: (notificationId: string) => api.post<void>(`/notifications/${notificationId}/read`),
  readAll: () => api.post<void>('/notifications/read-all'),
};

// Ключи кэша TanStack Query: одно место, чтобы инвалидировать согласованно.
export const queryKeys = {
  archive: (query: object) => ['archive', query] as const,
  exportJob: (id: string) => ['export', id] as const,
  exportCommand: (id: string) => ['export-command', id] as const,
  me: ['me'] as const,
  company: (companyId: string) => ['company', companyId] as const,
  members: (companyId: string) => ['company-members', companyId] as const,
  companiesForConfirmation: (query: object) => ['admin', 'companies', query] as const,
  requests: (query: object) => ['requests', query] as const,
  requestsAll: ['requests'] as const,
  invitation: (id: string) => ['invitation', id] as const,
  invitations: (requestId: string) => ['request', requestId, 'invitations'] as const,
  request: (requestId: string) => ['request', requestId] as const,
  history: (requestId: string, query: object) => ['request', requestId, 'history', query] as const,
  stagesQueue: (query: object) => ['stages', 'queue', query] as const,
  stagesMy: ['stages', 'my'] as const,
  stagesAll: ['stages'] as const,
  sla: (requestId: string) => ['request', requestId, 'sla'] as const,
  revisions: (requestId: string) => ['request', requestId, 'revisions'] as const,
  usersByRole: (role: string) => ['users', role] as const,
  route: (requestId: string) => ['request', requestId, 'route'] as const,
  rejectionReasons: (stageType: string) => ['dictionaries', 'rejection-reasons', stageType] as const,
  cancelReasons: ['dictionaries', 'cancel-reasons'] as const,
  cancellations: (requestId: string) => ['request', requestId, 'cancellations'] as const,
  notificationsAll: ['notifications'] as const,
  notifications: (query: object) => ['notifications', query] as const,
};

// Скачиваем только одноразовую ссылку этого задания через BFF. Не передаём JWT на произвольный URL.
export function exportPath(job: ExportJob): string | null {
  const path = job.downloadUrl;
  const match = path?.match(/^\/api\/v1\/exports\/([\w-]+)\/download\?token=[\w-]+$/);
  if (!path || !match || match[1] !== job.id) return null;
  return path.slice('/api/v1'.length);
}

export const archiveApi = {
  list: (query: ArchiveFilters & PageQuery, signal: AbortSignal) =>
    api.get<Page<RequestView>>('/archive/requests', { query: { ...query }, signal }),
  create: (body: ExportCommand) =>
    api.post<ExportJob>('/exports/requests', { body, idempotencyKey: newIdempotencyKey() }),
  status: (id: string, signal: AbortSignal) => api.get<ExportJob>(`/exports/${encodeURIComponent(id)}`, { signal }),
  download: (job: ExportJob) => {
    const path = exportPath(job);
    if (!path) throw new Error('Invalid downloadUrl');
    return downloadFile(path, job.format === 'CSV' ? 'text/csv' : 'application/pdf');
  },
};
