import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import type { AuditEntry, RequestView, Role, StageView, UserView } from './api/types';
import { currentReturns } from './lib/rework';
import { sessionStore } from './session/storage';
import { texts } from './texts/ru';
import { jsonResponse, mockApi, renderApp } from './test/utils';

// Отклонения от основного пути: проблема на объекте и повторная ТВ (T15), претензия (T17), изменение условий (T12).

const t = texts.exceptions;

const person = (id: string, roles: Role[]): UserView => ({
  id,
  login: id,
  fullName: 'Игорь Ким',
  email: `${id}@example.test`,
  operatorRoles: roles as UserView['operatorRoles'],
});
const engineer = person('u-kim', ['ENGINEER']);
const manager = person('u-manager', ['SALES_MANAGER']);
const tech = person('u-orlov', ['TECH_SPECIALIST']);
const client: UserView = {
  ...person('u-client', []),
  companyRoles: ['CLIENT_OWNER'],
  companies: [{ id: 'c-1', name: 'ООО «Логистик Плюс»', status: 'ACTIVE' }],
};

const stage = (patch: Partial<StageView> = {}): StageView => ({
  id: 's-1',
  requestId: 'r-1',
  type: 'INSTALLATION',
  status: 'IN_PROGRESS',
  queueRole: 'ENGINEER',
  assigneeId: 'u-kim',
  version: 2,
  createdAt: '2026-11-26T09:00:00Z',
  ...patch,
});
const remediation = (patch: Partial<StageView> = {}) => stage({ id: 's-r', type: 'REMEDIATION', ...patch });

const request = (patch: Partial<RequestView> = {}): RequestView => ({
  id: 'r-1',
  number: 'REQ-2026-000170',
  companyId: 'c-1',
  status: 'IN_EXECUTION',
  commitmentLevel: 2,
  version: 8,
  managerId: 'u-manager',
  createdAt: '2026-11-20T09:00:00Z',
  address: 'склад, ул. Складская, д. 5',
  stages: [stage()],
  ...patch,
});
const activated = (patch: Partial<RequestView> = {}) =>
  request({ status: 'ACTIVATED', commitmentLevel: 3, activatedAt: '2026-11-28T09:00:00Z', stages: [], ...patch });

const page = <T,>(content: T[]) => ({
  content,
  page: { number: 0, size: 20, totalElements: content.length, totalPages: 1 },
});

function open(role: Role, user: UserView, view: RequestView, extra: Parameters<typeof mockApi>[0] = {}) {
  sessionStore.setToken('jwt', 28800);
  sessionStore.setActiveRole(role);
  const fetchMock = mockApi({
    'GET /me': () => jsonResponse(200, user),
    'GET /requests/r-1': () => jsonResponse(200, view),
    'GET /requests/r-1/history': () => jsonResponse(200, page([])),
    'GET /requests/r-1/sla': () => jsonResponse(200, { requestId: 'r-1', timers: [], pauses: [] }),
    'GET /dictionaries/rejection-reasons': () => jsonResponse(200, { name: 'rejection-reasons', items: [] }),
    ...extra,
  });
  renderApp('/requests/r-1');
  return fetchMock;
}

const bodies = (fetchMock: ReturnType<typeof mockApi>, suffix: string) =>
  fetchMock.mock.calls
    .filter(([url, init]) => String(url).endsWith(suffix) && init?.method === 'POST')
    .map(([, init]) => JSON.parse(String(init!.body)));

describe('Проблема на объекте (T15)', () => {
  it('инженер выбирает вид проблемы и описывает её', async () => {
    const fetchMock = open('ENGINEER', engineer, request(), {
      'POST /stages/s-1/problem': () => jsonResponse(200, stage({ version: 3 })),
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-problem'));
    await user.click(screen.getByTestId('action-problem-confirm'));
    expect(screen.getByText(t.chooseProblem)).toBeInTheDocument();
    expect(screen.getByText(texts.common.required)).toBeInTheDocument();

    await user.click(screen.getByTestId('problem-option-CONNECTION_IMPOSSIBLE'));
    await user.type(screen.getByTestId('problem-comment'), 'Нет прохода в кабельный канал');
    await user.click(screen.getByTestId('action-problem-confirm'));
    expect(await screen.findByText(t.problemDone.CONNECTION_IMPOSSIBLE)).toBeInTheDocument();
    expect(bodies(fetchMock, '/problem')).toEqual([
      { problem: 'CONNECTION_IMPOSSIBLE', comment: 'Нет прохода в кабельный канал', version: 2 },
    ]);
  });

  it.each([
    ['чужой этап', request({ stages: [stage({ assigneeId: 'u-other' })] })],
    ['этап в очереди', request({ stages: [stage({ status: 'QUEUED', assigneeId: undefined })] })],
    ['заявка на повторной ТВ', request({ status: 'TECH_CHECK' })],
  ])('%s — кнопки нет', async (_name, view) => {
    open('ENGINEER', engineer, view);
    expect(await screen.findByTestId('request-card-title')).toBeInTheDocument();
    expect(screen.queryByTestId('action-problem')).not.toBeInTheDocument();
  });

  it('повторная ТВ «Нет»: окно не обещает отклонения заявки', async () => {
    const recheck = stage({ id: 's-t', type: 'RECHECK_TECH', queueRole: 'TECH_SPECIALIST', assigneeId: 'u-orlov' });
    const fetchMock = open('TECH_SPECIALIST', tech, request({ status: 'TECH_CHECK', stages: [recheck] }), {
      'POST /stages/s-t/tech-result': () => jsonResponse(200, { ...recheck, status: 'DONE' }),
    });
    const user = userEvent.setup();
    expect(await screen.findByText(texts.techResult.recheckTitle)).toBeInTheDocument();
    await user.click(screen.getByTestId('tech-result-option-NONE'));
    await user.selectOptions(screen.getByTestId('tech-reason'), 'OTHER');
    await user.type(screen.getByTestId('tech-comment'), 'Канал заполнен');
    await user.click(screen.getByTestId('action-tech-result'));
    expect(screen.getByRole('dialog')).toHaveTextContent(texts.techResult.recheckNoneConfirmText);
    expect(screen.queryByText(texts.techResult.noneConfirmText)).not.toBeInTheDocument();
    await user.click(screen.getByTestId('action-tech-result-confirm'));
    await waitFor(() => expect(bodies(fetchMock, '/tech-result')).toHaveLength(1));
  });

  it('после «Нет» менеджер видит, что нужен запрос на отмену', async () => {
    const recheck = stage({ type: 'RECHECK_TECH', status: 'DONE' });
    open('SALES_MANAGER', manager, request({ status: 'TECH_CHECK', techResult: 'NONE', stages: [recheck] }));
    expect(await screen.findByTestId('request-card-workflow-notice')).toHaveTextContent(t.recheckFailedNotice);
    expect(screen.getByTestId('action-cancel')).toHaveTextContent(texts.cancellation.requestAction);
  });
});

describe('Претензия до приёмки (T17)', () => {
  it('клиент описывает претензию', async () => {
    const fetchMock = open('CLIENT_OWNER', client, activated(), {
      'POST /requests/r-1/defect-claim': () =>
        jsonResponse(200, activated({ version: 9, stages: [remediation({ status: 'QUEUED' })] })),
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-defect-claim'));
    await user.click(screen.getByTestId('action-defect-claim-confirm'));
    expect(screen.getByText(texts.common.required)).toBeInTheDocument();
    await user.type(screen.getByTestId('defect-reason'), 'Скорость ниже договорной');
    await user.click(screen.getByTestId('action-defect-claim-confirm'));
    expect(await screen.findByText(t.claimDone)).toBeInTheDocument();
    expect(bodies(fetchMock, '/defect-claim')).toEqual([{ reason: 'Скорость ниже договорной', version: 8 }]);
  });

  it('пока замечания устраняют, вторую претензию подать нельзя', async () => {
    open('CLIENT_OWNER', client, activated({ stages: [remediation({ assigneeId: undefined })] }));
    expect(await screen.findByTestId('request-card-workflow-notice')).toHaveTextContent(t.claimClientNotice);
    expect(screen.queryByTestId('action-defect-claim')).not.toBeInTheDocument();
  });

  it('инженер берёт и завершает устранение замечаний', async () => {
    let current = remediation({ status: 'QUEUED', assigneeId: undefined, version: 0 });
    const fetchMock = open('ENGINEER', engineer, activated(), {
      'GET /requests/r-1': () => jsonResponse(200, activated({ stages: [current] })),
      'POST /stages/s-r/claim': () => {
        current = remediation({ version: 1 });
        return jsonResponse(200, current);
      },
      'POST /stages/s-r/complete': () => jsonResponse(200, { ...current, status: 'DONE' }),
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-claim'));
    const done = await screen.findByTestId('action-complete');
    expect(done).toHaveTextContent(texts.workflow.remediationDone);
    expect(screen.queryByTestId('action-problem')).not.toBeInTheDocument();
    await user.click(done);
    await waitFor(() => expect(bodies(fetchMock, '/complete')).toEqual([{ version: 1 }]));
  });

  it('менеджер: пока замечания устраняют, кнопок акта нет', async () => {
    open('SALES_MANAGER', manager, activated({ actSentAt: '2026-11-28T10:00:00Z', stages: [remediation()] }));
    expect(await screen.findByTestId('request-card-workflow-notice')).toHaveTextContent(t.claimManagerNotice);
    for (const id of ['action-act-sent', 'action-act-signed', 'action-close-by-default']) {
      expect(screen.queryByTestId(id)).not.toBeInTheDocument();
    }
  });

  it('менеджер: после устранения замечаний нужен новый акт', async () => {
    const done = remediation({ status: 'DONE', finishedAt: '2026-11-29T10:00:00Z' });
    open('SALES_MANAGER', manager, activated({ actSentAt: '2026-11-28T10:00:00Z', stages: [done] }));
    expect(await screen.findByTestId('action-act-sent')).toBeInTheDocument();
    expect(screen.getByTestId('request-card-workflow-notice')).toHaveTextContent(t.resendActNotice);
    expect(screen.queryByTestId('action-act-signed')).not.toBeInTheDocument();
  });

  it('новый акт отправлен — снова доступна подпись', async () => {
    const done = remediation({ status: 'DONE', finishedAt: '2026-11-29T10:00:00Z' });
    open('SALES_MANAGER', manager, activated({ actSentAt: '2026-11-29T11:00:00Z', stages: [done] }));
    expect(await screen.findByTestId('action-act-signed')).toBeInTheDocument();
    expect(screen.queryByTestId('action-act-sent')).not.toBeInTheDocument();
  });
});

describe('Изменение условий договора (T12)', () => {
  it.each(['OFFER', 'STANDARD'] as const)('менеджер фиксирует просьбу клиента, договор %s', async (contractType) => {
    const view = request({
      status: 'CONTRACT_SIGNING',
      commitmentLevel: 0,
      selectedOfferId: 'o-1',
      offers: [{ id: 'o-1', status: 'SELECTED', tariffType: 'STANDARD', contractType, speedMbps: 100 }],
      stages: [],
    });
    const fetchMock = open('SALES_MANAGER', manager, view, {
      'POST /requests/r-1/contract/change-request': () => jsonResponse(200, { ...view, status: 'REWORK', version: 9 }),
    });
    const user = userEvent.setup();
    await user.click(await screen.findByTestId('action-contract-change'));
    await user.type(screen.getByTestId('contract-change-comment'), 'Скорость 200 Мбит/с');
    await user.click(screen.getByTestId('action-contract-change-confirm'));
    expect(await screen.findByText(t.changeDone)).toBeInTheDocument();
    expect(bodies(fetchMock, '/change-request')).toEqual([{ comment: 'Скорость 200 Мбит/с', version: 8 }]);
  });

  it('чужому менеджеру кнопка не видна', async () => {
    open('SALES_MANAGER', person('u-other', ['SALES_MANAGER']), request({ status: 'CONTRACT_SIGNING', stages: [] }));
    expect(await screen.findByTestId('request-card-title')).toBeInTheDocument();
    expect(screen.queryByTestId('action-contract-change')).not.toBeInTheDocument();
  });
});

describe('Замечания возврата и отмена', () => {
  const entry = (minute: number, patch: Partial<AuditEntry>): AuditEntry => ({
    id: `h-${minute}`,
    createdAt: `2026-11-26T10:${String(minute).padStart(2, '0')}:00Z`,
    action: 'REQUEST_STATUS_CHANGED',
    ...patch,
  });

  it('просьба изменить условия показывается как замечание', () => {
    const change = entry(1, {
      action: 'REQUEST_CONTRACT_CHANGE_REQUESTED',
      fromStatus: 'CONTRACT_SIGNING',
      toStatus: 'REWORK',
      comment: 'Скорость 200 Мбит/с',
    });
    const status = entry(2, { fromStatus: 'CONTRACT_SIGNING', toStatus: 'REWORK' });
    expect(currentReturns([change, status]).map((e) => e.comment)).toEqual(['Скорость 200 Мбит/с']);
  });

  it('запрос на отмену и его отзыв не стирают замечания и не добавляют свои комментарии', () => {
    const entries = [
      entry(1, { action: 'STAGE_RETURNED', fromStatus: 'TECH_CHECK', toStatus: 'REWORK', comment: 'Уточните адрес' }),
      entry(2, { action: 'CANCELLATION_REQUESTED', fromStatus: 'REWORK', toStatus: 'CANCEL_REQUESTED' }),
      entry(3, { action: 'CANCELLATION_COSTS_RETURNED', comment: 'Нет актов' }),
      entry(4, { action: 'CANCELLATION_REJECTED', comment: 'Нужен канал' }),
      entry(5, { fromStatus: 'CANCEL_REQUESTED', toStatus: 'REWORK', comment: 'Отозвано' }),
    ];
    expect(currentReturns(entries).map((e) => e.comment)).toEqual(['Уточните адрес']);
  });
});
