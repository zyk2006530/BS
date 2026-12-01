import { describe, expect, it } from 'vitest';
import {
  copyDraftBody,
  compareDecimal,
  validDate,
  definitionErrors,
  emptyDefinition,
  formErrors,
  formValues,
  requiredField,
  VersionQueue,
  type Definition,
} from '../src/api/templates';
function definition(): Definition {
  return {
    schemaVersion: 1,
    fields: [
      { key: 'device', label: '设备', type: 'SINGLE_LINE', required: true },
      {
        key: 'amount',
        label: '数量',
        type: 'NUMBER',
        required: false,
        precision: 0,
        min: '1',
        max: '5',
      },
      { key: 'memo', label: '说明', type: 'MULTI_LINE', required: false },
      {
        key: 'photo',
        label: '凭证',
        type: 'ATTACHMENT',
        required: true,
        maxCount: 2,
      },
    ],
    nodes: [
      { key: 'first', name: '部门审批', kind: 'DEPARTMENT_HEAD' },
      {
        key: 'last',
        name: '管理员复核',
        kind: 'USER',
        userId: '9007199254740993',
      },
    ],
    rules: [
      {
        fieldKey: 'memo',
        conditions: [{ fieldKey: 'amount', operator: 'GT', value: '2' }],
      },
    ],
  };
}
describe('template validation', () => {
  it('requires confirmation to change copy version and never mutates the source', () => {
    const source = { id: '9007199254740993', templateVersionId: '7' };
    expect(copyDraftBody(source, '7', false)).toMatchObject({
      sourceApplicationId: source.id,
      templateVersionId: '7',
      confirmTemplateChange: false,
    });
    expect(() => copyDraftBody(source, '8', false)).toThrow('必须明确确认');
    expect(copyDraftBody(source, '8', true).confirmTemplateChange).toBe(true);
    expect(source.templateVersionId).toBe('7');
  });
  it('compares decimal strings without floating point loss and validates calendar dates', () => {
    expect(compareDecimal('9007199254740993', '9007199254740992')).toBe(1);
    expect(compareDecimal('-0.010', '-0.01')).toBe(0);
    expect(compareDecimal('0.00', '-0')).toBe(0);
    expect(validDate('2026-02-30')).toBe(false);
    expect(validDate('2024-02-29')).toBe(true);
  });
  it('supports configurable six field types and two ordered nodes', () => {
    const d = definition();
    d.fields.push(
      { key: 'day', label: '日期', type: 'DATE', required: false },
      {
        key: 'kind',
        label: '类型',
        type: 'SELECT',
        required: false,
        options: ['笔记本', '投影仪'],
      },
    );
    expect(definitionErrors(d)).toEqual([]);
    expect(d.nodes[1]?.userId).toBe('9007199254740993');
  });
  it('rejects duplicate keys, missing nodes and script-like keys', () => {
    const d = emptyDefinition();
    d.fields = [
      { key: '__proto__', label: '错误', type: 'SINGLE_LINE', required: true },
    ];
    d.nodes = [];
    expect(definitionErrors(d)).toContain('字段标识非法或重复：__proto__');
    expect(definitionErrors(d)).toContain('至少两个顺序节点');
  });
  it('evaluates bounded conditional required without treating empty as zero', () => {
    const d = definition();
    const memo = d.fields[2]!;
    expect(requiredField(memo, d, { amount: '' })).toBe(false);
    expect(requiredField(memo, d, { amount: '3' })).toBe(true);
    expect(requiredField(memo, d, { amount: 'bad' })).toBe(false);
  });
  it('allows incomplete drafts but validates precision and bound files', () => {
    const d = definition();
    expect(formErrors(d, {}, [], false)).toEqual([]);
    expect(formErrors(d, { amount: '1.2' }, [], false)).toContain(
      '数量数值、精度或范围不合法',
    );
    expect(formErrors(d, {}, [], true)).toContain('凭证必填');
    expect(
      formErrors(
        d,
        { device: '电脑', amount: '1' },
        [{ fileId: '1', fieldKey: 'photo' }],
        true,
      ),
    ).toEqual([]);
  });
  it.each(['constructor', 'toString', 'hasOwnProperty'])(
    'treats missing prototype-like field %s as empty',
    (key) => {
      const d = definition();
      d.fields = [
        { key, label: '可选文本', type: 'SINGLE_LINE', required: false },
      ];
      d.rules = [];
      expect(definitionErrors(d)).toEqual([]);
      expect(formErrors(d, {}, [], false)).toEqual([]);
      d.fields[0]!.required = true;
      expect(formErrors(d, {}, [], true)).toEqual(['可选文本必填']);
      expect(formErrors(d, { [key]: '用户输入' }, [], true)).toEqual([]);
    },
  );
  it('ignores inherited values when evaluating conditional required fields', () => {
    const d = definition();
    d.fields[1]!.key = 'constructor';
    d.fields[1]!.type = 'SINGLE_LINE';
    d.rules[0]!.conditions = [
      { fieldKey: 'constructor', operator: 'NE', value: '0' },
    ];
    expect(requiredField(d.fields[2]!, d, {})).toBe(false);
    expect(requiredField(d.fields[2]!, d, { constructor: '3' })).toBe(true);
  });
  it('creates prototype-free values for inputs and preserves explicit field values', () => {
    const values = formValues();
    expect(Object.getPrototypeOf(values)).toBe(null);
    expect(values['constructor']).toBeUndefined();
    values['constructor'] = '设备';
    expect(JSON.parse(JSON.stringify(values))).toEqual({ constructor: '设备' });
    const copy = formValues(values);
    expect(Object.getPrototypeOf(copy)).toBe(null);
    expect(copy['constructor']).toBe('设备');
    expect(copy['toString']).toBeUndefined();
  });
  it('rejects unsupported schema and attachment condition references', () => {
    const d = definition();
    d.schemaVersion = 2;
    expect(formErrors(d, {}, [], true)).toEqual(['不支持的结构版本，禁止提交']);
    d.rules[0]!.conditions[0]!.fieldKey = 'photo';
    expect(definitionErrors(d)).toContain('条件引用或运算符不合法');
  });
});
describe('serial version queue', () => {
  it('advances string versions for serial writes', async () => {
    const q = new VersionQueue('9007199254740993');
    const seen: string[] = [];
    await Promise.all([
      q.run(async (v) => {
        seen.push(v);
        return { rowVersion: '9007199254740994' };
      }, 'key-a'),
      q.run(async (v) => {
        seen.push(v);
        return { rowVersion: '9007199254740995' };
      }, 'key-b'),
    ]);
    expect(seen).toEqual(['9007199254740993', '9007199254740994']);
  });
  it('retains exact version/key after lost response and blocks further writes', async () => {
    const q = new VersionQueue('7');
    const seen: string[] = [];
    let fails = true;
    await expect(
      q.run(async (v, k) => {
        seen.push(v + ':' + k);
        if (fails) throw new Error('offline');
        return { rowVersion: '8' };
      }, 'same-key'),
    ).rejects.toThrow('offline');
    await expect(
      q.run(async () => ({ rowVersion: '9' }), 'other-key'),
    ).rejects.toThrow('请先解决冲突或重试未确认请求');
    fails = false;
    await q.retry();
    expect(seen).toEqual(['7:same-key', '7:same-key']);
    expect(q.version).toBe('8');
    expect(q.unresolved).toBe(false);
  });
  it('never automatically replays a 409 conflict', async () => {
    const q = new VersionQueue('1');
    await expect(
      q.run(async () => {
        throw Object.assign(new Error('conflict'), { status: 409 });
      }, 'key'),
    ).rejects.toThrow('conflict');
    expect(q.blocked).toBe(true);
    expect(q.unresolved).toBe(false);
    await expect(
      q.run(async () => ({ rowVersion: '2' }), 'new'),
    ).rejects.toThrow();
  });
});
