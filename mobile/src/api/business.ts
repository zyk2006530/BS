import { ApiError, request, requestKey } from './client.ts';

export type Scalar = string | boolean;
export type Row = Record<string, Scalar>;
export interface Payload {
  [key: string]: Scalar | Row[];
}
export interface Binding {
  id: string;
  fileId: string;
  purpose: string;
  draftTargetKey?: string;
  receiptNumber?: string;
  originalName?: string;
}
export interface BusinessApplication {
  id: string;
  type: string;
  status: string;
  rowVersion: string;
  title: string;
  remark: string;
  applicationNo?: string;
  payload: Payload;
  bindings: Binding[];
  allowedActions: string[];
  currentNode?: { id: string; name: string; approverId: string };
  nodes?: unknown[];
  history?: unknown[];
  formSnapshot?: unknown;
  receiptWarnings?: ReceiptWarnings;
}
export interface ReceiptWarnings {
  hasWarning: boolean;
  message: string;
  matches: { applicationId: string; applicationNo: string }[];
  anonymousWarning: boolean;
}
export interface WriteIntent {
  path: string;
  method: 'GET' | 'POST' | 'PUT' | 'DELETE';
  key: string;
  body: Record<string, unknown>;
}
export const clone = <T>(value: T): T => JSON.parse(JSON.stringify(value)) as T;

/** A durable immutable request, not an offline approval queue. Retries are explicit. */
export class DraftWrites {
  version: string;
  pending: WriteIntent | null;
  blocked = false;
  active = 0;
  private tail: Promise<unknown> = Promise.resolve();
  private persist: (intent: WriteIntent | null) => void;
  private transport: typeof request;
  constructor(
    version: string,
    persist: (intent: WriteIntent | null) => void = () => undefined,
    restored: WriteIntent | null = null,
    transport: typeof request = request,
  ) {
    this.persist = persist;
    this.transport = transport;
    this.version = version;
    this.pending = restored;
  }
  run<T extends { rowVersion?: string }>(
    path: string,
    method: 'GET' | 'POST' | 'PUT' | 'DELETE',
    body: Record<string, unknown>,
    versioned = true,
    guard: () => boolean = () => true,
  ): Promise<T> {
    const snapshot = clone(body);
    this.active++;
    const result = this.tail.then(async () => {
      if (this.pending || this.blocked)
        throw new Error('请先恢复原请求或逐项解决冲突');
      if (!guard()) throw new Error('附件目标行已删除，迟到文件不再绑定');
      const intent = {
        path,
        method,
        key: requestKey(),
        body: versioned
          ? { ...snapshot, expectedVersion: this.version }
          : snapshot,
      };
      this.pending = intent;
      this.persist(intent);
      return this.send<T>(intent);
    });
    this.tail = result.catch(() => undefined);
    return result.finally(() => this.active--);
  }
  private async send<T extends { rowVersion?: string }>(
    intent: WriteIntent,
  ): Promise<T> {
    try {
      const data = await this.transport<T>(
        intent.path,
        intent.method,
        clone(intent.body),
        intent.key,
      );
      if (data?.rowVersion) this.version = data.rowVersion;
      this.pending = null;
      this.persist(null);
      return data;
    } catch (error) {
      if (error instanceof ApiError && error.status < 500) {
        this.pending = null;
        this.persist(null);
        this.blocked = [401, 403, 404, 409].includes(error.status);
      }
      throw error;
    }
  }
  retry<T extends { rowVersion?: string }>(): Promise<T> {
    if (!this.pending || this.active)
      return Promise.reject(new Error('没有可恢复请求或队列仍在运行'));
    const intent = this.pending;
    this.active++;
    const result = this.tail.then(() => this.send<T>(intent));
    this.tail = result.catch(() => undefined);
    return result.finally(() => this.active--);
  }
  get ready() {
    return !this.active && !this.pending && !this.blocked;
  }
}

export interface MergeChoice {
  path: string;
  local: unknown;
  server: unknown;
  choice: '' | 'local' | 'server';
}
/** Stable-key union: absent local rows NEVER silently delete server rows or their attachments. */
export function mergeChoices(
  local: { title: string; remark: string; payload: Payload },
  server: BusinessApplication,
): MergeChoice[] {
  const choices: MergeChoice[] = [];
  const add = (path: string, left: unknown, right: unknown) => {
    choices.push({
      path,
      local: clone(left ?? ''),
      server: clone(right ?? ''),
      choice: JSON.stringify(left) === JSON.stringify(right) ? 'server' : '',
    });
  };
  add('title', local.title, server.title);
  add('remark', local.remark, server.remark);
  for (const key of new Set([
    ...Object.keys(local.payload),
    ...Object.keys(server.payload),
  ])) {
    const left = local.payload[key],
      right = server.payload[key];
    if (Array.isArray(left) || Array.isArray(right)) {
      const ls = Array.isArray(left) ? left : [],
        rs = Array.isArray(right) ? right : [];
      const keys = new Set([...rs, ...ls].map((r) => String(r.clientKey)));
      if (!keys.size) add(`payload.${key}`, [], []);
      for (const rowKey of keys) {
        const l = ls.find((r) => r.clientKey === rowKey),
          r = rs.find((r) => r.clientKey === rowKey);
        const localRow = l ?? r!,
          serverRow = r ?? l!;
        for (const field of new Set([
          ...Object.keys(localRow),
          ...Object.keys(serverRow),
        ]))
          add(
            `payload.${key}.${rowKey}.${field}`,
            localRow[field],
            serverRow[field],
          );
      }
    } else add(`payload.${key}`, left, right);
  }
  return choices;
}
export function applyMerge(choices: MergeChoice[]): {
  title: string;
  remark: string;
  payload: Payload;
} {
  if (choices.some((c) => !c.choice)) throw new Error('每项差异都必须明确选择');
  const out = { title: '', remark: '', payload: {} as Payload };
  for (const c of choices) {
    const value = clone(c.choice === 'local' ? c.local : c.server);
    const [root, key, rowKey, field] = c.path.split('.');
    if (root === 'title' || root === 'remark') out[root] = String(value);
    else if (key && rowKey && field) {
      const rows = (out.payload[key] ??= []) as Row[];
      let row = rows.find((item) => item.clientKey === rowKey);
      if (!row) {
        row = { clientKey: rowKey };
        rows.push(row);
      }
      if (field !== 'clientKey') row[field] = value as Scalar;
    } else if (key) out.payload[key] = value as Scalar | Row[];
  }
  return out;
}
export const newRow = (kind: string): Row =>
  kind === 'quotes'
    ? {
        clientKey: requestKey(),
        supplier: '',
        quoteDate: '',
        total: '',
        sourceType: 'OFFLINE',
        purchaseUrl: '',
        basisText: '',
      }
    : kind === 'expense'
      ? {
          clientKey: requestKey(),
          type: 'TRANSPORT',
          expenseDate: '',
          purpose: '',
          amount: '',
          noReceipt: false,
          noReceiptReason: '',
        }
      : {
          clientKey: requestKey(),
          name: '',
          specification: '',
          quantity: '',
          unit: '',
          unitPrice: '',
        };
export function initialPayload(type: string): Payload {
  if (type === 'PURCHASE')
    return {
      reason: '',
      expectedDate: '',
      project: '',
      budget: '',
      freightAmount: '0.00',
      otherAmount: '0.00',
      otherReason: '',
      selectedQuoteKey: '',
      selectionReason: '',
      singleSourceReason: '',
      nonLowestReason: '',
      items: [newRow('item')],
      quotes: [newRow('quotes')],
    };
  if (type === 'TRAVEL')
    return {
      origin: '',
      destination: '',
      startAt: '',
      endAt: '',
      purpose: '',
      companions: '',
      transport: 'TRAIN',
      transportOtherReason: '',
      budget: '',
    };
  return {
    description: '',
    relatedApplicationId: '',
    independentReason: '',
    items: [newRow('expense')],
  };
}
export function rowExists(payload: Payload, key?: string): boolean {
  return (
    !key ||
    ['items', 'quotes'].some((set) =>
      (payload[set] as Row[] | undefined)?.some((r) => r.clientKey === key),
    )
  );
}
