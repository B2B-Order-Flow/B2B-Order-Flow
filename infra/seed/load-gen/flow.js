// Один последовательный SC-01 на одного выделенного VU.
// Ожидаемые ключи tokens: a.sokolov, a.smirnova, p.orlov, a.lebedev, m.kovaleva.
export function runFlow(tokens, call, pause) {
  const required = ['a.sokolov', 'a.smirnova', 'p.orlov', 'a.lebedev', 'm.kovaleva'];
  for (const login of required) {
    if (!tokens || typeof tokens[login] !== 'string' || !tokens[login]) {
      throw new Error(`Missing token for role ${login}`);
    }
  }

  const client = tokens['a.sokolov'];
  const manager = tokens['a.smirnova'];
  const tech = tokens['p.orlov'];
  const engineer = tokens['a.lebedev'];
  const coordinator = tokens['m.kovaleva'];
  const ensure = (condition, label) => {
    if (!condition) throw new Error(`SC-01 business check failed: ${label}`);
  };
  const stageOf = (request, type) => {
    const stage =
      request.stages &&
      request.stages.find((item) => item.type === type && item.status !== 'CANCELLED' && item.status !== 'SUPERSEDED');
    ensure(stage, `stage ${type} exists`);
    return stage;
  };
  const card = (id) => call(coordinator, 'GET', `/requests/${id}`, null, 'card');
  const action = (token, path, body) => call(token, 'POST', path, body, 'action');

  const desiredDate = new Date(Date.now() + 30 * 86400000).toISOString().slice(0, 10);
  const key = 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const n = Math.floor(Math.random() * 16);
    return (c === 'x' ? n : (n & 3) | 8).toString(16);
  });
  let req = call(
    client,
    'POST',
    '/requests',
    {
      address: 'г. Екатеринбург, ул. Ленина, 1',
      requestedSpeedMbps: 100,
      desiredDate,
      contactName: 'Соколов А. В.',
      contactPhone: '+79990000001',
      contractPreference: 'OFFER',
    },
    'create',
    { 'Idempotency-Key': key },
  );
  ensure(req && req.id && req.status === 'DRAFT', 'created draft');

  pause();
  req = call(client, 'POST', `/requests/${req.id}/submit`, { version: req.version }, 'submit');
  ensure(req.status === 'WITH_MANAGER' && req.integrationError !== true, 'submitted to manager');
  let current = card(req.id);
  ensure(current.managerId, 'manager visible to coordinator');

  pause();
  req = action(manager, `/requests/${req.id}/commercial-terms`, {
    tariffType: 'STANDARD',
    contractType: 'OFFER',
    version: req.version,
  });
  ensure(req.status === 'TECH_CHECK' && stageOf(req, 'TECH_CHECK').status === 'QUEUED', 'tech check queued');
  const types = (req.stages || []).map((stage) => stage.type);
  for (const forbidden of ['LEGAL_APPROVAL', 'FINANCE_APPROVAL', 'PROCUREMENT_APPROVAL', 'MGMT_APPROVAL']) {
    ensure(!types.includes(forbidden), `no ${forbidden} stage for standard offer`);
  }

  pause();
  let stage = stageOf(card(req.id), 'TECH_CHECK');
  let taken = action(tech, `/stages/${stage.id}/claim`, { version: stage.version });
  action(tech, `/stages/${stage.id}/tech-result`, { result: 'AVAILABLE', version: taken.version });
  req = card(req.id);
  ensure(req.status === 'CONTRACT_SIGNING' && stageOf(req, 'CONTRACT_SIGNING'), 'TV available, contract signing');

  pause();
  req = action(client, `/requests/${req.id}/contract/accept-offer`, { version: req.version });
  ensure(req.status === 'IN_EXECUTION' && req.commitmentLevel === 1, 'offer accepted');
  ensure(stageOf(card(req.id), 'INSTALLATION').status === 'QUEUED', 'installation queued');

  pause();
  stage = stageOf(card(req.id), 'INSTALLATION');
  taken = action(engineer, `/stages/${stage.id}/claim`, { version: stage.version });
  ensure(card(req.id).commitmentLevel === 2, 'work started, commitment level two');
  action(engineer, `/stages/${stage.id}/complete`, { version: taken.version });
  ensure(stageOf(card(req.id), 'ACTIVATION').status === 'QUEUED', 'activation queued');

  pause();
  stage = stageOf(card(req.id), 'ACTIVATION');
  taken = action(engineer, `/stages/${stage.id}/claim`, { version: stage.version });
  action(engineer, `/stages/${stage.id}/activate`, { version: taken.version });
  req = card(req.id);
  ensure(req.status === 'ACTIVATED' && req.commitmentLevel === 3, 'service activated');
  stageOf(req, 'CLOSING');

  pause();
  req = action(manager, `/requests/${req.id}/act/sent`, { version: req.version });
  const sla = call(manager, 'GET', `/requests/${req.id}/sla`, null, 'sla');
  ensure(sla && Array.isArray(sla.timers) && sla.timers.length > 0, 'SLA timers available');
  req = action(manager, `/requests/${req.id}/act/signed`, { version: req.version });
  ensure(req.status === 'CLOSED' && req.closedAt, 'request closed');

  const history = call(manager, 'GET', `/requests/${req.id}/history?page=0&size=100`, null, 'history');
  const actions = ((history && history.content) || []).map((entry) => entry.action);
  for (const expected of ['STAGE_ACTIVATED', 'REQUEST_ACT_SENT', 'REQUEST_ACT_SIGNED']) {
    ensure(actions.includes(expected), `history contains ${expected}`);
  }
  const notifications = call(client, 'GET', '/notifications?page=0&size=100', null, 'notifications');
  const events = ((notifications && notifications.content) || [])
    .filter((entry) => entry.requestId === req.id)
    .map((entry) => entry.eventType);
  for (const expected of ['CONTRACT_READY', 'SERVICE_ACTIVATED', 'ACT_SENT', 'REQUEST_CLOSED']) {
    ensure(events.includes(expected), `notification ${expected}`);
  }
  return req;
}
