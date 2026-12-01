export type FieldType =
  'SINGLE_LINE' | 'MULTI_LINE' | 'NUMBER' | 'DATE' | 'SELECT' | 'ATTACHMENT';
export interface Field {
  key: string;
  label: string;
  type: FieldType;
  required: boolean;
  minLength?: number;
  maxLength?: number;
  min?: string;
  max?: string;
  precision?: number;
  minDate?: string;
  maxDate?: string;
  options?: string[];
  minCount?: number;
  maxCount?: number;
  numericKind?: 'NUMBER' | 'MONEY';
}
export interface Node {
  key: string;
  name: string;
  kind: 'USER' | 'DEPARTMENT_HEAD';
  userId?: string;
}
export interface Condition {
  fieldKey: string;
  operator: 'EQ' | 'NE' | 'GT' | 'GE' | 'LT' | 'LE';
  value: string;
}
export interface Definition {
  schemaVersion: number;
  fields: Field[];
  nodes: Node[];
  rules: { fieldKey: string; conditions: Condition[] }[];
}
export interface Template {
  id: string;
  code: string;
  name: string;
  description: string;
  enabled: boolean;
  rowVersion: string;
  currentVersionId: string | null;
  departmentIds: string[];
  draftDefinition?: Definition;
}
export interface Binding {
  id?: string;
  bindingId?: string;
  fileId: string;
  fieldKey?: string;
  originalName?: string;
}
export interface Application {
  id: string;
  rowVersion: string;
  title: string;
  remark: string;
  status: string;
  applicationNo?: string;
  templateId?: string;
  templateVersionId: string;
  payload: { formValues: Record<string, string> };
  bindings: Binding[];
}
export function copyDraftBody(
  source: Pick<Application, 'id' | 'templateVersionId'>,
  targetVersionId: string,
  confirmTemplateChange: boolean,
) {
  if (targetVersionId !== source.templateVersionId && !confirmTemplateChange)
    throw new Error('改用新模板版本必须明确确认');
  return {
    type: 'CUSTOM' as const,
    sourceApplicationId: source.id,
    templateVersionId: targetVersionId,
    confirmTemplateChange,
  };
}
export function emptyDefinition(): Definition {
  return {
    schemaVersion: 1,
    fields: [],
    nodes: [
      { key: 'department', name: '部门审核', kind: 'DEPARTMENT_HEAD' },
      { key: 'review', name: '复核', kind: 'USER', userId: '' },
    ],
    rules: [],
  };
}
export function definitionErrors(d: Definition): string[] {
  const errors: string[] = [];
  if (d.schemaVersion !== 1) errors.push('不支持此结构版本');
  if (!d.fields.length) errors.push('至少配置一个字段');
  const keys = new Set<string>();
  for (const f of d.fields) {
    if (!/^[A-Za-z][A-Za-z0-9_]{0,63}$/.test(f.key) || keys.has(f.key))
      errors.push(`字段标识非法或重复：${f.key}`);
    keys.add(f.key);
    if (!f.label.trim()) errors.push('字段名称必填');
    if (
      f.type === 'SELECT' &&
      (!f.options?.length || new Set(f.options).size !== f.options.length)
    )
      errors.push(`${f.label}需配置不重复选项`);
  }
  if (d.nodes.length < 2) errors.push('至少两个顺序节点');
  for (const n of d.nodes)
    if (!n.name.trim() || (n.kind === 'USER' && !/^\d+$/.test(n.userId ?? '')))
      errors.push('节点名称和指定人员必填');
  for (const r of d.rules) {
    if (
      !keys.has(r.fieldKey) ||
      !r.conditions.length ||
      r.conditions.length > 8
    )
      errors.push('条件必填需有效目标与1—8项AND条件');
    for (const c of r.conditions) {
      const f = d.fields.find((x) => x.key === c.fieldKey);
      if (
        !f ||
        f.type === 'ATTACHMENT' ||
        (!['NUMBER', 'DATE'].includes(f.type) &&
          !['EQ', 'NE'].includes(c.operator))
      )
        errors.push('条件引用或运算符不合法');
    }
  }
  return errors;
}
export function compareDecimal(a: string, b: string): number {
  const parts = (v: string) => {
    const negative = v.startsWith('-');
    const [whole = '0', fraction = ''] = v.replace(/^-/, '').split('.');
    return {
      negative,
      whole: whole.replace(/^0+(?=\d)/, ''),
      fraction: fraction.replace(/0+$/, ''),
    };
  };
  const x = parts(a),
    y = parts(b);
  const xNegative = x.negative && (x.whole !== '0' || x.fraction !== '');
  const yNegative = y.negative && (y.whole !== '0' || y.fraction !== '');
  if (xNegative !== yNegative) return xNegative ? -1 : 1;
  const length = Math.max(x.fraction.length, y.fraction.length);
  const xf = x.fraction.padEnd(length, '0'),
    yf = y.fraction.padEnd(length, '0');
  const result =
    x.whole.length !== y.whole.length
      ? x.whole.length < y.whole.length
        ? -1
        : 1
      : x.whole !== y.whole
        ? x.whole < y.whole
          ? -1
          : 1
        : xf === yf
          ? 0
          : xf < yf
            ? -1
            : 1;
  return result === 0 ? 0 : xNegative ? -result : result;
}
export function validDate(value: string): boolean {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value)) return false;
  const date = new Date(value + 'T00:00:00Z');
  return (
    !Number.isNaN(date.getTime()) && date.toISOString().slice(0, 10) === value
  );
}
export function formValues(
  source: Record<string, string> = {},
): Record<string, string> {
  return Object.assign(Object.create(null) as Record<string, string>, source);
}
function fieldValue(values: Record<string, string>, key: string): string {
  return Object.prototype.hasOwnProperty.call(values, key)
    ? (values[key] ?? '')
    : '';
}
export function requiredField(
  field: Field,
  d: Definition,
  values: Record<string, string>,
): boolean {
  return (
    field.required ||
    d.rules.some(
      (r) =>
        r.fieldKey === field.key &&
        r.conditions.every((c) => {
          const value = fieldValue(values, c.fieldKey);
          if (value === '') return false;
          const source = d.fields.find((f) => f.key === c.fieldKey);
          if (!source || source.type === 'ATTACHMENT') return false;
          if (
            source.type === 'NUMBER' &&
            (!/^-?\d+(\.\d+)?$/.test(value) || !/^-?\d+(\.\d+)?$/.test(c.value))
          )
            return false;
          if (
            source.type === 'DATE' &&
            (!validDate(value) || !validDate(c.value))
          )
            return false;
          const result =
            source.type === 'NUMBER'
              ? compareDecimal(value, c.value)
              : value === c.value
                ? 0
                : value < c.value
                  ? -1
                  : 1;
          return c.operator === 'EQ'
            ? result === 0
            : c.operator === 'NE'
              ? result !== 0
              : c.operator === 'GT'
                ? result > 0
                : c.operator === 'GE'
                  ? result >= 0
                  : c.operator === 'LT'
                    ? result < 0
                    : result <= 0;
        }),
    )
  );
}
export function formErrors(
  d: Definition,
  values: Record<string, string>,
  bindings: Binding[],
  complete: boolean,
): string[] {
  const errors: string[] = [];
  if (d.schemaVersion !== 1) return ['不支持的结构版本，禁止提交'];
  for (const f of d.fields) {
    const v = fieldValue(values, f.key);
    const count = bindings.filter((b) => b.fieldKey === f.key).length;
    if (
      complete &&
      requiredField(f, d, values) &&
      (f.type === 'ATTACHMENT' ? !count : !v.trim())
    )
      errors.push(`${f.label}必填`);
    if (f.type === 'ATTACHMENT') {
      if (complete && count < (f.minCount ?? 0))
        errors.push(`${f.label}附件不足`);
      if (count > (f.maxCount ?? 20)) errors.push(`${f.label}附件过多`);
      continue;
    }
    if (!v) continue;
    if (
      (f.type === 'SINGLE_LINE' || f.type === 'MULTI_LINE') &&
      ((f.minLength !== undefined && [...v].length < f.minLength) ||
        [...v].length > (f.maxLength ?? 2000))
    )
      errors.push(`${f.label}文本长度不合法`);
    if (f.type === 'NUMBER') {
      if (
        !/^-?\d+(\.\d+)?$/.test(v) ||
        (v.split('.')[1]?.length ?? 0) >
          (f.precision ?? (f.numericKind === 'MONEY' ? 2 : 6)) ||
        (f.min !== undefined && compareDecimal(v, f.min) < 0) ||
        (f.max !== undefined && compareDecimal(v, f.max) > 0)
      )
        errors.push(`${f.label}数值、精度或范围不合法`);
    }
    if (
      f.type === 'DATE' &&
      (!validDate(v) ||
        (f.minDate && v < f.minDate) ||
        (f.maxDate && v > f.maxDate))
    )
      errors.push(`${f.label}日期不合法`);
    if (f.type === 'SELECT' && !f.options?.includes(v))
      errors.push(`${f.label}选项不合法`);
  }
  return errors;
}
export class VersionQueue {
  version: string;
  private tail: Promise<unknown> = Promise.resolve();
  private pending: (() => Promise<unknown>) | null = null;
  blocked = false;
  constructor(version: string) {
    this.version = version;
  }
  run<T extends { rowVersion?: string }>(
    operation: (version: string, key: string) => Promise<T>,
    key: string,
  ): Promise<T> {
    const result = this.tail.then(async () => {
      if (this.blocked || this.pending)
        throw new Error('请先解决冲突或重试未确认请求');
      const version = this.version;
      const execute = async () => {
        try {
          const data = await operation(version, key);
          if (data.rowVersion) this.version = data.rowVersion;
          this.pending = null;
          return data;
        } catch (error) {
          const status = (error as { status?: number }).status;
          if (status && status < 500) {
            this.pending = null;
            this.blocked = status === 409;
          }
          throw error;
        }
      };
      this.pending = execute;
      return execute();
    });
    this.tail = result.catch(() => undefined);
    return result;
  }
  async retry(): Promise<unknown> {
    if (!this.pending) throw new Error('没有待确认请求');
    return this.pending();
  }
  get unresolved() {
    return this.pending !== null;
  }
}
