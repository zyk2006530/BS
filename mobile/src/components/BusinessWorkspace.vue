<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import {
  ApiError,
  request,
  upload,
  previewFile,
  requestKey,
} from '../api/client';
import {
  DraftWrites,
  applyMerge,
  clone,
  initialPayload,
  mergeChoices,
  newRow,
  rowExists,
  type BusinessApplication,
  type Payload,
  type Row,
  type MergeChoice,
  type WriteIntent,
  type Binding,
} from '../api/business';
const props = defineProps<{ accountId: string; restricted?: boolean }>();
const emit = defineEmits<{ expired: []; custom: [] }>();
const busy = ref(false),
  error = ref(''),
  message = ref(''),
  section = ref('mine');
const rows = ref<BusinessApplication[]>([]),
  total = ref('0'),
  page = ref(1);
const keyword = ref(''),
  typeFilter = ref(''),
  statusFilter = ref('');
const app = ref<BusinessApplication | null>(null),
  title = ref(''),
  remark = ref(''),
  payload = ref<Payload>({}),
  opinion = ref('');
const queue = ref<DraftWrites | null>(null),
  choices = ref<MergeChoice[]>([]),
  server = ref<BusinessApplication | null>(null),
  conflict = ref(false),
  preview = ref<unknown>(null);
const notifications = ref<
    { id: string; applicationId: string; summary: string; readAt: string }[]
  >([]),
  boundary = ref(''),
  unread = ref('0');
const statistics = ref<unknown>(null),
  scope = ref('PERSONAL'),
  departmentId = ref(''),
  submittedFrom = ref(''),
  submittedTo = ref('');
const profile = ref<{
    name: string;
    email: string;
    status: string;
    mustChangePassword: boolean;
    rowVersion: string;
    configVersion: string;
  } | null>(null),
  oldPassword = ref(''),
  newPassword = ref(''),
  requestedDepartmentId = ref('');
interface SelectedFile {
  id: string;
  path: string;
  name: string;
  key?: string;
  purpose: string;
  receiptNumber: string;
  state: string;
  fileId?: string;
}
const files = ref<SelectedFile[]>([]),
  receiptNumber = ref('');
const editable = computed(
  () =>
    app.value?.status === 'DRAFT' &&
    !conflict.value &&
    !queue.value?.pending &&
    !queue.value?.blocked,
);
const storageKey = computed(() => `approval.mobile.${props.accountId}`);
const scalarKeys = computed(() =>
  Object.keys(payload.value).filter((k) => !Array.isArray(payload.value[k])),
);
const sets = computed(() =>
  Object.keys(payload.value).filter((k) => Array.isArray(payload.value[k])),
);
const labels: Record<string, string> = {
  reason: '采购原因',
  expectedDate: '到货日期 YYYY-MM-DD',
  project: '部门或项目',
  budget: '预算（两位小数）',
  freightAmount: '运费',
  otherAmount: '其他费用',
  otherReason: '其他费用说明',
  selectedQuoteKey: '拟选报价行键（复制报价卡片行键）',
  selectionReason: '选用理由',
  singleSourceReason: '单一来源原因',
  nonLowestReason: '非最低价理由',
  origin: '出发地',
  destination: '目的地',
  startAt: '开始时间（完整 UTC 时间，如 2026-12-01T01:00:00Z）',
  endAt: '结束时间（完整 UTC 时间，带 Z）',
  purpose: '用途/目的',
  companions: '同行人员',
  transport: '交通 TRAIN/PLANE/BUS/CAR/OTHER',
  transportOtherReason: '其他交通说明',
  description: '报销说明',
  relatedApplicationId: '本人已通过采购/差旅 ID',
  independentReason: '无关联独立报销说明',
  name: '名称',
  specification: '规格',
  quantity: '数量（最多三位小数）',
  unit: '单位',
  unitPrice: '含税单价',
  supplier: '供应商',
  quoteDate: '报价日期 YYYY-MM-DD',
  total: '整单报价金额',
  sourceType: '来源 OFFLINE/ONLINE',
  purchaseUrl: '线上链接（不自动抓取）',
  basisText: '报价文字依据',
  type: '费用类型 TRANSPORT/ACCOMMODATION/MEALS/OFFICE/OTHER',
  expenseDate: '费用日期 YYYY-MM-DD',
  amount: '金额（两位小数）',
  noReceiptReason: '无票原因',
};
const enums: Record<string, string[]> = {
  transport: ['TRAIN', 'PLANE', 'CAR', 'BUS', 'SHIP', 'OTHER'],
  sourceType: ['OFFLINE', 'ONLINE'],
  type: ['TRANSPORT', 'ACCOMMODATION', 'MEALS', 'OFFICE', 'OTHER'],
};
const options = (key: string) => enums[key] ?? [];
function pick(target: Record<string, unknown>, field: string, event: unknown) {
  target[field] =
    options(field)[
      Number((event as unknown as { detail: { value: string } }).detail.value)
    ] ?? '';
}
const label = (key: string) => labels[key] ?? key;
const text = (value: unknown) => JSON.stringify(value, null, 2);
const query = (values: Record<string, string>) =>
  Object.entries(values)
    .filter(([, v]) => v)
    .map(([k, v]) => `${encodeURIComponent(k)}=${encodeURIComponent(v)}`)
    .join('&');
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
async function action(work: () => Promise<void>) {
  if (busy.value) return;
  busy.value = true;
  error.value = '';
  message.value = '';
  try {
    await work();
  } catch (e) {
    error.value = e instanceof Error ? e.message : '操作失败';
    if (e instanceof ApiError && e.status === 401) emit('expired');
    if (e instanceof ApiError && e.status === 409) {
      conflict.value = true;
      message.value = '409：输入及意见已保留；停止写入，不自动重放。';
    }
  } finally {
    busy.value = false;
  }
}
function body() {
  return clone({
    title: title.value,
    remark: remark.value,
    payload: payload.value,
  });
}
let alive = true;
function remember() {
  if (!alive || !props.accountId) return;
  if (!app.value && !queue.value?.pending) return;
  uni.setStorageSync(storageKey.value, {
    appId: app.value?.id ?? '',
    ...body(),
    pending: queue.value?.pending ?? null,
    files: files.value,
  });
}
function makeQueue(version: string, pending: WriteIntent | null = null) {
  queue.value = new DraftWrites(version, remember, pending);
}
watch([title, remark, payload, files], remember, { deep: true });
async function loadList() {
  const path =
    section.value === 'tasks'
      ? '/tasks'
      : section.value === 'handled'
        ? '/handled'
        : '/applications';
  const data = await request<{ items: BusinessApplication[]; total: string }>(
    `${path}?${query({ page: String(page.value), pageSize: '20', view: section.value === 'authorized' ? 'authorized' : 'mine', keyword: keyword.value, type: typeFilter.value, status: statusFilter.value })}`,
  );
  rows.value = data.items;
  total.value = data.total;
}
async function loadSection() {
  if (section.value === 'notifications') {
    const data = await request<{
      items: typeof notifications.value;
      readBoundary: string;
    }>('/notifications?page=1&pageSize=100');
    notifications.value = data.items;
    boundary.value = data.readBoundary;
  } else if (section.value === 'statistics') {
    statistics.value = null;
    statistics.value = await request(
      `/statistics?${query({ scope: scope.value, departmentId: departmentId.value, submittedFrom: submittedFrom.value, submittedTo: submittedTo.value })}`,
    );
  } else if (section.value === 'profile')
    profile.value = await request('/profile');
  else await loadList();
}
async function switchSection(next: string) {
  if (props.restricted && next !== 'profile') {
    error.value = '本账号仅可办理资料、确认结果及改密';
    return;
  }
  section.value = next;
  page.value = 1;
  await action(loadSection);
}
function unresolved() {
  return (
    !!queue.value?.pending ||
    files.value.some((f) => !['bound', 'discarded'].includes(f.state))
  );
}
async function open(id: string, force = false) {
  if (!force && unresolved()) throw new Error('请先确认原未决请求及已选文件');
  if (
    !force &&
    app.value &&
    !(await confirm('打开申请前请保存当前输入。确定切换？'))
  )
    return;
  const data = await request<BusinessApplication>(`/applications/${id}`);
  if (data.type === 'CUSTOM' && data.status === 'DRAFT') {
    emit('custom');
    message.value = '请在保留的自定义申请页面选择该草稿';
    return;
  }
  app.value = data;
  title.value = data.title;
  remark.value = data.remark;
  payload.value = clone(data.payload ?? {});
  opinion.value = '';
  files.value = [];
  makeQueue(data.rowVersion);
  conflict.value = false;
  choices.value = [];
  preview.value = null;
  if (data.status !== 'DRAFT')
    app.value = {
      ...data,
      ...(await request<Partial<BusinessApplication>>(
        `/applications/${id}/workflow`,
      )),
    };
  remember();
}
async function create(type: string) {
  if (unresolved()) throw new Error('请先恢复原请求并处理全部文件');
  if (app.value && !(await confirm('创建新草稿前请保存当前输入，确定？')))
    return;
  app.value = null;
  title.value = '';
  remark.value = '';
  payload.value = initialPayload(type);
  files.value = [];
  makeQueue('1');
  const data = await queue.value!.run<BusinessApplication>(
    '/applications',
    'POST',
    { type },
    false,
  );
  app.value = data;
  makeQueue(data.rowVersion);
  remember();
  await loadList();
}
async function save() {
  const data = await queue.value!.run<BusinessApplication>(
    `/applications/${app.value!.id}/draft`,
    'PUT',
    body(),
  );
  app.value = { ...app.value!, ...data };
  preview.value = null;
  remember();
  message.value = '草稿已保存';
}
async function refreshBindings() {
  app.value = await request<BusinessApplication>(
    `/applications/${app.value!.id}`,
  );
  remember();
}
async function retry() {
  const intent = queue.value!.pending!;
  const result = await queue.value!.retry<BusinessApplication>();
  if (intent.method === 'DELETE' && !intent.path.includes('/bindings/')) {
    app.value = null;
    queue.value = null;
    uni.removeStorageSync(storageKey.value);
    await loadList();
    return;
  }
  if (!app.value && result.id) app.value = result;
  if (intent.path.endsWith('/bindings'))
    for (const f of files.value)
      if (f.fileId === intent.body.fileId) f.state = 'bound';
  if (app.value) await refreshBindings();
  if (app.value?.status === 'DRAFT') {
    server.value = app.value;
    choices.value = mergeChoices(body(), app.value);
    conflict.value = true;
  }
  message.value = '原键原正文结果已确认；逐项确认本机与服务器差异后才可继续。';
}
async function restore() {
  const saved = uni.getStorageSync(storageKey.value) as
    | {
        appId: string;
        title: string;
        remark: string;
        payload: Payload;
        pending: WriteIntent | null;
        files: SelectedFile[];
      }
    | undefined;
  if (!saved) throw new Error('本账号没有本机输入');
  if (unresolved()) throw new Error('当前有未决写入，先恢复原请求');
  const data = saved.appId
    ? await request<BusinessApplication>(`/applications/${saved.appId}`)
    : null;
  app.value = data;
  title.value = saved.title;
  remark.value = saved.remark;
  payload.value = saved.payload;
  files.value = saved.files ?? [];
  makeQueue(data?.rowVersion ?? '1', saved.pending);
  if (saved.pending) {
    message.value = '先原键恢复请求，再读取服务器逐项合并；不会自动覆盖。';
    return;
  }
  if (data?.status === 'DRAFT') {
    server.value = data;
    choices.value = mergeChoices(body(), data);
    conflict.value = true;
  } else message.value = '服务器已非草稿，本机输入只读保留，不能覆盖历史。';
}
async function readConflict() {
  if (!app.value) return;
  server.value = await request<BusinessApplication>(
    `/applications/${app.value.id}`,
  );
  if (server.value.status !== 'DRAFT') {
    message.value = '服务器已非草稿；保留输入意见，禁止覆盖。';
    return;
  }
  choices.value = mergeChoices(body(), server.value);
}
function merge() {
  if (!server.value || server.value.status !== 'DRAFT') return;
  const merged = applyMerge(choices.value);
  title.value = merged.title;
  remark.value = merged.remark;
  payload.value = merged.payload;
  app.value = server.value;
  makeQueue(server.value.rowVersion);
  conflict.value = false;
  choices.value = [];
  remember();
  message.value = '行键与附件已合并，尚未保存。请逐项核对。';
}
async function submit() {
  if (!queue.value?.ready || unresolved())
    throw new Error('队列清空且全部文件绑定成功后才可提交');
  if (!(await confirm('提交后正文和附件冻结，服务端重新解析路线。确定提交？')))
    return;
  await save();
  const id = app.value!.id;
  const data = await queue.value!.run<BusinessApplication>(
    `/applications/${id}/submit`,
    'POST',
    {},
  );
  await open(id, true);
  uni.removeStorageSync(storageKey.value);
  message.value = `提交成功：${data.applicationNo ?? id}`;
  await loadList();
}
async function removeDraft() {
  if (unresolved()) throw new Error('请先处理原请求及文件');
  if (!(await confirm('删除本人草稿及本单绑定？不删除共享文件。'))) return;
  await queue.value!.run(`/applications/${app.value!.id}`, 'DELETE', {});
  app.value = null;
  queue.value = null;
  files.value = [];
  uni.removeStorageSync(storageKey.value);
  await loadList();
}
async function previewRoute() {
  await save();
  preview.value = await request(
    `/applications/${app.value!.id}/preview-route`,
    'POST',
    { expectedVersion: queue.value!.version },
  );
}
async function act(kind: string) {
  if (kind === 'REJECT' && !opinion.value.trim())
    throw new Error('驳回必须填写理由');
  if (!(await confirm(`确定执行 ${kind}？`))) return;
  const id = app.value!.id;
  const path =
    kind === 'WITHDRAW'
      ? `/applications/${id}/withdraw`
      : app.value?.currentNode?.id
        ? `/tasks/${app.value.currentNode.id}/${kind.toLowerCase()}`
        : '';
  if (!path) throw new Error('无当前节点，请刷新');
  await queue.value!.run(path, 'POST', { opinion: opinion.value });
  await open(id, true);
  await loadList();
  message.value = '办理成功';
}
function setNoReceipt(row: Row, event: unknown) {
  row.noReceipt = (
    event as unknown as { detail: { value: boolean } }
  ).detail.value;
}
function getRows(set: string) {
  return payload.value[set] as Row[];
}
function addRow(set: string) {
  getRows(set).push(
    newRow(
      set === 'quotes'
        ? 'quotes'
        : app.value?.type === 'REIMBURSEMENT'
          ? 'expense'
          : 'item',
    ),
  );
}
async function removeRow(set: string, row: Row) {
  if (
    !(await confirm(
      '删除此行？保存时服务端解绑此行附件，其余行及共享文件保留。',
    ))
  )
    return;
  payload.value[set] = getRows(set).filter(
    (r) => r.clientKey !== row.clientKey,
  );
  for (const f of files.value)
    if (f.key === row.clientKey && f.state !== 'bound') f.state = 'discarded';
}
async function processFile(item: SelectedFile) {
  const owner = app.value!.id,
    ownerQueue = queue.value!;
  const valid = () =>
    alive &&
    app.value?.id === owner &&
    queue.value === ownerQueue &&
    files.value.includes(item) &&
    item.state !== 'discarded' &&
    rowExists(payload.value, item.key);
  try {
    if (!item.fileId) {
      item.state = 'uploading';
      item.fileId = (await upload(item.path)).fileId;
    }
    if (!valid()) {
      item.state = 'discarded';
      return;
    }
    item.state = 'binding';
    await ownerQueue.run(
      `/applications/${owner}/bindings`,
      'POST',
      {
        fileId: item.fileId,
        purpose: item.purpose,
        ...(item.key ? { draftTargetKey: item.key } : {}),
        ...(item.purpose === 'EXPENSE_RECEIPT'
          ? { receiptNumber: item.receiptNumber }
          : {}),
      },
      true,
      valid,
    );
    if (valid()) {
      item.state = 'bound';
      await refreshBindings();
    }
  } catch (e) {
    item.state = ownerQueue.pending ? 'uncertain' : 'failed';
    error.value = e instanceof Error ? e.message : '上传失败';
    if (e instanceof ApiError && e.status === 409) conflict.value = true;
    if (e instanceof ApiError && e.status === 401) emit('expired');
  }
  remember();
}
function choose(purpose: string, key?: string, camera = false) {
  const accept = async (selected: { path: string; name?: string }[]) => {
    const batch = selected.map((f) => ({
      id: requestKey(),
      path: f.path,
      name: f.name ?? '相机照片',
      key,
      purpose,
      receiptNumber: receiptNumber.value,
      state: 'selected',
    }));
    files.value.push(...batch);
    await action(async () => {
      await save();
      await Promise.all(batch.map(processFile));
    });
  };
  if (camera)
    uni.chooseImage({
      count: 9,
      sourceType: ['camera', 'album'],
      success: (r) => {
        void accept(
          (Array.isArray(r.tempFilePaths)
            ? r.tempFilePaths
            : [r.tempFilePaths]
          ).map((path: string) => ({ path })),
        );
      },
      fail: () => {
        error.value = '相机/相册权限被拒绝或取消，可改用选择文件。';
      },
    });
  else
    uni.chooseMessageFile({
      count: 9,
      type: 'file',
      extension: ['jpg', 'jpeg', 'png', 'pdf'],
      success: (r) => {
        void accept(r.tempFiles);
      },
      fail: () => {
        error.value = '文件选择取消或失败，输入保留。';
      },
    });
}
async function unbind(b: Binding) {
  if (!(await confirm('仅解绑本单附件，确定？'))) return;
  await queue.value!.run(
    `/applications/${app.value!.id}/bindings/${b.id}`,
    'DELETE',
    {},
  );
  await refreshBindings();
}
async function markRead(id?: string) {
  if (
    !id &&
    !(await confirm('仅标记当前签名边界前通知，后到消息保持未读。确定？'))
  )
    return;
  await request(
    id ? `/notifications/${id}/read` : '/notifications/read-all',
    'POST',
    id ? {} : { readBoundary: boundary.value },
  );
  await loadSection();
}
async function saveProfile() {
  const p = profile.value!;
  const result = await request<{ rowVersion: string }>('/profile', 'PUT', {
    expectedVersion: p.rowVersion,
    name: p.name,
    email: p.email,
  });
  p.rowVersion = result.rowVersion;
  message.value = '资料已保存';
}
async function changePassword() {
  if (!(await confirm('改密撤销全部会话，需重新登录，确定？'))) return;
  await request('/profile/password', 'POST', {
    oldPassword: oldPassword.value,
    newPassword: newPassword.value,
  });
  oldPassword.value = '';
  newPassword.value = '';
  emit('expired');
}
async function reapply() {
  await request('/profile/confirmation-request', 'POST', {
    expectedVersion: profile.value!.rowVersion,
    expectedConfigVersion: profile.value!.configVersion,
    requestedDepartmentId: requestedDepartmentId.value,
  });
  await loadSection();
}
let timer: ReturnType<typeof globalThis.setTimeout> | undefined,
  visible = true,
  delay = 10000,
  digest = '',
  inboxRevision = '',
  epoch = 0;
async function sync(generation: number) {
  if (!visible || generation !== epoch || !alive) return;
  try {
    const data = await request<{
      unreadCount: string;
      taskDigest: string;
      inboxRevision: string;
      notificationChanged: boolean;
    }>(`/notification-sync?${query({ inboxRevision })}`);
    if (!visible || generation !== epoch || !alive) return;
    unread.value = data.unreadCount;
    inboxRevision = data.inboxRevision;
    if (
      data.notificationChanged &&
      section.value === 'notifications' &&
      !busy.value
    )
      await loadSection();
    if (
      digest &&
      digest !== data.taskDigest &&
      ['tasks', 'handled'].includes(section.value) &&
      !busy.value
    )
      await loadList();
    digest = data.taskDigest;
    if (
      app.value?.status === 'IN_REVIEW' &&
      !busy.value &&
      !queue.value?.pending &&
      !opinion.value
    ) {
      const workflow = await request<Partial<BusinessApplication>>(
        `/applications/${app.value.id}/workflow`,
      );
      app.value = { ...app.value, ...workflow };
      makeQueue(app.value.rowVersion);
    }
    delay = 10000;
  } catch (e) {
    delay = Math.min(delay * 2, 60000);
    if (e instanceof ApiError && e.status === 401) emit('expired');
  } finally {
    if (visible && generation === epoch && alive)
      timer = globalThis.setTimeout(() => void sync(generation), delay);
  }
}
function pause() {
  epoch++;
  visible = false;
  if (timer) globalThis.clearTimeout(timer);
}
function dispose() {
  alive = false;
  pause();
}
function resume() {
  pause();
  visible = true;
  if (!props.restricted && alive) void sync(epoch);
}
defineExpose({ pause, resume, dispose });
onMounted(() => {
  if (props.restricted) section.value = 'profile';
  void action(loadSection);
  resume();
});
onUnmounted(dispose);
</script>

<template>
  <view class="workspace">
    <view class="card">
      <text class="heading">业务工作台 · 未读 {{ unread }}</text>
      <view class="buttons">
        <button
          v-for="item in [
            ['mine', '我的申请'],
            ['authorized', '可读申请'],
            ['tasks', '待办'],
            ['handled', '已办'],
            ['notifications', '通知'],
            ['statistics', '统计'],
            ['profile', '安全资料'],
          ]"
          :key="item[0]"
          :disabled="busy"
          @click="switchSection(item[0]!)"
        >
          {{ item[1] }}
        </button>
      </view>
      <button :disabled="busy" @click="action(loadSection)">
        刷新当前栏目
      </button>
      <text v-if="busy" class="hint">加载 / 处理中，请勿重复操作…</text>
      <text v-if="error" class="error">错误：{{ error }}</text>
      <text v-if="message" class="hint">{{ message }}</text>
    </view>
    <template
      v-if="['mine', 'authorized', 'tasks', 'handled'].includes(section)"
    >
      <view class="card">
        <text class="heading">申请列表（已办由服务端按单去重）</text>
        <input
          v-model="keyword"
          placeholder="编号或标题关键词"
          maxlength="100"
        />
        <input
          v-model="typeFilter"
          placeholder="类型：PURCHASE/TRAVEL/REIMBURSEMENT/CUSTOM"
        />
        <input
          v-model="statusFilter"
          placeholder="状态：DRAFT/IN_REVIEW/APPROVED/REJECTED/WITHDRAWN"
        />
        <button
          :disabled="busy"
          @click="
            page = 1;
            action(loadList);
          "
        >
          应用筛选
        </button>
        <text v-if="!rows.length && !busy" class="hint">
          暂无符合条件的申请（筛选已保留）
        </text>
        <button
          v-for="row in rows"
          :key="row.id"
          :disabled="busy"
          @click="action(() => open(row.id))"
        >
          {{ row.applicationNo || '草稿' }} · {{ row.title || '未命名' }} ·
          {{ row.status }}
        </button>
        <text class="hint">第 {{ page }} 页 · 共 {{ total }} 条</text>
        <view class="buttons">
          <button
            :disabled="busy || page === 1"
            @click="
              page--;
              action(loadList);
            "
          >
            上一页
          </button>
          <button
            :disabled="busy || page * 20 >= Number(total)"
            @click="
              page++;
              action(loadList);
            "
          >
            下一页
          </button>
        </view>
        <view class="buttons">
          <button :disabled="busy" @click="action(() => create('PURCHASE'))">
            新建采购
          </button>
          <button :disabled="busy" @click="action(() => create('TRAVEL'))">
            新建差旅
          </button>
          <button
            :disabled="busy"
            @click="action(() => create('REIMBURSEMENT'))"
          >
            新建报销
          </button>
        </view>
        <button :disabled="busy" @click="emit('custom')">
          自定义申请（本人实现）
        </button>
        <button :disabled="busy" @click="action(restore)">
          恢复本账号本机未提交输入
        </button>
      </view>
      <view v-if="app || queue?.pending" class="card">
        <text class="heading">
          {{ app?.type }} · {{ app?.applicationNo || '未提交草稿' }} ·
          {{ app?.status }}
        </text>
        <button v-if="queue?.pending" :disabled="busy" @click="action(retry)">
          原键原正文恢复未决请求（不自动重发）
        </button>
        <button v-if="conflict" :disabled="busy" @click="action(readConflict)">
          读取服务器差异（保留输入和意见）
        </button>
        <view v-for="choice in choices" :key="choice.path" class="row-card">
          <text class="hint">{{ choice.path }}</text>
          <text class="hint">本机：{{ text(choice.local) }}</text>
          <text class="hint">服务器：{{ text(choice.server) }}</text>
          <view class="buttons">
            <button @click="choice.choice = 'local'">
              {{ choice.choice === 'local' ? '✓ ' : '' }}选本机
            </button>
            <button @click="choice.choice = 'server'">
              {{ choice.choice === 'server' ? '✓ ' : '' }}选服务器
            </button>
          </view>
        </view>
        <button
          v-if="choices.length"
          :disabled="busy || choices.some((c) => !c.choice)"
          @click="action(async () => merge())"
        >
          确认逐项合并（不会删除服务器行）
        </button>
        <template v-if="app">
          <text>标题</text>
          <input
            v-model="title"
            :disabled="!editable || busy"
            maxlength="200"
          />
          <text>备注</text>
          <textarea
            v-model="remark"
            :disabled="!editable || busy"
            maxlength="2000"
            auto-height
          />
          <template v-if="app.status === 'DRAFT' && app.type !== 'CUSTOM'">
            <view v-for="key in scalarKeys" :key="key" class="field">
              <text>{{ label(key) }}</text>
              <picker
                v-if="options(key).length"
                :range="options(key)"
                :disabled="!editable || busy"
                @change="pick(payload, key, $event)"
              >
                <view class="select">{{ payload[key] || '请选择' }}</view>
              </picker>
              <input
                v-else
                v-model="payload[key]"
                :disabled="!editable || busy"
              />
            </view>
            <view v-for="set in sets" :key="set">
              <text class="heading">
                {{ set === 'quotes' ? '整单报价' : '明细 / 费用' }}
              </text>
              <view
                v-for="row in getRows(set)"
                :key="String(row.clientKey)"
                class="row-card"
              >
                <text class="hint" selectable>
                  稳定行键：{{ row.clientKey }}
                </text>
                <view
                  v-for="field in Object.keys(row).filter(
                    (k) => k !== 'clientKey' && k !== 'noReceipt',
                  )"
                  :key="field"
                  class="field"
                >
                  <text>{{ label(field) }}</text>
                  <picker
                    v-if="options(field).length"
                    :range="options(field)"
                    :disabled="!editable || busy"
                    @change="pick(row, field, $event)"
                  >
                    <view class="select">{{ row[field] || '请选择' }}</view>
                  </picker>
                  <input
                    v-else
                    v-model="row[field]"
                    :disabled="!editable || busy"
                  />
                </view>
                <view v-if="app.type === 'REIMBURSEMENT'">
                  <text>本行无票（有票与无票互斥；部分无票请拆行）</text>
                  <switch
                    :checked="row.noReceipt === true"
                    :disabled="!editable || busy"
                    @change="setNoReceipt(row, $event)"
                  />
                </view>
                <button
                  v-if="set === 'quotes'"
                  :disabled="!editable || busy"
                  @click="payload.selectedQuoteKey = String(row.clientKey)"
                >
                  {{
                    payload.selectedQuoteKey === row.clientKey
                      ? '当前拟选报价'
                      : '选此整单报价'
                  }}
                </button>
                <view class="buttons">
                  <button
                    :disabled="!editable || busy"
                    @click="action(() => removeRow(set, row))"
                  >
                    删除此行
                  </button>
                  <button
                    v-if="set === 'quotes' || app.type === 'REIMBURSEMENT'"
                    :disabled="!editable || busy"
                    @click="
                      choose(
                        set === 'quotes'
                          ? 'QUOTE_EVIDENCE'
                          : app.type === 'REIMBURSEMENT'
                            ? 'EXPENSE_RECEIPT'
                            : 'GENERAL',
                        String(row.clientKey),
                      )
                    "
                  >
                    选择行附件
                  </button>
                  <button
                    v-if="app.type === 'REIMBURSEMENT'"
                    :disabled="!editable || busy"
                    @click="
                      choose('EXPENSE_RECEIPT', String(row.clientKey), true)
                    "
                  >
                    拍摄本行票据
                  </button>
                </view>
              </view>
              <button :disabled="!editable || busy" @click="addRow(set)">
                新增{{ set === 'quotes' ? '报价' : '明细/费用' }}
              </button>
            </view>
            <text>下一批票据的票号（逐票保留，可分别选择）</text>
            <input v-model="receiptNumber" :disabled="busy || !editable" />
            <view class="buttons">
              <button :disabled="!editable || busy" @click="choose('GENERAL')">
                选择整单附件
              </button>
              <button
                :disabled="!editable || busy"
                @click="choose('GENERAL', undefined, true)"
              >
                拍照 / 相册
              </button>
            </view>
            <view v-for="file in files" :key="file.id" class="row-card">
              <text class="hint">
                {{ file.name }} · {{ file.state }} · 票号
                {{ file.receiptNumber }}
              </text>
              <button
                v-if="['failed', 'selected'].includes(file.state)"
                :disabled="busy || !!queue?.pending"
                @click="action(() => processFile(file))"
              >
                重试上传/绑定
              </button>
              <button
                v-if="
                  !['bound', 'uncertain', 'binding', 'uploading'].includes(
                    file.state,
                  )
                "
                :disabled="busy"
                @click="file.state = 'discarded'"
              >
                明确放弃此文件
              </button>
            </view>
          </template>
          <template v-else>
            <text class="heading">冻结正文 / 审批进度</text>
            <text class="json" selectable>
              {{ text(app.formSnapshot ?? app.payload) }}
            </text>
            <text class="json" selectable>{{ text(app.nodes) }}</text>
            <text class="json" selectable>{{ text(app.history) }}</text>
          </template>
          <view
            v-for="binding in app.bindings"
            :key="binding.id"
            class="row-card"
          >
            <text class="hint">
              {{ binding.originalName || binding.fileId }} ·
              {{ binding.receiptNumber }}
            </text>
            <button
              :disabled="busy"
              @click="previewFile(binding.fileId, app.id)"
            >
              授权预览附件
            </button>
            <button
              v-if="app.status === 'DRAFT'"
              :disabled="!editable || busy"
              @click="action(() => unbind(binding))"
            >
              解绑本单附件
            </button>
          </view>
          <text v-if="app.receiptWarnings?.hasWarning" class="warning">
            {{ app.receiptWarnings.message }}（非重复报销认定，不阻断）
          </text>
          <view
            v-if="app.status === 'DRAFT' && app.type !== 'CUSTOM'"
            class="buttons"
          >
            <button :disabled="!editable || busy" @click="action(save)">
              保存草稿
            </button>
            <button :disabled="!editable || busy" @click="action(previewRoute)">
              预计路线（保存后只读预览）
            </button>
            <button
              :disabled="!editable || busy || !queue?.ready"
              @click="action(submit)"
            >
              确认提交
            </button>
            <button :disabled="!editable || busy" @click="action(removeDraft)">
              删除草稿
            </button>
          </view>
          <text v-if="preview" class="json">
            预计路线，不锁定配置；提交重新解析：{{ text(preview) }}
          </text>
          <textarea
            v-if="app.status === 'IN_REVIEW'"
            v-model="opinion"
            placeholder="审批意见（驳回必填）；失败和409保留"
            maxlength="2000"
            auto-height
          />
          <view class="buttons">
            <button
              v-for="kind in (app.allowedActions ?? []).filter((k) =>
                ['APPROVE', 'REJECT', 'WITHDRAW'].includes(k),
              )"
              :key="kind"
              :disabled="busy || conflict || !queue?.ready"
              @click="action(() => act(kind))"
            >
              {{ kind }}
            </button>
          </view>
        </template>
      </view>
    </template>
    <view v-else-if="section === 'notifications'" class="card">
      <text class="heading">本人通知（跳转独立鉴权）</text>
      <button :disabled="busy || !boundary" @click="action(() => markRead())">
        签名边界内全部已读
      </button>
      <text v-if="!notifications.length" class="hint">暂无通知</text>
      <view v-for="n in notifications" :key="n.id" class="row-card">
        <text>{{ n.summary }} · {{ n.readAt ? '已读' : '未读' }}</text>
        <button :disabled="busy" @click="action(() => markRead(n.id))">
          标记已读
        </button>
        <button
          :disabled="busy"
          @click="
            section = 'mine';
            action(() => open(n.applicationId));
          "
        >
          打开申请（重新鉴权）
        </button>
      </view>
    </view>
    <view v-else-if="section === 'statistics'" class="card">
      <text class="heading">授权统计（不授予正文权限）</text>
      <input v-model="scope" placeholder="PERSONAL/DEPARTMENT/ENTERPRISE" />
      <input v-model="departmentId" placeholder="部门 ID（部门统计）" />
      <input
        v-model="submittedFrom"
        placeholder="提交起点 YYYY-MM-DD（包含）"
      />
      <input
        v-model="submittedTo"
        placeholder="提交终点 YYYY-MM-DD（不包含）"
      />
      <button :disabled="busy" @click="action(loadSection)">查询</button>
      <text class="hint">
        三类通过金额分别为采购预计、差旅预算、报销额，不合并为支出；自定义仅计数量。当前草稿/待办/超时为本人存量。
      </text>
      <text v-if="statistics" class="json" selectable>
        {{ text(statistics) }}
      </text>
      <text v-else class="hint">暂无统计结果；失败不展示旧值。</text>
    </view>
    <view v-else-if="section === 'profile' && profile" class="card">
      <text class="heading">安全资料 · {{ profile.status }}</text>
      <text v-if="profile.mustChangePassword" class="warning">
        须先修改密码再办理业务
      </text>
      <text>姓名</text>
      <input v-model="profile.name" maxlength="80" />
      <text>邮箱</text>
      <input v-model="profile.email" maxlength="254" />
      <button
        :disabled="busy || profile.mustChangePassword"
        @click="action(saveProfile)"
      >
        保存姓名与邮箱（不能修改部门角色）
      </button>
      <input v-model="oldPassword" password placeholder="原密码" />
      <input v-model="newPassword" password placeholder="新密码（8–64字符）" />
      <button :disabled="busy" @click="action(changePassword)">
        修改密码并撤销全部会话
      </button>
      <template v-if="profile.status === 'REJECTED'">
        <input v-model="requestedDepartmentId" placeholder="重新申请部门 ID" />
        <button :disabled="busy" @click="action(reapply)">重新申请确认</button>
      </template>
    </view>
  </view>
</template>
<style scoped>
.workspace {
  min-width: 0;
  padding-bottom: calc(24px + env(safe-area-inset-bottom));
}
.card {
  margin: 16px 0;
  padding: 16px;
  border-radius: 12px;
  background: #fff;
  min-width: 0;
}
.heading {
  display: block;
  font-size: 18px;
  font-weight: 700;
  margin: 8px 0;
}
.hint,
.error,
.warning,
.json {
  display: block;
  overflow-wrap: anywhere;
  word-break: break-all;
  margin: 8px 0;
  font-size: 14px;
}
.error {
  color: #a51919;
}
.warning {
  color: #765000;
  background: #fff3d1;
  padding: 8px;
}
.json {
  white-space: pre-wrap;
}
.buttons {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin: 8px 0;
}
.buttons button {
  flex: 1 1 120px;
  margin: 0;
}
button {
  min-height: 44px;
  font-size: 16px;
  margin: 8px 0;
  white-space: normal;
  overflow-wrap: anywhere;
}
input,
textarea {
  box-sizing: border-box;
  width: 100%;
  min-height: 44px;
  font-size: 16px;
  border: 1px solid #9cabb9;
  border-radius: 6px;
  padding: 10px;
  margin: 6px 0 12px;
}
.field {
  margin: 10px 0;
}
.row-card {
  border: 1px solid #c6d3de;
  border-radius: 8px;
  padding: 12px;
  margin: 12px 0;
  min-width: 0;
}
</style>
