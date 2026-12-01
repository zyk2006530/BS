import test from 'node:test';
import assert from 'node:assert/strict';
import {
  ApiError,
  normalizeFieldErrors,
  responseData,
  settleResponse,
  type request,
} from '../src/api/client.ts';
import {
  DraftWrites,
  mergeChoices,
  applyMerge,
  initialPayload,
  rowExists,
  type WriteIntent,
  type BusinessApplication,
} from '../src/api/business.ts';

test('native fixed writes serialize string versions and immutable retry survives restart', async () => {
  const seen: { body: unknown; key?: string }[] = [];
  let durable: WriteIntent | null = null;
  let fail = true;
  const transport = (async (_path, _method, body, key) => {
    seen.push({ body, key });
    if (fail) throw new ApiError(503, 'temporary');
    return { rowVersion: '9007199254740994' };
  }) as typeof request;
  const q = new DraftWrites(
    '9007199254740993',
    (i) => {
      durable = i;
    },
    null,
    transport,
  );
  const source = { title: 'before' };
  await assert.rejects(
    q.run('/applications/1/draft', 'PUT', source),
    /temporary/,
  );
  source.title = 'after';
  assert.equal(q.ready, false);
  const recovered = new DraftWrites(
    '9007199254740993',
    () => undefined,
    durable,
    transport,
  );
  fail = false;
  await recovered.retry();
  assert.deepEqual(seen[0], seen[1]);
  assert.equal((seen[1]!.body as Record<string, string>).title, 'before');
  assert.equal(
    (seen[1]!.body as Record<string, string>).expectedVersion,
    '9007199254740993',
  );
  assert.equal(recovered.version, '9007199254740994');
  assert.equal(recovered.ready, true);
});
test('native same-application queue reads version at execution and stops at 409', async () => {
  const versions: string[] = [];
  let conflict = false;
  const transport = (async (_p, _m, body) => {
    versions.push((body as Record<string, string>).expectedVersion!);
    if (conflict) throw new ApiError(409, 'conflict');
    return { rowVersion: String(BigInt(versions.at(-1)!) + 1n) };
  }) as typeof request;
  const q = new DraftWrites(
    '9007199254740993',
    () => undefined,
    null,
    transport,
  );
  await Promise.all([
    q.run('/save', 'PUT', {}),
    q.run('/bind', 'POST', {}),
    q.run('/unbind', 'DELETE', {}),
  ]);
  assert.deepEqual(versions, [
    '9007199254740993',
    '9007199254740994',
    '9007199254740995',
  ]);
  conflict = true;
  await assert.rejects(q.run('/save', 'PUT', {}), /conflict/);
  assert.equal(q.blocked, true);
  assert.equal(q.pending, null);
  await assert.rejects(q.run('/next', 'PUT', {}), /先恢复/);
  assert.equal(versions.length, 4);
});
test('native late upload checks row ownership at execution and never binds deleted target', async () => {
  let calls = 0,
    exists = true;
  const q = new DraftWrites('1', () => undefined, null, (async () => {
    calls++;
    return { rowVersion: '2' };
  }) as typeof request);
  const write = q.run('/bind', 'POST', {}, true, () => exists);
  exists = false;
  await assert.rejects(write, /目标行已删除/);
  assert.equal(calls, 0);
  assert.equal(q.ready, true);
});
test('native restore requires field decisions and retains server-only row and attachment', () => {
  const server = {
    id: '1',
    type: 'PURCHASE',
    status: 'DRAFT',
    rowVersion: '4',
    title: 'server',
    remark: '',
    payload: {
      items: [
        { clientKey: 'local', name: 'server' },
        { clientKey: 'remote', name: 'remote' },
      ],
    },
    bindings: [{ id: '8', fileId: '9', purpose: 'GENERAL' }],
    allowedActions: [],
  } as BusinessApplication;
  const choices = mergeChoices(
    {
      title: 'local',
      remark: '',
      payload: { items: [{ clientKey: 'local', name: 'edited' }] },
    },
    server,
  );
  assert.throws(() => applyMerge(choices), /明确选择/);
  for (const choice of choices) if (!choice.choice) choice.choice = 'local';
  const merged = applyMerge(choices);
  assert.equal(merged.title, 'local');
  assert.equal(rowExists(merged.payload, 'remote'), true);
  assert.equal(rowExists(merged.payload, 'deleted'), false);
  assert.deepEqual(server.bindings, [
    { id: '8', fileId: '9', purpose: 'GENERAL' },
  ]);
  assert.equal(
    (merged.payload.items as { clientKey: string; name: string }[]).find(
      (r) => r.clientKey === 'local',
    )?.name,
    'edited',
  );
});
test('native error envelopes accept empty maps, populated maps, lists and malformed values', async () => {
  assert.deepEqual(normalizeFieldErrors({}), []);
  assert.deepEqual(normalizeFieldErrors({ 'payload.items.0.amount': '必填' }), [
    { path: 'payload.items.0.amount', message: '必填' },
  ]);
  assert.deepEqual(
    normalizeFieldErrors([
      { path: 'title', message: '必填' },
      null,
      { path: 1, message: 'wrong' },
    ]),
    [{ path: 'title', message: '必填' }],
  );
  for (const value of [undefined, null, 'bad', 42])
    assert.deepEqual(normalizeFieldErrors(value), []);
  assert.throws(
    () =>
      responseData(400, {
        message: '校验失败',
        fieldErrors: { title: '必填' },
      }),
    /title: 必填/,
  );
  const queue = new DraftWrites(
    '1',
    () => undefined,
    null,
    (async () =>
      new Promise((resolve, reject) =>
        settleResponse(
          409,
          { message: '版本冲突', fieldErrors: {} },
          resolve,
          reject,
        ),
      )) as typeof request,
  );
  await assert.rejects(
    queue.run('/draft', 'PUT', {}),
    (error: unknown) =>
      error instanceof ApiError &&
      error.status === 409 &&
      error.message === '版本冲突',
  );
  assert.equal(queue.active, 0);
  assert.equal(queue.pending, null);
  assert.equal(queue.blocked, true);
});

test('native fixed payloads preserve strings and stable row keys', () => {
  const p = initialPayload('PURCHASE'),
    e = initialPayload('REIMBURSEMENT');
  assert.equal(p.freightAmount, '0.00');
  assert.equal(
    typeof (p.items as Record<string, unknown>[])[0]!.clientKey,
    'string',
  );
  assert.equal((e.items as Record<string, unknown>[])[0]!.noReceipt, false);
});
