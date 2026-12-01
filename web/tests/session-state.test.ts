import { readFileSync } from 'node:fs';
import { afterEach, describe, expect, it, vi } from 'vitest';
import ts from 'typescript';
import * as vue from 'vue';
import * as templatesApi from '../src/api/templates';
import { ApiError } from '../src/api/client';

const stateNames = [
  'username',
  'password',
  'signedIn',
  'busy',
  'message',
  'errors',
  'tab',
  'templates',
  'selected',
  'definition',
  'app',
  'title',
  'remark',
  'values',
  'drafts',
  'queue',
  'conflict',
  'serverCopy',
  'adminTemplates',
  'editing',
  'configVersion',
  'name',
  'code',
  'description',
  'departmentIds',
  'departments',
  'reason',
  'adminDefinition',
  'advanced',
  'preview',
  'pendingFiles',
  'serverTemplate',
  'serverConfigVersion',
];
interface Page {
  state: Record<string, vue.Ref<unknown>>;
  login(): Promise<void>;
  logout(): Promise<void>;
  selectTemplate(template: templatesApi.Template): Promise<void>;
  editTemplate(template: templatesApi.Template | null): void;
  seedPending(): void;
  pending(): unknown[];
}
// Execute the real SFC script, rather than a duplicate reset implementation.
// Only its imported transport is replaced; Vue refs and domain helpers are real.
function page() {
  const source = readFileSync(
    new URL('../src/App.vue', import.meta.url),
    'utf8',
  );
  const script = source.match(
    /<script setup lang="ts">([\s\S]*?)<\/script>/,
  )![1]!;
  const compiled = ts.transpileModule(script, {
    compilerOptions: {
      module: ts.ModuleKind.CommonJS,
      target: ts.ScriptTarget.ES2022,
    },
  }).outputText;
  const request = vi.fn().mockImplementation(async (path: string) => {
    if (path === '/templates' || path.startsWith('/applications?'))
      return { items: [] };
    return undefined;
  });
  const clearSession = vi.fn();
  const imports: Record<string, unknown> = {
    vue,
    './api/templates': templatesApi,
    './api/client': {
      request,
      clearSession,
      ApiError,
      requestKey: () => 'key',
    },
  };
  const expose = `\nreturn {
    state: { ${stateNames.join(',')} }, login, logout, selectTemplate, editTemplate,
    seedPending() {
      pendingCreate = {key: 'old-create'};
      pendingCopy = {key: 'old-copy'};
      pendingBinding = true;
    },
    pending() { return [pendingCreate, pendingCopy, pendingBinding]; }
  };`;
  const instance = new Function('require', 'exports', compiled + expose)(
    (name: string) => {
      if (!(name in imports)) throw new Error(`Unexpected import: ${name}`);
      return imports[name];
    },
    {},
  ) as Page;
  return { ...instance, request, clearSession };
}
function snapshot(state: Page['state']) {
  return Object.fromEntries(
    Object.entries(state).map(([key, value]) => [key, value.value]),
  );
}
function contaminate(instance: Page) {
  for (const [key, ref] of Object.entries(instance.state)) {
    if (key === 'busy') continue;
    ref.value = Array.isArray(ref.value)
      ? ['account-A-private']
      : typeof ref.value === 'boolean'
        ? true
        : typeof ref.value === 'string'
          ? 'account-A-private'
          : { id: 'account-A-private' };
  }
  instance.seedPending();
}
const template = {
  id: 'template-B',
  name: 'Template B',
  currentVersionId: 'version-B',
} as templatesApi.Template;

afterEach(() => vi.unstubAllGlobals());

describe('page session state boundaries', () => {
  it('clears all account data and pending writes before another account logs in', async () => {
    const instance = page();
    const blank = snapshot(instance.state);
    contaminate(instance);
    await instance.logout();
    expect(snapshot(instance.state)).toEqual(blank);
    expect(instance.pending()).toEqual([null, null, false]);
    expect(instance.clearSession).toHaveBeenCalledOnce();
    instance.state.username!.value = 'B';
    instance.state.password!.value = 'B-password';
    await instance.login();
    expect(snapshot(instance.state)).toEqual({ ...blank, signedIn: true });
    expect(Object.getPrototypeOf(instance.state.values!.value)).toBeNull();
  });

  it('clears stale data on successful login even without a preceding local logout', async () => {
    const instance = page();
    const blank = snapshot(instance.state);
    contaminate(instance);
    await instance.login();
    expect(snapshot(instance.state)).toEqual({ ...blank, signedIn: true });
    expect(instance.pending()).toEqual([null, null, false]);
  });

  it('treats an already expired logout as signed out and removes private data', async () => {
    const instance = page();
    const blank = snapshot(instance.state);
    contaminate(instance);
    instance.request.mockRejectedValueOnce(new ApiError(401, '会话已失效'));
    await instance.logout();
    expect(snapshot(instance.state)).toEqual({
      ...blank,
      errors: ['会话已失效'],
    });
    expect(instance.pending()).toEqual([null, null, false]);
    expect(instance.clearSession).toHaveBeenCalledOnce();
  });

  it('does not claim logout succeeded when the server outcome is unknown', async () => {
    const instance = page();
    instance.state.signedIn!.value = true;
    instance.state.title!.value = 'unsaved title';
    instance.request.mockRejectedValueOnce(new Error('network unavailable'));
    await instance.logout();
    expect(instance.state.signedIn!.value).toBe(true);
    expect(instance.state.title!.value).toBe('unsaved title');
    expect(instance.clearSession).not.toHaveBeenCalled();
  });
});

describe('page editor transitions', () => {
  it('a successful template switch clears the previous conflict and its server copy', async () => {
    const instance = page();
    vi.stubGlobal('window', { confirm: vi.fn(() => true) });
    instance.state.app!.value = { id: 'old-app', status: 'DRAFT' };
    instance.state.conflict!.value = true;
    instance.state.serverCopy!.value = { id: 'old-server-copy' };
    instance.state.title!.value = 'old title';
    instance.state.values!.value = { field: 'old value' };
    const definition = templatesApi.emptyDefinition();
    instance.request.mockResolvedValueOnce({ definition });
    await instance.selectTemplate(template);
    expect(instance.state.selected!.value).toEqual(template);
    expect(instance.state.definition!.value).toEqual(definition);
    expect(instance.state.app!.value).toBeNull();
    expect(instance.state.title!.value).toBe('');
    expect(instance.state.values!.value).toEqual({});
    expect(Object.getPrototypeOf(instance.state.values!.value)).toBeNull();
    expect(instance.state.queue!.value).toBeNull();
    expect(instance.state.conflict!.value).toBe(false);
    expect(instance.state.serverCopy!.value).toBeNull();
  });

  it('keeps the current editor when the target definition cannot be loaded', async () => {
    const instance = page();
    vi.stubGlobal('window', { confirm: vi.fn(() => true) });
    const previous = { ...template, id: 'previous-template' };
    instance.state.selected!.value = previous;
    instance.state.title!.value = 'keep input';
    instance.state.conflict!.value = true;
    instance.request.mockRejectedValueOnce(new Error('definition unavailable'));
    await instance.selectTemplate(template);
    expect(instance.state.selected!.value).toEqual(previous);
    expect(instance.state.title!.value).toBe('keep input');
    expect(instance.state.conflict!.value).toBe(true);
  });

  it('does not switch templates while a previous write is unresolved', async () => {
    const instance = page();
    instance.seedPending();
    instance.state.conflict!.value = true;
    await instance.selectTemplate(template);
    expect(instance.state.selected!.value).toBeNull();
    expect(instance.state.conflict!.value).toBe(true);
    expect(instance.request).not.toHaveBeenCalled();
    expect(instance.state.errors!.value).toEqual([
      '请先使用原请求确认未决写入，再切换申请',
    ]);
  });

  it('drops the old admin conflict snapshot when starting another template edit', () => {
    const instance = page();
    instance.state.serverTemplate!.value = { id: 'previous-admin-template' };
    instance.state.serverConfigVersion!.value = 'old-version';
    instance.state.reason!.value = 'previous edit reason';
    instance.state.conflict!.value = true;
    instance.editTemplate(null);
    expect(instance.state.serverTemplate!.value).toBeNull();
    expect(instance.state.serverConfigVersion!.value).toBe('');
    expect(instance.state.reason!.value).toBe('');
    expect(instance.state.conflict!.value).toBe(false);
  });
});
