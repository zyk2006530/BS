import test from 'node:test';
import assert from 'node:assert/strict';
import {
  copyDraftBody,
  VersionQueue,
  formErrors,
  formValues,
  requiredField,
  compareDecimal,
  validDate,
  type Definition,
} from '../src/api/templates.ts';
test('copy version change requires explicit confirmation without mutating source', () => {
  const source = { id: '9007199254740993', templateVersionId: '7' };
  assert.equal(copyDraftBody(source, '7', false).confirmTemplateChange, false);
  assert.throws(() => copyDraftBody(source, '8', false), /必须明确确认/);
  assert.equal(copyDraftBody(source, '8', true).templateVersionId, '8');
  assert.equal(source.templateVersionId, '7');
});
const definition: Definition = {
  schemaVersion: 1,
  fields: [
    { key: 'device', label: '设备', type: 'SINGLE_LINE', required: true },
    {
      key: 'amount',
      label: '金额',
      type: 'NUMBER',
      numericKind: 'MONEY',
      required: false,
    },
    { key: 'memo', label: '说明', type: 'MULTI_LINE', required: false },
  ],
  nodes: [
    { key: 'one', name: '主管', kind: 'DEPARTMENT_HEAD' },
    { key: 'two', name: '复核', kind: 'USER', userId: '9007199254740993' },
  ],
  rules: [
    {
      fieldKey: 'memo',
      conditions: [{ fieldKey: 'amount', operator: 'GT', value: '100.00' }],
    },
  ],
};
test('dynamic draft accepts missing required values; submit enforces required', () => {
  assert.deepEqual(formErrors(definition, {}, [], false), []);
  assert.deepEqual(formErrors(definition, {}, [], true), ['设备必填']);
});
test('conditional required handles empty, exact decimals and money precision', () => {
  assert.equal(
    requiredField(definition.fields[2]!, definition, { amount: '' }),
    false,
  );
  assert.equal(
    requiredField(definition.fields[2]!, definition, { amount: '100.01' }),
    true,
  );
  assert.ok(
    formErrors(definition, { amount: '1.234' }, [], false).includes(
      '金额数值、精度或范围不合法',
    ),
  );
  assert.equal(compareDecimal('9007199254740993', '9007199254740992'), 1);
  assert.equal(compareDecimal('-0.010', '-0.01'), 0);
  assert.equal(validDate('2026-02-30'), false);
  assert.equal(validDate('2024-02-29'), true);
});
for (const key of ['constructor', 'toString', 'hasOwnProperty']) {
  test(`missing prototype-like field ${key} is empty, not inherited`, () => {
    const d: Definition = {
      ...definition,
      fields: [
        { key, label: '可选文本', type: 'SINGLE_LINE', required: false },
      ],
      rules: [],
    };
    assert.deepEqual(formErrors(d, {}, [], false), []);
    d.fields[0]!.required = true;
    assert.deepEqual(formErrors(d, {}, [], true), ['可选文本必填']);
    assert.deepEqual(formErrors(d, { [key]: '用户输入' }, [], true), []);
  });
}
test('conditional rules ignore inherited prototype values', () => {
  const d: Definition = {
    ...definition,
    fields: [
      {
        key: 'constructor',
        label: '条件',
        type: 'SINGLE_LINE',
        required: false,
      },
      { key: 'memo', label: '说明', type: 'MULTI_LINE', required: false },
    ],
    rules: [
      {
        fieldKey: 'memo',
        conditions: [{ fieldKey: 'constructor', operator: 'NE', value: '0' }],
      },
    ],
  };
  assert.equal(requiredField(d.fields[1]!, d, {}), false);
  assert.equal(requiredField(d.fields[1]!, d, { constructor: '3' }), true);
});
test('input values use a prototype-free dictionary and retain explicit field values', () => {
  const values = formValues();
  assert.equal(Object.getPrototypeOf(values), null);
  assert.equal(values['constructor'], undefined);
  values['constructor'] = '设备';
  assert.deepEqual(JSON.parse(JSON.stringify(values)), { constructor: '设备' });
  const copy = formValues(values);
  assert.equal(Object.getPrototypeOf(copy), null);
  assert.equal(copy['constructor'], '设备');
  assert.equal(copy['toString'], undefined);
});
test('all writes serialize string versions and retry exact immutable key after offline', async () => {
  const queue = new VersionQueue('7');
  const seen: string[] = [];
  let offline = true;
  await assert.rejects(
    queue.run(async (v, k) => {
      seen.push(v + ':' + k);
      if (offline) throw new Error('offline');
      return { rowVersion: '8' };
    }, 'original'),
  );
  await assert.rejects(queue.run(async () => ({ rowVersion: '9' }), 'new'));
  offline = false;
  await queue.retry();
  assert.deepEqual(seen, ['7:original', '7:original']);
  assert.equal(queue.version, '8');
});
test('409 never auto retries while confirmed validation errors allow editing', async () => {
  const queue = new VersionQueue('1');
  await assert.rejects(
    queue.run(async () => {
      throw { status: 422 };
    }, 'a'),
  );
  assert.equal(queue.blocked, false);
  await queue.run(async () => ({ rowVersion: '2' }), 'b');
  await assert.rejects(
    queue.run(async () => {
      throw { status: 409 };
    }, 'c'),
  );
  assert.equal(queue.blocked, true);
  assert.equal(queue.unresolved, false);
});
