import { describe, expect, it, vi } from 'vitest';
import { readFileSync } from 'node:fs';
import { ApiError, type request } from '../src/api/client';
import {
  DraftWrites,
  applyMerge,
  mergeChoices,
  rowExists,
  type BusinessApplication,
  type Payload,
  type WriteIntent,
} from '../src/api/business';
const transport = (fn: (...args: unknown[]) => unknown) => fn as typeof request;
const app = (payload: Payload): BusinessApplication => ({
  id: '9007199254740993',
  type: 'PURCHASE',
  title: '服务器',
  remark: '',
  status: 'DRAFT',
  rowVersion: '9007199254740994',
  payload,
  bindings: [
    {
      id: 'binding',
      fileId: 'file',
      purpose: 'QUOTE_EVIDENCE',
      draftTargetKey: 'server-row',
    },
  ],
  allowedActions: [],
});
describe('desktop immutable version queue', () => {
  it('serializes all writes and takes version when executing, never Number IDs', async () => {
    let release!: () => void;
    const calls: unknown[][] = [];
    const q = new DraftWrites(
      '9007199254740993',
      undefined,
      null,
      transport(async (...args) => {
        calls.push(args);
        if (calls.length === 1)
          await new Promise<void>((r) => {
            release = r;
          });
        return {
          rowVersion:
            calls.length === 1 ? '9007199254740994' : '9007199254740995',
        };
      }),
    );
    const a = q.run('/applications/large/draft', 'PUT', { title: 'first' });
    const b = q.run('/applications/large/bindings', 'POST', { fileId: 'file' });
    await Promise.resolve();
    expect(calls).toHaveLength(1);
    expect(q.ready).toBe(false);
    release();
    await Promise.all([a, b]);
    expect(
      calls.map((c) => (c[2] as Record<string, unknown>).expectedVersion),
    ).toEqual(['9007199254740993', '9007199254740994']);
    expect(q.version).toBe('9007199254740995');
    expect(q.ready).toBe(true);
  });
  it('persists before send and restores exact key/body after lost response despite input mutation', async () => {
    let stored: WriteIntent | null = null;
    const calls: unknown[][] = [];
    const q = new DraftWrites(
      '7',
      (intent) => {
        stored = intent;
      },
      null,
      transport(async (...args) => {
        expect(stored).not.toBeNull();
        calls.push(args);
        throw new TypeError('NetworkError');
      }),
    );
    const body = { payload: { amount: '12.30' } };
    await expect(q.run('/applications/x/draft', 'PUT', body)).rejects.toThrow(
      'NetworkError',
    );
    body.payload.amount = '99.00';
    await expect(q.run('/applications/x/submit', 'POST', {})).rejects.toThrow(
      '请先恢复',
    );
    const restored = new DraftWrites(
      '8',
      undefined,
      stored,
      transport(async (...args) => {
        calls.push(args);
        return { rowVersion: '8' };
      }),
    );
    await restored.retry();
    expect(calls[1]).toEqual(calls[0]);
    expect((calls[1]![2] as Record<string, unknown>).expectedVersion).toBe('7');
    expect(restored.ready).toBe(true);
  });
  it('409 clears uncertain intent, blocks subsequent queued writes and never replays', async () => {
    const send = vi.fn(async () => {
      throw new ApiError(409, '版本冲突', []);
    });
    const q = new DraftWrites('1', undefined, null, transport(send));
    await expect(q.run('/x', 'PUT', {})).rejects.toThrow();
    expect(q.blocked).toBe(true);
    expect(q.pending).toBeNull();
    await expect(q.run('/x', 'DELETE', {})).rejects.toThrow('逐项解决');
    expect(send).toHaveBeenCalledTimes(1);
  });
  it('checks deleted row at execution, not when parallel upload finished', async () => {
    let release!: () => void;
    const payload: Payload = { quotes: [{ clientKey: 'row' }] };
    const send = vi.fn(async () => {
      await new Promise<void>((r) => {
        release = r;
      });
      return { rowVersion: '2' };
    });
    const q = new DraftWrites('1', undefined, null, transport(send));
    const save = q.run('/draft', 'PUT', {});
    const bind = q.run('/bindings', 'POST', { fileId: 'late' }, true, () =>
      rowExists(payload, 'row'),
    );
    await Promise.resolve();
    payload.quotes = [];
    release();
    await save;
    await expect(bind).rejects.toThrow('目标行已删除');
    expect(send).toHaveBeenCalledTimes(1);
    expect(q.pending).toBeNull();
  });
});
describe('conflict stable-key union', () => {
  it('retains server-only row and bindings and requires individual decisions', () => {
    const server = app({
      quotes: [
        { clientKey: 'server-row', supplier: 'Server' },
        { clientKey: 'same', supplier: 'New' },
      ],
    });
    const choices = mergeChoices(
      {
        title: '本地',
        remark: '',
        payload: { quotes: [{ clientKey: 'same', supplier: 'Old' }] },
      },
      server,
    );
    expect(() => applyMerge(choices)).toThrow('每项差异');
    for (const choice of choices) if (!choice.choice) choice.choice = 'local';
    const merged = applyMerge(choices);
    expect(
      (merged.payload.quotes as { clientKey: string }[]).map(
        (r) => r.clientKey,
      ),
    ).toEqual(['server-row', 'same']);
    expect(server.bindings[0]!.draftTargetKey).toBe('server-row');
  });
  it('merges fields independently within one row and retains empty collection shape', () => {
    const server = app({
      quotes: [{ clientKey: 'same', supplier: 'Server', total: '22.00' }],
      items: [],
    });
    const choices = mergeChoices(
      {
        title: server.title,
        remark: '',
        payload: {
          quotes: [{ clientKey: 'same', supplier: 'Local', total: '11.00' }],
          items: [],
        },
      },
      server,
    );
    for (const choice of choices)
      if (!choice.choice)
        choice.choice = choice.path.endsWith('.supplier') ? 'local' : 'server';
    expect(applyMerge(choices).payload).toEqual({
      quotes: [{ clientKey: 'same', supplier: 'Local', total: '22.00' }],
      items: [],
    });
  });
  it('contracts use workflow detail and node ID, and bind guard is wired into component', () => {
    const source = readFileSync(
      new URL('../src/BusinessWorkspace.vue', import.meta.url),
      'utf8',
    );
    expect(source).toContain('/applications/${id}/workflow');
    expect(source).toContain(
      '/tasks/${app.value.currentNode.id}/${kind.toLowerCase()}',
    );
    expect(source.replace(/\s+/g, ' ')).toContain(
      "() => ownsUpload() && rowExists(payload.value, item.key) && item.state !== 'discarded'",
    );
    expect(source).toContain('`/applications/${ownerId}/bindings`');
    expect(source).toContain('queue.value === ownerQueue');
    expect(source).toContain('if (!ownsUpload()) return;');
  });
});
