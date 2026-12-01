import http from 'k6/http';
import exec from 'k6/execution';
import { randomBytes } from 'k6/crypto';
function randomUUID() {
  const bytes = new Uint8Array(randomBytes(16));
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, x => x.toString(16).padStart(2, '0')).join('');
  return `${hex.slice(0,8)}-${hex.slice(8,12)}-${hex.slice(12,16)}-${hex.slice(16,20)}-${hex.slice(20)}`;
}

const fixture = JSON.parse(open(__ENV.TASK15_FIXTURE));
const warmup = Number(__ENV.TASK15_WARMUP);
const duration = Number(__ENV.TASK15_DURATION);
const mode = __ENV.TASK15_MODE;
export const options = {
  scenarios: { load: { executor: 'constant-vus', vus: Number(__ENV.TASK15_VUS),
    duration: `${warmup + duration}s`, gracefulStop: '40s' } },
  discardResponseBodies: false,
  systemTags: ['status', 'method', 'name', 'scenario', 'expected_response'],
  summaryTrendStats: ['avg', 'med', 'p(95)', 'max'],
};

function phase() {
  return Date.now() - exec.scenario.startTime < warmup * 1000 ? 'warmup' : 'measurement';
}
function active() { return Date.now() - exec.scenario.startTime < (warmup + duration) * 1000; }
function call(category, method, path, body = null, actor = 'owner', expected = 200) {
  const p = phase();
  const requestKey = method === 'GET' ? null : randomUUID();
  const headers = { Authorization: `Bearer ${fixture.tokens[actor]}`, 'Content-Type': 'application/json' };
  if (requestKey) headers['Idempotency-Key'] = requestKey;
  const started = Date.now();
  const reply = http.request(method, fixture.origin + '/api/v1' + path, body === null ? null : JSON.stringify(body),
    { headers, timeout: '40s', redirects: 0, tags: { name: category, phase: p } });
  let value = null, code = null;
  try { const json = reply.json(); value = json.data; code = json.code || null; } catch (_) { /* status still counted */ }
  console.log('TASK15_REQUEST ' + JSON.stringify({ phase: mode + '.' + p, category, method, path,
    status: reply.status, ok: reply.status === expected, ms: Date.now() - started,
    requestId: reply.headers['X-Request-Id'] || null, error_code: code,
    transport_error: reply.error_code || null, request_key: requestKey,
    started_utc: new Date(started).toISOString() }));
  return reply.status === expected ? value : null;
}

export default function () {
  if (!active()) return;
  const i = exec.scenario.iterationInTest;
  if (mode === 'read') {
    const aid = fixture.ids[i % fixture.ids.length];
    const routes = [
      ['read.mine', '/applications?page=1&pageSize=20', 'owner'],
      ['read.authorized', '/applications?view=authorized&page=1&pageSize=20', 'finance'],
      ['read.detail', '/applications/' + aid, 'owner'],
      ['read.workflow', '/applications/' + aid + '/workflow', 'owner'],
      ['read.tasks', '/tasks?pageSize=20', 'head'],
      ['read.handled', '/handled?pageSize=20', 'head'],
      ['read.notifications', '/notifications?pageSize=20', 'head'],
      ['read.sync', '/notification-sync', 'head'],
      ['read.statistics', '/statistics', 'owner'],
    ];
    const route = routes[i % routes.length];
    call(route[0], 'GET', route[1], null, route[2]);
    return;
  }
  const created = call('setup.create', 'POST', '/applications', { type: 'TRAVEL' }, 'owner', 201);
  if (!created || !active()) return;
  const aid = created.id;
  const saved = call('setup.save', 'PUT', `/applications/${aid}/draft`, {
    expectedVersion: created.rowVersion, title: 'Independent performance travel', remark: '', payload: fixture.travel,
  });
  if (!saved || !active()) return;
  const submitted = call(mode === 'submit' ? 'submit' : 'setup.submit', 'POST', `/applications/${aid}/submit`, { expectedVersion: saved.rowVersion });
  if (!submitted || mode !== 'approve') return;
  let version = submitted.rowVersion;
  for (let n = 0; n < submitted.nodes.length; n++) {
    if (!active()) return;
    const node = submitted.nodes[n];
    const actor = fixture.actors[node.approverId];
    const result = call(n === 0 ? 'approve.first' : 'approve.final', 'POST', `/tasks/${node.id}/approve`,
      { expectedVersion: version, opinion: 'Performance real HTTP approval' }, actor);
    if (!result) return;
    version = result.rowVersion;
  }
}
