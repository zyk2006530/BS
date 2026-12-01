<script setup lang="ts">
import { ref, onUnmounted, watch } from 'vue';
import { onShow, onHide } from '@dcloudio/uni-app';
import BusinessWorkspace from '../../components/BusinessWorkspace.vue';
import { onUnauthorized } from '../../api/client';
const workspace = ref<InstanceType<typeof BusinessWorkspace> | null>(null);
const area = ref('business'),
  accountId = ref(''),
  restricted = ref(false);
onShow(() => {
  if (area.value === 'business') workspace.value?.resume();
});
watch(area, (value) => {
  if (value === 'business') workspace.value?.resume();
  else workspace.value?.pause();
});
onHide(() => workspace.value?.pause());
onUnmounted(() => onUnauthorized(() => undefined));
onUnauthorized(() => clearAccount());
import {
  request,
  setToken,
  upload,
  previewFile,
  requestKey,
  ApiError,
} from '../../api/client';
import {
  copyDraftBody,
  VersionQueue,
  formErrors,
  formValues,
  requiredField,
  emptyDefinition,
  type Template,
  type Definition,
  type Application,
} from '../../api/templates';
const username = ref(''),
  password = ref(''),
  signedIn = ref(false),
  busy = ref(false),
  error = ref(''),
  message = ref(''),
  templates = ref<Template[]>([]),
  drafts = ref<Application[]>([]),
  selected = ref<Template | null>(null),
  definition = ref<Definition>(emptyDefinition()),
  app = ref<Application | null>(null),
  title = ref(''),
  remark = ref(''),
  values = ref<Record<string, string>>(formValues()),
  queue = ref<VersionQueue | null>(null),
  conflict = ref(false),
  serverCopy = ref<Application | null>(null);
async function action(work: () => Promise<void>) {
  if (busy.value) return;
  busy.value = true;
  error.value = '';
  message.value = '';
  try {
    await work();
  } catch (e) {
    error.value = e instanceof Error ? e.message : '操作失败';
    if (e instanceof ApiError && e.status === 409) {
      conflict.value = true;
      message.value = '版本冲突，输入已保留；不会自动覆盖服务器。';
    }
  } finally {
    busy.value = false;
  }
}
async function load() {
  templates.value = (await request<{ items: Template[] }>('/templates')).items;
  drafts.value = (
    await request<{ items: Application[] }>(
      '/applications?type=CUSTOM&view=mine&pageSize=100',
    )
  ).items;
}
function clearAccount(clearCache = true) {
  if (clearCache)
    for (const key of uni.getStorageInfoSync().keys)
      if (key.startsWith('approval.mobile.')) uni.removeStorageSync(key);
  workspace.value?.dispose();
  setToken('');
  signedIn.value = false;
  accountId.value = '';
  restricted.value = false;
  password.value = '';
  values.value = formValues();
  app.value = null;
  queue.value = null;
  selected.value = null;
  templates.value = [];
  drafts.value = [];
  definition.value = emptyDefinition();
  title.value = '';
  remark.value = '';
  conflict.value = false;
  serverCopy.value = null;
  pendingCreate = null;
  pendingCopy = null;
  pendingFiles.value = [];
  pendingBinding = false;
  message.value = '';
  error.value = '';
  area.value = 'business';
}
async function login() {
  await action(async () => {
    const result = await request<{ token: string; userId: string }>(
      '/native-auth/login',
      'POST',
      { username: username.value, password: password.value },
    );
    clearAccount(false);
    setToken(result.token);
    password.value = '';
    const identity = await request<{
      userId: string;
      status: string;
      mustChangePassword: boolean;
    }>('/profile');
    accountId.value = identity.userId;
    for (const key of uni.getStorageInfoSync().keys)
      if (
        key.startsWith('approval.mobile.') &&
        key !== `approval.mobile.${identity.userId}`
      )
        uni.removeStorageSync(key);
    restricted.value =
      identity.status !== 'ACTIVE' || identity.mustChangePassword;
    signedIn.value = true;
    if (!restricted.value) await load();
  });
}
async function logout() {
  await action(async () => {
    await request('/auth/logout', 'POST');
    clearAccount();
  });
}
function confirm(content: string): Promise<boolean> {
  return new Promise((resolve) =>
    uni.showModal({
      title: '请确认',
      content,
      success: (r) => resolve(r.confirm === true),
      fail: () => resolve(false),
    }),
  );
}
async function select(t: Template) {
  await action(async () => {
    if (
      pendingCreate ||
      pendingCopy ||
      pendingFiles.value.length ||
      queue.value?.unresolved
    )
      throw new Error('请先确认原未决写入');
    if (app.value && !(await confirm('关闭当前输入？未保存内容将丢失。')))
      return;
    definition.value = (
      await request<{ definition: Definition }>(
        `/templates/${t.id}/versions/${t.currentVersionId}`,
      )
    ).definition;
    selected.value = t;
    app.value = null;
    queue.value = null;
    title.value = '';
    remark.value = '';
    values.value = formValues();
    conflict.value = false;
  });
}
async function open(id: string) {
  await action(async () => {
    if (
      pendingCreate ||
      pendingCopy ||
      pendingFiles.value.length ||
      queue.value?.unresolved
    )
      throw new Error('请先确认原未决写入');
    if (app.value && !(await confirm('打开其他申请会丢失未保存输入，确定？')))
      return;
    const data = await request<Application & { templateId: string }>(
      `/applications/${id}`,
    );
    const t =
      templates.value.find((t) => t.id === data.templateId) ||
      templates.value.find(
        (t) => t.currentVersionId === data.templateVersionId,
      );
    const templateId = data.templateId ?? t?.id;
    if (!templateId) throw new Error('申请缺少模板标识');
    definition.value = (
      await request<{ definition: Definition }>(
        `/templates/${templateId}/versions/${data.templateVersionId}`,
      )
    ).definition;
    selected.value = t ?? null;
    app.value = data;
    queue.value = new VersionQueue(data.rowVersion);
    title.value = data.title;
    remark.value = data.remark;
    values.value = formValues(data.payload.formValues);
    conflict.value = false;
    serverCopy.value = null;
  });
}
let pendingCreate: {
  key: string;
  body: { type: string; templateVersionId: string };
} | null = null;
async function ensure() {
  if (app.value) return;
  if (!selected.value?.currentVersionId) throw new Error('请先选择模板');
  pendingCreate ??= {
    key: requestKey(),
    body: {
      type: 'CUSTOM',
      templateVersionId: selected.value.currentVersionId,
    },
  };
  try {
    app.value = await request<Application>(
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
  queue.value = new VersionQueue(app.value.rowVersion);
}
async function saveInternal() {
  const errors = formErrors(
    definition.value,
    values.value,
    app.value?.bindings ?? [],
    false,
  );
  if (errors.length) throw new Error(errors.join('；'));
  await ensure();
  const current = app.value!;
  const body = JSON.parse(
    JSON.stringify({
      title: title.value,
      remark: remark.value,
      payload: { formValues: values.value },
    }),
  );
  const data = await queue.value!.run(
    (v, k) =>
      request<Application>(
        `/applications/${current.id}/draft`,
        'PUT',
        { expectedVersion: v, ...body },
        k,
      ),
    requestKey(),
  );
  app.value = { ...current, ...data };
}
async function save() {
  await action(async () => {
    await saveInternal();
    message.value = '草稿已保存';
    await load();
  });
}
async function submit() {
  if (!(await confirm('提交后内容及附件冻结，确定进入顺序审批？'))) return;
  await action(async () => {
    if (pendingFiles.value.length)
      throw new Error('请先绑定所有已选附件或明确放弃');
    const errors = formErrors(
      definition.value,
      values.value,
      app.value?.bindings ?? [],
      true,
    );
    if (!title.value.trim()) errors.unshift('标题必填');
    if (errors.length) throw new Error(errors.join('；'));
    await saveInternal();
    const current = app.value!;
    const data = await queue.value!.run(
      (v, k) =>
        request<Application>(
          `/applications/${current.id}/submit`,
          'POST',
          { expectedVersion: v },
          k,
        ),
      requestKey(),
    );
    app.value = { ...current, ...data };
    message.value = `提交成功：${data.applicationNo ?? data.id}`;
    app.value = await request<Application>(`/applications/${current.id}`);
    await load();
  });
}
const pendingFiles = ref<{ path: string; fieldKey: string }[]>([]);
let pendingBinding = false;
async function processFiles() {
  await ensure();
  while (pendingFiles.value.length) {
    const item = pendingFiles.value[0]!;
    const file = await upload(item.path);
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
              fileId: file.fileId,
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
  message.value = '所有已选附件均已绑定';
}
async function attach(path: string, fieldKey: string) {
  pendingFiles.value.push({ path, fieldKey });
  await action(processFiles);
}
async function resumeFiles() {
  await action(processFiles);
}
async function discardFiles() {
  if (queue.value?.unresolved) return;
  if (await confirm('放弃未绑定的已选文件？已绑定附件不会删除。')) {
    pendingFiles.value = [];
    pendingBinding = false;
  }
}
function choose(fieldKey: string) {
  uni.showActionSheet({
    itemList: ['拍照 / 从相册选择', '选择文件（含PDF）'],
    success(r) {
      if (r.tapIndex === 0)
        uni.chooseImage({
          count: 1,
          sourceType: ['camera', 'album'],
          success: (r) => {
            const path = r.tempFilePaths[0];
            if (path) void attach(path, fieldKey);
          },
          fail() {
            error.value = '未取得相机/相册权限，可改用选择文件。';
          },
        });
      else
        uni.chooseMessageFile({
          count: 1,
          type: 'file',
          extension: ['jpg', 'jpeg', 'png', 'pdf'],
          success: (r) => {
            const path = r.tempFiles[0]?.path;
            if (path) void attach(path, fieldKey);
          },
          fail() {
            error.value = '未选择文件；输入仍保留。';
          },
        });
    },
  });
}
async function remove(id: string) {
  await action(async () => {
    const current = app.value!;
    await queue.value!.run(
      (v, k) =>
        request<{ rowVersion: string }>(
          `/applications/${current.id}/bindings/${id}`,
          'DELETE',
          { expectedVersion: v },
          k,
        ),
      requestKey(),
    );
    app.value = await request<Application>(`/applications/${current.id}`);
  });
}
async function refreshConflict() {
  await action(async () => {
    if (app.value)
      serverCopy.value = await request<Application>(
        `/applications/${app.value.id}`,
      );
  });
}
async function merge() {
  if (
    !serverCopy.value ||
    !(await confirm(
      '已逐项对照？保留本地字段，采用服务器附件及版本；之后仍需手动保存。',
    ))
  )
    return;
  app.value = serverCopy.value;
  queue.value = new VersionQueue(app.value.rowVersion);
  serverCopy.value = null;
  conflict.value = false;
  message.value = '请检查字段与附件后手动保存';
}
async function retry() {
  await action(async () => {
    await queue.value?.retry();
    if (pendingBinding) {
      pendingFiles.value.shift();
      pendingBinding = false;
    }
    if (app.value)
      app.value = await request<Application>(`/applications/${app.value.id}`);
    message.value = '原请求已确认，输入仍保留';
  });
}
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
    error.value = '没有可用发布版本';
    return;
  }
  if (
    !pendingCopy &&
    !(await confirm(
      newest && target !== source.templateVersionId
        ? '确认改用新版模板？仅同字段标识及类型的值和附件可复制，其他将丢弃；源申请不变。'
        : '复制为新草稿？源申请不变，请重新检查后提交。',
    ))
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
    message.value = '已复制新草稿，请检查字段和附件后提交';
    await load();
  });
}
function pick(
  key: string,
  options: string[] | undefined,
  event: { detail: { value: string | number } },
) {
  values.value[key] = options?.[Number(event.detail.value)] ?? '';
}
</script>
<template>
  <view class="page">
    <text class="title">企业审批</text>
    <text class="paragraph">采购 · 差旅 · 报销 · 自定义申请</text>
    <view v-if="!signedIn" class="card">
      <text class="heading">账户登录</text>
      <input v-model="username" placeholder="用户名" :disabled="busy" />
      <input v-model="password" password placeholder="密码" :disabled="busy" />
      <button :disabled="busy" @click="login">登录</button>
    </view>
    <template v-else>
      <view class="toolbar">
        <button :disabled="busy" @click="area = 'business'">
          业务 / 待办 / 通知 / 资料
        </button>
        <button
          :disabled="busy || restricted"
          @click="
            area = 'custom';
            action(load);
          "
        >
          自定义申请
        </button>
        <button :disabled="busy" @click="logout">退出</button>
      </view>
      <BusinessWorkspace
        v-show="area === 'business'"
        ref="workspace"
        :account-id="accountId"
        :restricted="restricted"
        @expired="clearAccount"
        @custom="
          area = 'custom';
          action(load);
        "
      />
      <template v-if="!restricted">
        <view v-show="area === 'custom'">
          <view class="card">
            <text class="heading">可用模板</text>
            <text v-if="!templates.length" class="paragraph">暂无适用模板</text>
            <button
              v-for="t in templates"
              :key="t.id"
              :disabled="busy"
              @click="select(t)"
            >
              {{ t.name }}
            </button>
            <text class="heading">我的申请 / 恢复草稿</text>
            <text v-if="!drafts.length" class="paragraph">暂无申请</text>
            <button
              v-for="d in drafts"
              :key="d.id"
              :disabled="busy"
              @click="open(d.id)"
            >
              {{ d.title || '未命名草稿' }} · {{ d.status }}
            </button>
          </view>
          <view v-if="selected || app" class="card">
            <text class="heading">{{ selected?.name || '已存模板' }}</text>
            <text class="paragraph">
              发布定义
              {{
                app?.templateVersionId ?? selected?.currentVersionId
              }}，不自动升级旧草稿。
            </text>
            <text v-if="app && app.status !== 'DRAFT'" class="paragraph">
              状态：{{ app.status }}（只读）
            </text>
            <view v-if="app && ['REJECTED', 'WITHDRAWN'].includes(app.status)">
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
            </view>
            <view class="field">
              <text>标题</text>
              <input
                v-model="title"
                :disabled="
                  busy ||
                  conflict ||
                  !!queue?.unresolved ||
                  (!!app && app.status !== 'DRAFT')
                "
                maxlength="200"
              />
            </view>
            <view v-for="f in definition.fields" :key="f.key" class="field">
              <text>
                {{ f.label
                }}{{ requiredField(f, definition, values) ? '（必填）' : '' }}
              </text>
              <textarea
                v-if="f.type === 'MULTI_LINE'"
                v-model="values[f.key]"
                :disabled="
                  busy ||
                  conflict ||
                  !!queue?.unresolved ||
                  (!!app && app.status !== 'DRAFT')
                "
                :maxlength="f.maxLength ?? 2000"
                auto-height
              />
              <picker
                v-else-if="f.type === 'SELECT'"
                :range="f.options"
                :disabled="
                  busy ||
                  conflict ||
                  !!queue?.unresolved ||
                  (!!app && app.status !== 'DRAFT')
                "
                @change="pick(f.key, f.options, $event)"
              >
                <view class="picker">{{ values[f.key] || '请选择' }}</view>
              </picker>
              <picker
                v-else-if="f.type === 'DATE'"
                mode="date"
                :value="values[f.key]"
                :disabled="
                  busy ||
                  conflict ||
                  !!queue?.unresolved ||
                  (!!app && app.status !== 'DRAFT')
                "
                @change="values[f.key] = $event.detail.value"
              >
                <view class="picker">{{ values[f.key] || '请选择日期' }}</view>
              </picker>
              <template v-else-if="f.type === 'ATTACHMENT'">
                <button
                  :disabled="
                    busy ||
                    conflict ||
                    !!queue?.unresolved ||
                    (!!app && app.status !== 'DRAFT')
                  "
                  @click="choose(f.key)"
                >
                  拍照 / 选择附件
                </button>
                <view
                  v-for="b in app?.bindings.filter((b) => b.fieldKey === f.key)"
                  :key="b.id ?? b.bindingId"
                  class="binding"
                >
                  <button
                    :disabled="busy"
                    @click="previewFile(b.fileId, app!.id)"
                  >
                    预览 {{ b.originalName ?? b.fileId }}
                  </button>
                  <button
                    v-if="app?.status === 'DRAFT'"
                    :disabled="busy || conflict || !!queue?.unresolved"
                    @click="remove((b.id ?? b.bindingId)!)"
                  >
                    移除
                  </button>
                </view>
                <text class="hint">仅 JPEG / PNG / PDF，绑定完成才可提交</text>
              </template>
              <input
                v-else
                v-model="values[f.key]"
                type="text"
                :disabled="
                  busy ||
                  conflict ||
                  !!queue?.unresolved ||
                  (!!app && app.status !== 'DRAFT')
                "
                :maxlength="f.maxLength ?? 2000"
              />
              <text v-if="f.type === 'NUMBER'" class="hint">
                最多
                {{ f.precision ?? (f.numericKind === 'MONEY' ? 2 : 6) }}
                位小数，范围 {{ f.min ?? '不限' }} — {{ f.max ?? '不限' }}
              </text>
            </view>
            <view class="field">
              <text>备注</text>
              <textarea
                v-model="remark"
                :disabled="
                  busy ||
                  conflict ||
                  !!queue?.unresolved ||
                  (!!app && app.status !== 'DRAFT')
                "
                maxlength="2000"
                auto-height
              />
            </view>
            <view v-if="pendingFiles.length">
              <text class="paragraph">
                还有 {{ pendingFiles.length }} 个已选文件未完成绑定，不能提交。
              </text>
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
            </view>
            <view v-if="!app || app.status === 'DRAFT'" class="toolbar">
              <button
                :disabled="busy || conflict || !!queue?.unresolved"
                @click="save"
              >
                保存草稿
              </button>
              <button
                :disabled="busy || conflict || !!queue?.unresolved"
                @click="submit"
              >
                保存并提交
              </button>
            </view>
          </view>
        </view>
      </template>
    </template>
    <view
      v-if="busy || error || message || conflict || queue?.unresolved"
      class="card"
    >
      <text v-if="busy" class="paragraph">正在处理，请勿重复操作…</text>
      <text v-if="error" class="error">{{ error }}</text>
      <text class="paragraph">{{ message }}</text>
      <button v-if="queue?.unresolved" :disabled="busy" @click="retry">
        原请求键重试未确认请求
      </button>
      <button v-if="conflict" :disabled="busy" @click="refreshConflict">
        读取服务器版本，保留输入
      </button>
      <template v-if="serverCopy">
        <text class="paragraph">
          服务器字段（逐项对照）：{{
            JSON.stringify(serverCopy.payload.formValues)
          }}
        </text>
        <button @click="merge">确认保留本地字段并采用服务器版本 / 附件</button>
      </template>
    </view>
  </view>
</template>
<style scoped>
.page {
  padding: 16px;
  padding-bottom: calc(24px + env(safe-area-inset-bottom));
  overflow-wrap: anywhere;
  font-size: 16px;
}
.title {
  display: block;
  font-size: 26px;
  font-weight: 700;
  margin: 12px 0;
}
.heading {
  display: block;
  font-size: 20px;
  font-weight: 700;
  margin: 12px 0;
}
.paragraph,
.hint,
.error {
  display: block;
  margin: 12px 0;
  word-break: break-all;
}
.hint {
  font-size: 14px;
  color: #4c6178;
}
.error {
  color: #a02816;
}
.card {
  background: white;
  border: 1px solid #c9d5df;
  border-radius: 12px;
  padding: 16px;
  margin: 16px 0;
  min-width: 0;
}
.field {
  margin: 20px 0;
}
.field > text {
  display: block;
  margin-bottom: 8px;
}
input,
textarea,
.picker {
  box-sizing: border-box;
  width: 100%;
  min-height: 48px;
  border: 1px solid #94a7ba;
  border-radius: 6px;
  padding: 10px;
  font-size: 16px;
  background: #fff;
  margin: 10px 0;
}
textarea {
  min-height: 96px;
}
.toolbar {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
}
.toolbar button {
  flex: 1;
  min-width: 100px;
}
button {
  min-height: 44px;
  font-size: 16px;
  margin-top: 12px;
  background: #174d7b;
  color: white;
}
button[disabled] {
  background: #9aabba;
  color: white;
}
.binding {
  border-left: 3px solid #94a7ba;
  padding-left: 10px;
}
</style>
