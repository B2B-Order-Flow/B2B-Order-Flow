import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter, Trend, Rate } from 'k6/metrics';
import { runFlow } from './flow.js';

// Время этапов в секундах. Первая цифра — длительность, вторая — целевое число VU.
const profiles = {
  smoke: [[120, 5]],
  load: [
    [60, 50],
    [780, 50],
    [60, 5],
  ],
  stress: [
    [60, 50],
    [180, 50],
    [60, 100],
    [180, 100],
    [60, 150],
    [180, 150],
    [60, 200],
    [180, 200],
    [60, 300],
    [120, 300],
    [60, 5],
  ],
  spike: [
    [60, 10],
    [5, 200],
    [115, 200],
    [10, 10],
    [110, 10],
  ],
  soak: [
    [60, 50],
    [3480, 50],
    [60, 5],
  ],
};
const profile = __ENV.PROFILE;
const stages = profiles[profile];
if (!stages) throw Error('Unknown load profile');
const limits = {
  csv: 15000,
  login: 300,
  list: 400,
  queue: 400,
  action: 500,
  submit: 2000,
  archive: 1000,
  history: 500,
  full_card: 600,
};
const durations = {};
const thresholds = {
  http_req_failed: ['rate==0'],
  failed_iterations: ['count==0'],
  completed_flows: ['count>0'],
  exports_ok: ['count>0'],
  full_cards_ok: ['count>0'],
};
for (const [name, limit] of Object.entries(limits)) {
  durations[name] = new Trend(name + '_ms', true);
  thresholds[name + '_ms'] = ['p(95)<' + limit];
}
const errors = new Counter('failed_iterations');
const exportsOk = new Counter('exports_ok');
const cardsOk = new Counter('full_cards_ok');
const flows = new Counter('completed_flows');
const rateLimited = new Counter('rate_limited');
const serverErrors = new Counter('server_errors');
const base = 'http://nginx:8080/api/v1';
export const options = {
  scenarios: {
    mixed: {
      executor: 'ramping-vus',
      startVUs: profile === 'spike' ? 10 : 5,
      stages: stages.map(([seconds, target]) => ({ duration: seconds + 's', target })),
      gracefulRampDown: '45s',
      gracefulStop: '45s',
    },
  },
  thresholds,
  summaryTrendStats: ['count', 'avg', 'med', 'p(95)', 'p(99)', 'max'],
  // Идентификаторы заявок и URL не нужны для агрегации.
  systemTags: ['status', 'method', 'name', 'scenario', 'expected_response', 'error_code'],
};
const windows = stages.map(([seconds, target], i) => {
  const name = 'step_' + (i + 1) + '_to_' + target;
  return {
    end: stages.slice(0, i + 1).reduce((sum, stage) => sum + stage[0], 0) * 1000,
    duration: new Trend(name + '_ms', true),
    failed: new Rate(name + '_failed'),
  };
});
const sessions = {};
function pause() {
  sleep(1 + Math.random() * 3);
}
function requireValue(value, label) {
  if (!value) throw Error(label);
}
function call(token, method, path, body, operation, extraHeaders = {}) {
  const headers = { 'Content-Type': 'application/json', ...extraHeaders };
  if (token) headers.Authorization = 'Bearer ' + token;
  const response = http.request(method, base + path, body == null ? null : JSON.stringify(body), {
    headers,
    tags: { name: operation },
    timeout: '15s',
    redirects: 0,
  });
  const elapsed = exec.instance.currentTestRunDuration;
  const step = windows.find((w) => elapsed < w.end) || windows[windows.length - 1];
  step.failed.add(response.status < 200 || response.status >= 300);
  if (response.status >= 200 && response.status < 300) step.duration.add(response.timings.duration);
  if (response.status === 429) rateLimited.add(1);
  if (response.status >= 500) serverErrors.add(1);
  requireValue(response.status >= 200 && response.status < 300, operation + ' HTTP ' + response.status);
  if (operation === 'download') return response.body;
  if (durations[operation]) durations[operation].add(response.timings.duration);
  return response.status === 204 ? null : response.json();
}
function session(login) {
  if (!sessions[login]) {
    const data = call(null, 'POST', '/auth/login', { login, password: __ENV.DEMO_PASSWORD }, 'login');
    requireValue(data.accessToken, 'login');
    sessions[login] = data.accessToken;
  }
  return sessions[login];
}
function page(token, path, operation) {
  const result = call(token, 'GET', path, null, operation);
  requireValue(Array.isArray(result.content) && result.page, operation);
  return result.content;
}
function browseRequests() {
  const token = session('k6.user.' + __VU);
  const items = page(token, '/requests?page=0&size=20', 'list');
  requireValue(items.length > 0, 'request list empty');
  pause();
  if (Math.random() < 0.75) {
    const id = items[Math.floor(Math.random() * items.length)].id;
    const card = call(token, 'GET', '/requests/' + id, null, 'card');
    requireValue(card.id === id, 'client card');
    if (Math.random() < 0.35) {
      pause();
      page(token, '/requests/' + id + '/history?page=0&size=20', 'history');
    }
  } else {
    page(token, '/notifications?page=0&size=20', 'notifications');
  }
}
// Один руководитель запускает экспорт раз в две минуты. В окне ровно 10 000
// синтетических закрытий. Заявки текущего SC-01 в этот набор не входят.
let nextExport = 0;
function exportCsv(token) {
  const started = Date.now();
  nextExport = started + 120000;
  const job = call(
    token,
    'POST',
    '/exports/requests',
    {
      format: 'CSV',
      filters: { status: ['CLOSED'], closedFrom: '2026-02-01', closedTo: '2026-02-07', timezone: 'UTC' },
    },
    'export_start',
  );
  const path = '/exports/' + job.id;
  while (Date.now() - started < 30000) {
    sleep(0.5);
    const state = call(token, 'GET', path, null, 'export_poll');
    if (state.status === 'READY') {
      const prefix = '/api/v1' + path + '/download?token=';
      requireValue(state.downloadUrl && state.downloadUrl.startsWith(prefix), 'download link');
      const body = call(token, 'GET', state.downloadUrl.slice(7), null, 'download');
      const elapsed = Date.now() - started;
      const lines = body.trim().split(/\r?\n/);
      requireValue(lines.length === 10001 && lines[0].startsWith('number;status'), 'csv rows');
      const numbers = new Set(lines.slice(1).map((row) => row.split(';', 2).join(';')));
      for (let i = 1; i <= 10000; i++)
        requireValue(numbers.has('REQ-2026-' + String(i).padStart(6, '0') + ';CLOSED'), 'csv ids');
      durations.csv.add(elapsed);
      exportsOk.add(1);
      return;
    }
    requireValue(state.status !== 'FAILED', 'export failed');
  }
  throw Error('export timeout');
}
function operator(slot) {
  const token = session('k6.user.' + __VU);
  const head = slot <= 1;
  const role = head ? 'B2B_HEAD' : slot === 17 || slot === 18 ? 'TECH_SPECIALIST' : 'LAWYER';
  if (__VU === 2 && Date.now() >= nextExport) exportCsv(token);
  const queue = page(token, '/stages?queueRole=' + role + '&status=QUEUED&page=0&size=20', 'queue');
  pause();
  requireValue(queue.length > 0, 'role queue empty');
  if (head) {
    const archive = page(
      token,
      '/archive/requests?status=CLOSED&timezone=Asia%2FYekaterinburg&page=0&size=20',
      'archive',
    );
    requireValue(archive.length > 0, 'archive');
    pause();
    const id = archive[Math.floor(Math.random() * archive.length)].id;
    const path = '/requests/' + id;
    const start = Date.now();
    const card = call(token, 'GET', path, null, 'card');
    const route = call(token, 'GET', path + '/route', null, 'route');
    const sla = call(token, 'GET', path + '/sla', null, 'sla');
    requireValue(card.id === id && Array.isArray(route.stages) && Array.isArray(sla.timers), 'full card');
    durations.full_card.add(Date.now() - start);
    cardsOk.add(1);
    pause();
    page(token, path + '/history?page=0&size=20', 'history');
  } else {
    const tasks = page(token, '/stages/my?page=0&size=20', 'queue');
    requireValue(tasks.length > 0, 'assigned tasks empty');
    pause();
    page(token, '/notifications?page=0&size=20', 'notifications');
  }
}
let warned = false;
export default function () {
  if (__ITER === 0) {
    sleep(Math.random() * 2);
    exportsOk.add(0);
    cardsOk.add(0);
    errors.add(0);
    rateLimited.add(0);
    serverErrors.add(0);
    flows.add(0);
  }
  try {
    if (__VU === 1) {
      for (const login of ['a.sokolov', 'a.smirnova', 'p.orlov', 'a.lebedev', 'm.kovaleva']) {
        if (!sessions[login]) {
          session(login);
          sleep(0.2);
        }
      }
      runFlow(sessions, call, pause);
      flows.add(1);
    } else {
      const slot = (__VU - 1) % 20;
      // Клиенты и менеджеры открывают заявки в рамках своих прав доступа.
      if (slot >= 3 && slot <= 16) browseRequests();
      else operator(slot);
    }
  } catch (e) {
    errors.add(1);
    // В журнал попадают только известные метки операций, без URL и тела ответа.
    if (!warned) {
      const msg = String(e.message);
      console.warn(
        'VU ' +
          __VU +
          ': ' +
          (/^[a-z_ ]{1,32}( HTTP [0-9]+)?$/.test(msg)
            ? msg
            : msg.startsWith('SC-01 business check failed:')
              ? msg
              : 'scenario failed'),
      );
      warned = true;
    }
  }
  pause();
}
