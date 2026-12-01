<script setup lang="ts">
import { computed, ref } from 'vue';
import { ElButton } from 'element-plus';
import BusinessWorkspace from './BusinessWorkspace.vue';
import ServiceWorkspace from './ServiceWorkspace.vue';
import { request, requestKey, ApiError, clearSession } from './api/client';
import {
  emptyDefinition,
  definitionErrors,
  formErrors,
  formValues,
  requiredField,
  copyDraftBody,
  VersionQueue,
  type Template,
  type Definition,
  type Application,
  type FieldType,
} from './api/templates';
const username = ref(''),
  password = ref(''),
  signedIn = ref(false),
  busy = ref(false),
  message = ref(''),
  errors = ref<string[]>([]),
  tab = ref('apply');
const accountId = ref(''),
  business = ref<InstanceType<typeof BusinessWorkspace> | null>(null);
function expireAccount() {
  clearSession();
  resetAccountState();
}
async function openBusiness(id: string) {
  tab.value = 'business';
  await business.value?.openApplication(id);
}
const templates = ref<Template[]>([]),
  selected = ref<Template | null>(null),
  definition = ref<Definition>(emptyDefinition()),
  app = ref<Application | null>(null),
  title = ref(''),
  remark = ref(''),
  values = ref<Record<string, string>>(formValues());
const drafts = ref<Application[]>([]),
  queue = ref<VersionQueue | null>(null),
  conflict = ref(false),
  serverCopy = ref<Application | null>(null);
const adminTemplates = ref<Template[]>([]),
  editing = ref<Template | null>(null),
  configVersion = ref(''),
  name = ref(''),
  code = ref(''),
  description = ref(''),
  departmentIds = ref<string[]>([]),
  departments = ref<{ id: string; name: string }[]>([]),
  reason = ref(''),
  adminDefinition = ref<Definition>(emptyDefinition()),
  advanced = ref(''),
  preview = ref(false);
const types: { value: FieldType; label: string }[] = [
  { value: 'SINGLE_LINE', label: '单行文本' },
  { value: 'MULTI_LINE', label: '多行文本' },
  { value: 'NUMBER', label: '数字 / 金额' },
  { value: 'DATE', label: '日期' },
  { value: 'SELECT', label: '单选' },
  { value: 'ATTACHMENT', label: '附件' },
];
function clone<T>(value: T): T {
  return JSON.parse(JSON.stringify(value)) as T;
}
const readonly = computed(() => !!app.value && app.value.status !== 'DRAFT');
async function action(work: () => Promise<void>) {
  if (busy.value) return;
  busy.value = true;
  errors.value = [];
  message.value = '';
  try {
    await work();
  } catch (e) {
    if (e instanceof ApiError && e.status === 401) {
      clearSession();
      resetAccountState();
    }
    errors.value = [
      e instanceof Error ? e.message : '请求失败',
      ...(e instanceof ApiError
        ? e.fieldErrors.map((f) => `${f.path}: ${f.message}`)
        : []),
    ];
    if (e instanceof ApiError && e.status === 409) {
      conflict.value = true;
      message.value =
        '版本冲突：本地输入已保留，不会自动重放。请读取服务器版本并人工确认。';
    }
  } finally {
    busy.value = false;
  }
}
async function loadLists() {
  templates.value = (await request<{ items: Template[] }>('/templates')).items;
  drafts.value = (
    await request<{ items: Application[] }>(
      '/applications?type=CUSTOM&view=mine&pageSize=100',
    )
  ).items;
}
async function login() {
  await action(async () => {
    const identity = await request<{ userId: string }>('/auth/login', 'POST', {
      username: username.value,
      password: password.value,
    });
    resetAccountState(false);
    accountId.value = identity?.userId ?? '';
    if (typeof localStorage !== 'undefined')
      for (const key of Object.keys(localStorage))
        if (
          key.startsWith('approval.desktop.') &&
          key !== `approval.desktop.${accountId.value}`
        )
          localStorage.removeItem(key);
    signedIn.value = true;
    await loadLists();
  });
}
function resetAccountState(clearLocal = true) {
  if (clearLocal && typeof localStorage !== 'undefined') {
    for (const key of Object.keys(localStorage))
      if (key.startsWith('approval.desktop.')) localStorage.removeItem(key);
  }
  accountId.value = '';
  signedIn.value = false;
  username.value = '';
  password.value = '';
  tab.value = 'apply';
  message.value = '';
  errors.value = [];
  templates.value = [];
  drafts.value = [];
  selected.value = null;
  definition.value = emptyDefinition();
  app.value = null;
  title.value = '';
  remark.value = '';
  values.value = formValues();
  queue.value = null;
  conflict.value = false;
  serverCopy.value = null;
  pendingCreate = null;
  pendingCopy = null;
  pendingFiles.value = [];
  pendingBinding = false;
  adminTemplates.value = [];
  editing.value = null;
  configVersion.value = '';
  name.value = '';
  code.value = '';
  description.value = '';
  departmentIds.value = [];
  departments.value = [];
  reason.value = '';
  adminDefinition.value = emptyDefinition();
  advanced.value = '';
  preview.value = false;
  serverTemplate.value = null;
  serverConfigVersion.value = '';
}
async function logout() {
  await action(async () => {
    await request('/auth/logout', 'POST');
    clearSession();
    resetAccountState();
  });
}
async function selectTemplate(t: Template) {
  await action(async () => {
    if (
      pendingCreate ||
      pendingCopy ||
      pendingFiles.value.length ||
      queue.value?.unresolved
    )
      throw new Error('请先使用原请求确认未决写入，再切换申请');
    if (
      app.value &&
      !window.confirm('切换将关闭当前输入。已保存草稿不受影响，是否继续？')
    )
      return;
    if (!t.currentVersionId) throw new Error('模板尚未发布');
    const nextDefinition = (
      await request<{ definition: Definition }>(
        `/templates/${t.id}/versions/${t.currentVersionId}`,
      )
    ).definition;
    selected.value = t;
    definition.value = nextDefinition;
    app.value = null;
    values.value = formValues();
    title.value = '';
    remark.value = '';
    queue.value = null;
    conflict.value = false;
    serverCopy.value = null;
  });
}
async function openDraft(id: string) {
  await action(async () => {
    if (
      pendingCreate ||
      pendingCopy ||
      pendingFiles.value.length ||
      queue.value?.unresolved
    )
      throw new Error('请先确认未决写入结果');
    if (
      app.value &&
      !window.confirm('关闭当前本地输入并打开此申请？未保存内容将丢失。')
    )
      return;
    const data = await request<Application>(`/applications/${id}`);
    app.value = data;
    const t =
      templates.value.find(
        (t) =>
          t.id === (data as Application & { templateId?: string }).templateId,
      ) ||
      templates.value.find(
        (t) => t.currentVersionId === data.templateVersionId,
      );
    const templateId =
      (data as Application & { templateId?: string }).templateId ?? t?.id;
    if (!templateId) throw new Error('草稿缺少模板标识，请刷新模板列表');
    selected.value = t ?? null;
    definition.value = (
      await request<{ definition: Definition }>(
        `/templates/${templateId}/versions/${data.templateVersionId}`,
      )
    ).definition;
    title.value = data.title;
    remark.value = data.remark;
    values.value = formValues(data.payload.formValues);
    queue.value = new VersionQueue(data.rowVersion);
    conflict.value = false;
    serverCopy.value = null;
  });
}
let pendingCreate: {
  key: string;
  body: { type: string; templateVersionId: string };
} | null = null;
let pendingCopy: {
  key: string;
  body: {
    type: string;
    sourceApplicationId: string;
    templateVersionId: string;
    confirmTemplateChange: boolean;
  };
  templateId: string;
} | null = null;
async function copyDraft(newest: boolean) {
  const source = app.value;
  if (!source || !['REJECTED', 'WITHDRAWN'].includes(source.status)) return;
  const target = newest
    ? selected.value?.currentVersionId
    : source.templateVersionId;
  if (!target) {
    errors.value = ['当前没有可用发布版本'];
    return;
  }
  if (
    !pendingCopy &&
    !window.confirm(
      newest && target !== source.templateVersionId
        ? '确认改用最新模板版本复制？仅相同字段标识及类型的值和附件可复制，其余将丢弃；源申请保持不变。请检查新草稿后再提交。'
        : '复制为新草稿？源申请保持不变，复制后必须重新检查并提交。',
    )
  )
    return;
  await action(async () => {
    pendingCopy ??= {
      key: requestKey(),
      body: copyDraftBody(source, target, newest),
      templateId: source.templateId ?? selected.value!.id,
    };
    let data: Application;
    try {
      data = await request<Application>(
        '/applications',
        'POST',
        pendingCopy.body,
        pendingCopy.key,
      );
    } catch (e) {
      if (e instanceof ApiError && e.status < 500) pendingCopy = null;
      throw e;
    }
    const templateId = pendingCopy.templateId;
    pendingCopy = null;
    app.value = data;
    queue.value = new VersionQueue(data.rowVersion);
    title.value = data.title;
    remark.value = data.remark;
    values.value = formValues(data.payload.formValues);
    definition.value = (
      await request<{ definition: Definition }>(
        `/templates/${templateId}/versions/${data.templateVersionId}`,
      )
    ).definition;
    conflict.value = false;
    serverCopy.value = null;
    message.value = '已复制为新草稿，请检查字段及附件后重新提交';
    await loadLists();
  });
}
async function ensureDraft() {
  if (app.value) return;
  if (!selected.value?.currentVersionId) throw new Error('请先选择已发布模板');
  pendingCreate ??= {
    key: requestKey(),
    body: {
      type: 'CUSTOM',
      templateVersionId: selected.value.currentVersionId,
    },
  };
  let data: Application;
  try {
    data = await request<Application>(
      '/applications',
      'POST',
      pendingCreate.body,
      pendingCreate.key,
    );
  } catch (e) {
    if (e instanceof ApiError && e.status < 500) pendingCreate = null;
    throw e;
  }
  pendingCreate = null;
  app.value = data;
  queue.value = new VersionQueue(data.rowVersion);
}
async function saveInternal() {
  const validation = formErrors(
    definition.value,
    values.value,
    app.value?.bindings ?? [],
    false,
  );
  if (validation.length) throw new Error(validation.join('；'));
  await ensureDraft();
  const payload = clone({
    title: title.value,
    remark: remark.value,
    payload: { formValues: values.value },
  });
  const current = app.value!;
  const key = requestKey();
  const result = await queue.value!.run(
    (v, k) =>
      request<Application>(
        `/applications/${current.id}/draft`,
        'PUT',
        { expectedVersion: v, ...payload },
        k,
      ),
    key,
  );
  app.value = { ...current, ...result };
}
async function save() {
  await action(async () => {
    await saveInternal();
    message.value = '草稿已保存';
    await loadLists();
  });
}
async function submit() {
  if (
    !window.confirm(
      '提交后正文及附件冻结，按此发布版本进入顺序审批，确定提交？',
    )
  )
    return;
  await action(async () => {
    if (pendingFiles.value.length)
      throw new Error('请先完成所有已选附件绑定，或明确放弃尚未绑定文件');
    const validation = formErrors(
      definition.value,
      values.value,
      app.value?.bindings ?? [],
      true,
    );
    if (!title.value.trim()) validation.unshift('标题必填');
    if (validation.length) throw new Error(validation.join('；'));
    await saveInternal();
    const current = app.value!;
    const result = await queue.value!.run(
      (v, k) =>
        request<Application>(
          `/applications/${current.id}/submit`,
          'POST',
          { expectedVersion: v },
          k,
        ),
      requestKey(),
    );
    app.value = { ...current, ...result };
    message.value = `提交成功：${result.applicationNo ?? result.id}`;
    app.value = await request<Application>(`/applications/${current.id}`);
    await loadLists();
  });
}
const pendingFiles = ref<{ file: File; fieldKey: string }[]>([]);
let pendingBinding = false;
async function processFiles() {
  await ensureDraft();
  while (pendingFiles.value.length) {
    const item = pendingFiles.value[0]!;
    const form = new FormData();
    form.append('file', item.file);
    const object = await request<{ fileId: string }>('/files', 'POST', form);
    const current = app.value!;
    pendingBinding = true;
    try {
      await queue.value!.run(
        (v, k) =>
          request<{ rowVersion: string }>(
            `/applications/${current.id}/bindings`,
            'POST',
            {
              expectedVersion: v,
              fileId: object.fileId,
              purpose: 'CUSTOM_FIELD',
              fieldKey: item.fieldKey,
            },
            k,
          ),
        requestKey(),
      );
    } catch (e) {
      if (!queue.value?.unresolved) pendingBinding = false;
      throw e;
    }
    pendingBinding = false;
    pendingFiles.value.shift();
    app.value = await request<Application>(`/applications/${current.id}`);
  }
  message.value = '所有已选附件均已上传并绑定';
}
async function resumeFiles() {
  await action(processFiles);
}
function discardFiles() {
  if (queue.value?.unresolved) return;
  if (window.confirm('放弃尚未绑定的已选文件？已绑定附件不会删除。')) {
    pendingFiles.value = [];
    pendingBinding = false;
  }
}
async function upload(event: Event, fieldKey: string) {
  const input = event.target as HTMLInputElement;
  pendingFiles.value.push(
    ...Array.from(input.files ?? []).map((file) => ({ file, fieldKey })),
  );
  input.value = '';
  await action(processFiles);
}
async function unbind(bindingId: string) {
  await action(async () => {
    const current = app.value!;
    await queue.value!.run(
      (v, k) =>
        request<{ rowVersion: string }>(
          `/applications/${current.id}/bindings/${bindingId}`,
          'DELETE',
          { expectedVersion: v },
          k,
        ),
      requestKey(),
    );
    app.value = await request<Application>(`/applications/${current.id}`);
  });
}
async function readConflict() {
  await action(async () => {
    if (app.value)
      serverCopy.value = await request<Application>(
        `/applications/${app.value.id}`,
      );
    else await loadAdminVersions();
  });
}
function acceptMerge() {
  if (
    !serverCopy.value ||
    !window.confirm(
      '保留本地字段输入，采用服务器附件与版本。请逐项对照服务器内容，确认无覆盖他人修改后再保存。',
    )
  )
    return;
  app.value = serverCopy.value;
  queue.value = new VersionQueue(serverCopy.value.rowVersion);
  conflict.value = false;
  serverCopy.value = null;
  message.value = '已采用服务器版本和附件；本地字段仍保留，请检查后手动保存。';
}
async function retry() {
  await action(async () => {
    await queue.value?.retry();
    if (pendingBinding) {
      pendingFiles.value.shift();
      pendingBinding = false;
    }
    if (app.value) {
      const data = await request<Application>(`/applications/${app.value.id}`);
      app.value = data;
    }
    message.value = '原请求已确认；本地输入仍保留，请检查后继续。';
  });
}
const serverTemplate = ref<Template | null>(null);
const serverConfigVersion = ref('');
async function readAdminConflict() {
  await action(async () => {
    const config = await request<{ configVersion: string }>('/admin/config');
    serverConfigVersion.value = config.configVersion;
    if (editing.value)
      serverTemplate.value = await request<Template>(
        `/admin/templates/${editing.value.id}`,
      );
    else serverTemplate.value = null;
  });
}
function mergeAdminConflict() {
  if (!serverConfigVersion.value) return;
  if (
    !window.confirm(
      '已逐项对照服务器模板？保留当前本地模板输入，仅采用服务器版本号。此操作不会保存；请检查后手动保存。',
    )
  )
    return;
  if (editing.value && serverTemplate.value)
    editing.value = {
      ...editing.value,
      rowVersion: serverTemplate.value.rowVersion,
    };
  configVersion.value = serverConfigVersion.value;
  serverTemplate.value = null;
  serverConfigVersion.value = '';
  conflict.value = false;
  message.value = '本地配置未丢失，请检查后手动保存';
}
async function loadAdminVersions() {
  const c = await request<{ configVersion: string }>('/admin/config');
  configVersion.value = c.configVersion;
  adminTemplates.value = (
    await request<{ items: Template[] }>('/admin/templates')
  ).items;
  departments.value = await request('/departments');
}
async function openAdmin() {
  tab.value = 'admin';
  await action(loadAdminVersions);
}
function editTemplate(t: Template | null) {
  editing.value = t;
  name.value = t?.name ?? '';
  code.value = t?.code ?? '';
  description.value = t?.description ?? '';
  departmentIds.value = [...(t?.departmentIds ?? [])];
  adminDefinition.value = clone(t?.draftDefinition ?? emptyDefinition());
  advanced.value = JSON.stringify(adminDefinition.value.rules, null, 2);
  preview.value = false;
  reason.value = '';
  conflict.value = false;
  serverTemplate.value = null;
  serverConfigVersion.value = '';
}
function changeType(index: number) {
  const f = adminDefinition.value.fields[index]!;
  const base = {
    key: f.key,
    label: f.label,
    type: f.type,
    required: f.required,
  };
  adminDefinition.value.fields[index] =
    f.type === 'NUMBER'
      ? { ...base, numericKind: 'NUMBER', precision: 6 }
      : f.type === 'SELECT'
        ? { ...base, options: [] }
        : base;
}
function parseRules() {
  adminDefinition.value.rules = JSON.parse(
    advanced.value || '[]',
  ) as Definition['rules'];
  if (!Array.isArray(adminDefinition.value.rules))
    throw new Error('条件必填必须为数组');
}
async function saveTemplate() {
  await action(async () => {
    parseRules();
    const check = definitionErrors(adminDefinition.value);
    if (check.length) throw new Error(check.join('；'));
    if (
      !name.value.trim() ||
      !departmentIds.value.length ||
      !reason.value.trim()
    )
      throw new Error('模板名称、适用部门、变更原因必填');
    const body = {
      name: name.value,
      description: description.value,
      departmentIds: departmentIds.value,
      definition: {
        ...clone(adminDefinition.value),
        fields: adminDefinition.value.fields.map((f) =>
          Object.fromEntries(
            Object.entries(f).filter(
              ([key, value]) =>
                ['key', 'label', 'type', 'required'].includes(key) ||
                (value !== '' && value !== null && value !== undefined),
            ),
          ),
        ),
        nodes: adminDefinition.value.nodes.map((n) =>
          n.kind === 'USER'
            ? { ...n }
            : { key: n.key, name: n.name, kind: n.kind },
        ),
      },
      reason: reason.value,
      expectedConfigVersion: configVersion.value,
    };
    const t = editing.value;
    await request(
      t ? `/admin/templates/${t.id}/draft` : '/admin/templates',
      t ? 'PUT' : 'POST',
      t
        ? { ...body, expectedVersion: t.rowVersion }
        : { ...body, code: code.value },
    );
    await loadAdminVersions();
    const saved = adminTemplates.value.find(
      (x) => x.id === t?.id || x.code === code.value,
    );
    if (saved) editTemplate(saved);
    message.value = '模板草稿已保存；发布版本未被修改';
  });
}
async function templateAction(kind: 'publish' | 'enable' | 'disable') {
  const t = editing.value;
  if (!t) return;
  if (
    !window.confirm(
      kind === 'publish'
        ? '将保存的配置发布为不可变新版，不会迁移旧草稿，确定？'
        : kind === 'disable'
          ? '停用后阻止新提交，不影响在途申请，确定？'
          : '确定启用模板？',
    )
  )
    return;
  await action(async () => {
    if (!reason.value.trim()) throw new Error('请填写变更原因');
    await request(`/admin/templates/${t.id}/${kind}`, 'POST', {
      expectedConfigVersion: configVersion.value,
      expectedVersion: t.rowVersion,
      reason: reason.value,
    });
    await loadAdminVersions();
    editTemplate(adminTemplates.value.find((x) => x.id === t.id) ?? null);
    await loadLists();
    message.value = '操作成功';
  });
}
function move(index: number, delta: number) {
  const nodes = adminDefinition.value.nodes;
  const target = index + delta;
  if (target < 0 || target >= nodes.length) return;
  [nodes[index], nodes[target]] = [nodes[target]!, nodes[index]!];
}
</script>
<template>
  <main>
    <header>
      <p class="eyebrow">企业审批 · 模板工作台</p>
      <h1>配置一次，按版本办理</h1>
      <p>自定义申请 / 六类字段 / 顺序审批</p>
    </header>
    <section v-if="!signedIn">
      <h2>登录</h2>
      <form @submit.prevent="login">
        <label>
          用户名
          <input v-model="username" autocomplete="username" required />
        </label>
        <label>
          密码
          <input
            v-model="password"
            type="password"
            autocomplete="current-password"
            required
          />
        </label>
        <button :disabled="busy">登录</button>
      </form>
    </section>
    <template v-else>
      <nav aria-label="共同工作区">
        <ElButton :disabled="busy" @click="tab = 'business'">
          申请 / 待办 / 已办
        </ElButton>
        <ElButton :disabled="busy" @click="tab = 'apply'">
          动态申请（学生组件）
        </ElButton>
        <ElButton :disabled="busy" @click="openAdmin">
          模板管理（学生组件）
        </ElButton>
        <ElButton
          v-for="(label, key) in {
            profile: '安全资料',
            organization: '组织授权管理',
            notifications: '通知',
            statistics: '统计',
          }"
          :key="key"
          :disabled="busy"
          @click="tab = key"
        >
          {{ label }}
        </ElButton>
        <ElButton :disabled="busy" @click="logout">退出</ElButton>
      </nav>
      <BusinessWorkspace
        v-show="tab === 'business'"
        ref="business"
        :account-id="accountId"
        @expired="expireAccount"
        @custom="
          tab = 'apply';
          openDraft($event);
        "
      />
      <ServiceWorkspace
        v-show="
          ['profile', 'organization', 'notifications', 'statistics'].includes(
            tab,
          )
        "
        :section="
          ['profile', 'organization', 'notifications', 'statistics'].includes(
            tab,
          )
            ? tab
            : 'notifications'
        "
        @expired="expireAccount"
        @open="openBusiness"
        @tasks-changed="business?.refreshTasks()"
      />
      <div v-if="tab === 'apply'" class="layout">
        <aside>
          <h2>选择模板</h2>
          <button :disabled="busy" @click="action(loadLists)">刷新列表</button>
          <p v-if="!templates.length">暂无适用的启用模板</p>
          <button
            v-for="t in templates"
            :key="t.id"
            class="list-button"
            :disabled="busy"
            @click="selectTemplate(t)"
          >
            {{ t.name }}
            <small>版本 {{ t.currentVersionId }}</small>
          </button>
          <h2>我的申请</h2>
          <p v-if="!drafts.length">暂无自定义申请</p>
          <button
            v-for="d in drafts"
            :key="d.id"
            class="list-button"
            :disabled="busy"
            @click="openDraft(d.id)"
          >
            {{ d.title || '未命名草稿' }} · {{ d.status }}
          </button>
        </aside>
        <section v-if="selected || app">
          <h2>{{ selected?.name ?? '已存模板' }} · 动态录入</h2>
          <p>{{ selected?.description }}</p>
          <p>
            结构版本 {{ definition.schemaVersion }} / 发布定义
            {{
              app?.templateVersionId ?? selected?.currentVersionId
            }}。旧草稿不会自动升级。
          </p>
          <p v-if="readonly">当前状态 {{ app?.status }}，已提交正文只读。</p>
          <div
            v-if="app && ['REJECTED', 'WITHDRAWN'].includes(app.status)"
            class="actions"
          >
            <button :disabled="busy" @click="copyDraft(false)">
              {{ pendingCopy ? '原键重试复制请求' : '按原版本复制新草稿' }}
            </button>
            <button
              :disabled="
                busy ||
                !!pendingCopy ||
                !selected?.currentVersionId ||
                selected.currentVersionId === app.templateVersionId
              "
              @click="copyDraft(true)"
            >
              确认改用最新版本复制
            </button>
          </div>
          <fieldset
            :disabled="busy || readonly || conflict || queue?.unresolved"
          >
            <label>
              申请标题
              <input v-model="title" maxlength="200" />
            </label>
            <label v-for="f in definition.fields" :key="f.key">
              {{ f.label }}
              <strong v-if="requiredField(f, definition, values)">
                （必填）
              </strong>
              <textarea
                v-if="f.type === 'MULTI_LINE'"
                v-model="values[f.key]"
                :maxlength="f.maxLength ?? 2000"
              />
              <select v-else-if="f.type === 'SELECT'" v-model="values[f.key]">
                <option value="">请选择</option>
                <option v-for="o in f.options" :key="o">{{ o }}</option>
              </select>
              <template v-else-if="f.type === 'ATTACHMENT'">
                <input
                  type="file"
                  accept="image/jpeg,image/png,application/pdf"
                  multiple
                  @change="upload($event, f.key)"
                />
                <span
                  v-for="b in app?.bindings.filter((b) => b.fieldKey === f.key)"
                  :key="b.id ?? b.bindingId"
                  class="attachment"
                >
                  <a
                    :href="`/api/v1/files/${b.fileId}/preview?applicationId=${app?.id}`"
                    target="_blank"
                    rel="noopener"
                  >
                    {{ b.originalName ?? b.fileId }}
                  </a>
                  <button
                    v-if="!readonly"
                    type="button"
                    @click="unbind((b.id ?? b.bindingId)!)"
                  >
                    移除
                  </button>
                </span>
                <small>JPEG / PNG / PDF；上传和绑定全部成功才可提交</small>
              </template>
              <input
                v-else
                v-model="values[f.key]"
                :type="f.type === 'DATE' ? 'date' : 'text'"
                :inputmode="f.type === 'NUMBER' ? 'decimal' : 'text'"
                :maxlength="f.maxLength ?? 2000"
              />
              <small v-if="f.type === 'NUMBER'">
                {{ f.numericKind === 'MONEY' ? '金额' : '数字' }}，最多
                {{ f.precision ?? (f.numericKind === 'MONEY' ? 2 : 6) }}
                位小数；范围 {{ f.min ?? '不限' }} — {{ f.max ?? '不限' }}
              </small>
            </label>
            <label>
              备注
              <textarea v-model="remark" maxlength="2000" />
            </label>
          </fieldset>
          <div v-if="pendingFiles.length" class="notice">
            <p>
              尚有 {{ pendingFiles.length }} 个已选文件未完成绑定，不能提交。
            </p>
            <button
              :disabled="busy || !!queue?.unresolved || !!queue?.blocked"
              @click="resumeFiles"
            >
              重试剩余附件
            </button>
            <button
              :disabled="busy || !!queue?.unresolved"
              @click="discardFiles"
            >
              放弃未绑定文件
            </button>
          </div>
          <div v-if="!readonly" class="actions">
            <button
              :disabled="busy || conflict || queue?.unresolved"
              @click="save"
            >
              保存草稿
            </button>
            <button
              :disabled="busy || conflict || queue?.unresolved"
              @click="submit"
            >
              保存并提交
            </button>
          </div>
        </section>
        <section v-else>
          <h2>从模板开始</h2>
          <p>
            选择一个已发布模板，填写后保存草稿；提交时服务器重新校验字段、附件及当前模板适用部门。
          </p>
        </section>
      </div>
      <div v-else-if="tab === 'admin'" class="layout">
        <aside>
          <h2>模板管理</h2>
          <button :disabled="busy" @click="editTemplate(null)">新建模板</button>
          <button
            v-for="t in adminTemplates"
            :key="t.id"
            class="list-button"
            :disabled="busy"
            @click="editTemplate(t)"
          >
            {{ t.name }} · {{ t.enabled ? '启用' : '停用' }}
          </button>
        </aside>
        <section>
          <h2>{{ editing ? '编辑草稿 / 派生新版' : '新建模板' }}</h2>
          <p>
            编辑仅改变草稿。发布生成不可变新版，历史申请和旧草稿继续引用原定义。
          </p>
          <fieldset :disabled="busy">
            <label>
              模板编码
              <input
                v-model="code"
                :disabled="!!editing"
                placeholder="device_loan"
              />
            </label>
            <label>
              名称
              <input
                v-model="name"
                placeholder="例如：设备借用"
                maxlength="80"
              />
            </label>
            <label>
              说明
              <textarea v-model="description" maxlength="2000" />
            </label>
            <div>
              适用部门
              <label v-for="d in departments" :key="d.id" class="inline">
                <input v-model="departmentIds" type="checkbox" :value="d.id" />
                {{ d.name }}
              </label>
            </div>
            <h3>字段定义</h3>
            <article v-for="(f, index) in adminDefinition.fields" :key="index">
              <div class="grid">
                <label>
                  唯一标识
                  <input v-model="f.key" placeholder="device_name" />
                </label>
                <label>
                  名称
                  <input v-model="f.label" />
                </label>
                <label>
                  类型
                  <select v-model="f.type" @change="changeType(index)">
                    <option
                      v-for="type in types"
                      :key="type.value"
                      :value="type.value"
                    >
                      {{ type.label }}
                    </option>
                  </select>
                </label>
                <label class="inline">
                  <input v-model="f.required" type="checkbox" />
                  必填
                </label>
              </div>
              <template
                v-if="f.type === 'SINGLE_LINE' || f.type === 'MULTI_LINE'"
              >
                <label>
                  最短长度
                  <input v-model.number="f.minLength" type="number" min="0" />
                </label>
                <label>
                  最长长度
                  <input v-model.number="f.maxLength" type="number" min="1" />
                </label>
              </template>
              <template v-if="f.type === 'NUMBER'">
                <label>
                  数值含义
                  <select v-model="f.numericKind">
                    <option value="NUMBER">数字</option>
                    <option value="MONEY">金额</option>
                  </select>
                </label>
                <div class="grid">
                  <label>
                    下限
                    <input v-model="f.min" />
                  </label>
                  <label>
                    上限
                    <input v-model="f.max" />
                  </label>
                  <label>
                    小数位
                    <input
                      v-model.number="f.precision"
                      type="number"
                      min="0"
                      max="6"
                    />
                  </label>
                </div>
              </template>
              <template v-if="f.type === 'DATE'">
                <label>
                  起始日期
                  <input v-model="f.minDate" type="date" />
                </label>
                <label>
                  截止日期
                  <input v-model="f.maxDate" type="date" />
                </label>
              </template>
              <label v-if="f.type === 'SELECT'">
                选项（每行一个）
                <textarea
                  :value="f.options?.join('\n')"
                  @input="
                    f.options = ($event.target as HTMLTextAreaElement).value
                      .split('\n')
                      .filter(Boolean)
                  "
                />
              </label>
              <template v-if="f.type === 'ATTACHMENT'">
                <label>
                  最少数量
                  <input
                    v-model.number="f.minCount"
                    type="number"
                    min="0"
                    max="20"
                  />
                </label>
                <label>
                  最多数量
                  <input
                    v-model.number="f.maxCount"
                    type="number"
                    min="1"
                    max="20"
                  />
                </label>
              </template>
              <button @click="adminDefinition.fields.splice(index, 1)">
                删除字段
              </button>
            </article>
            <button
              @click="
                adminDefinition.fields.push({
                  key: '',
                  label: '',
                  type: 'SINGLE_LINE',
                  required: false,
                })
              "
            >
              添加字段
            </button>
            <h3>顺序节点（至少两个）</h3>
            <article v-for="(n, index) in adminDefinition.nodes" :key="index">
              <p>第 {{ index + 1 }} 步</p>
              <label>
                节点标识
                <input v-model="n.key" />
              </label>
              <label>
                节点名称
                <input v-model="n.name" />
              </label>
              <label>
                审批人来源
                <select v-model="n.kind">
                  <option value="DEPARTMENT_HEAD">
                    申请人部门负责人（服务端主备解析）
                  </option>
                  <option value="USER">指定用户</option>
                </select>
              </label>
              <label v-if="n.kind === 'USER'">
                用户ID
                <input v-model="n.userId" inputmode="numeric" />
              </label>
              <div class="actions">
                <button :disabled="index === 0" @click="move(index, -1)">
                  上移
                </button>
                <button
                  :disabled="index === adminDefinition.nodes.length - 1"
                  @click="move(index, 1)"
                >
                  下移
                </button>
                <button @click="adminDefinition.nodes.splice(index, 1)">
                  移除节点
                </button>
              </div>
            </article>
            <button
              @click="
                adminDefinition.nodes.push({
                  key: 'node_' + (adminDefinition.nodes.length + 1),
                  name: '',
                  kind: 'USER',
                  userId: '',
                })
              "
            >
              添加节点
            </button>
            <h3>条件必填</h3>
            <p>
              仅字段校验，不显隐、不分支、不跳节点。最多8项
              AND，不允许脚本。格式：[{"fieldKey":"目标字段","conditions":[{"fieldKey":"来源字段","operator":"EQ","value":"值"}]}]
            </p>
            <label>
              条件数组 JSON
              <textarea v-model="advanced" rows="5" spellcheck="false" />
            </label>
            <label>
              变更原因
              <input v-model="reason" maxlength="2000" />
            </label>
          </fieldset>
          <div class="actions">
            <button :disabled="busy || conflict" @click="saveTemplate">
              保存模板草稿
            </button>
            <button
              :disabled="busy"
              @click="
                parseRules();
                preview = !preview;
              "
            >
              预览定义
            </button>
            <button
              v-if="editing"
              :disabled="busy || conflict"
              @click="templateAction('publish')"
            >
              发布保存的草稿
            </button>
            <button
              v-if="editing"
              :disabled="busy || conflict"
              @click="templateAction(editing.enabled ? 'disable' : 'enable')"
            >
              {{ editing.enabled ? '停用' : '启用' }}
            </button>
          </div>
          <div v-if="preview">
            <h3>录入预览（不保存）</h3>
            <label v-for="f in adminDefinition.fields" :key="f.key">
              {{ f.label }}{{ f.required ? ' *' : '' }}
              <textarea v-if="f.type === 'MULTI_LINE'" />
              <select v-else-if="f.type === 'SELECT'">
                <option v-for="o in f.options" :key="o">{{ o }}</option>
              </select>
              <input
                v-else
                :type="
                  f.type === 'ATTACHMENT'
                    ? 'file'
                    : f.type === 'DATE'
                      ? 'date'
                      : 'text'
                "
              />
            </label>
            <ol>
              <li v-for="n in adminDefinition.nodes" :key="n.key">
                {{ n.name }} ·
                {{ n.kind === 'USER' ? n.userId : '申请人部门负责人' }}
              </li>
            </ol>
          </div>
        </section>
      </div>
    </template>
    <section
      v-if="busy || errors.length || message || conflict || queue?.unresolved"
      class="feedback"
      aria-live="polite"
    >
      <p v-if="busy" role="status">处理中，请勿重复操作…</p>
      <ul v-if="errors.length" role="alert">
        <li v-for="e in errors" :key="e">{{ e }}</li>
      </ul>
      <p>{{ message }}</p>
      <button v-if="queue?.unresolved" :disabled="busy" @click="retry">
        使用原请求键重试未确认请求
      </button>
      <template v-if="conflict && tab !== 'admin'">
        <button :disabled="busy" @click="readConflict">
          读取服务器版本（保留输入）
        </button>
        <template v-if="serverCopy">
          <h3>服务器字段（请逐项对照）</h3>
          <pre>{{
            JSON.stringify(serverCopy.payload.formValues, null, 2)
          }}</pre>
          <button @click="acceptMerge">
            确认保留本地字段、采用服务器版本和附件
          </button>
        </template>
        <p v-if="tab === 'admin'">
          刷新只更新版本列表，不覆盖编辑输入。请打开服务器模板对照后重新手动填写，禁止自动重放。
        </p>
      </template>
      <template v-if="conflict && tab === 'admin'">
        <button :disabled="busy" @click="readAdminConflict">
          读取服务器模板与配置版本（保留输入）
        </button>
        <pre v-if="serverTemplate">{{
          JSON.stringify(serverTemplate, null, 2)
        }}</pre>
        <button
          v-if="serverConfigVersion"
          :disabled="busy"
          @click="mergeAdminConflict"
        >
          逐项对照后保留本地配置、采用服务器版本
        </button>
        <p>不会自动保存或覆盖；需确认后人工保存。</p>
      </template>
    </section>
  </main>
</template>
