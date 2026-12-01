<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { ApiError, request } from './api/client';
import {
  DraftWrites,
  applyMerge,
  clone,
  initialPayload,
  mergeChoices,
  newRow,
  rowExists,
  type Binding,
  type BusinessApplication,
  type MergeChoice,
  type Payload,
  type Row,
  type WriteIntent,
} from './api/business';
const props = defineProps<{ accountId: string }>();
defineExpose({
  openApplication: (id: string) => action(() => open(id)),
  refreshTasks: () => action(loadList),
});
const emit = defineEmits<{ expired: []; custom: [id: string] }>();
const tab = ref('mine'),
  busy = ref(false),
  message = ref(''),
  errors = ref<string[]>([]);
const rows = ref<BusinessApplication[]>([]),
  page = ref(1),
  total = ref('0');
const filters = ref({
  type: '',
  status: '',
  keyword: '',
  submittedFrom: '',
  submittedTo: '',
  departmentId: '',
});
const app = ref<BusinessApplication | null>(null),
  title = ref(''),
  remark = ref(''),
  payload = ref<Payload>({}),
  opinion = ref('');
const queue = ref<DraftWrites | null>(null),
  conflict = ref(false),
  server = ref<BusinessApplication | null>(null),
  choices = ref<MergeChoice[]>([]),
  preview = ref<unknown>(null);
const selectedType = ref('PURCHASE');
const uploads = ref<
  {
    id: string;
    name: string;
    key?: string;
    purpose: string;
    receiptNumber: string;
    state: string;
    file?: File;
    fileId?: string;
  }[]
>([]);
const receiptNumber = ref('');
const readOnly = computed(() => app.value?.status !== 'DRAFT');
const canWrite = computed(
  () =>
    !busy.value &&
    !readOnly.value &&
    !conflict.value &&
    !queue.value?.pending &&
    !queue.value?.blocked,
);
const storageKey = computed(() => `approval.desktop.${props.accountId}`);
function remember() {
  if (!app.value && !queue.value?.pending) return;
  localStorage.setItem(
    storageKey.value,
    JSON.stringify({
      appId: app.value?.id ?? '',
      title: title.value,
      remark: remark.value,
      payload: payload.value,
      pending: queue.value?.pending ?? null,
    }),
  );
}
function makeQueue(version: string, pending: WriteIntent | null = null) {
  queue.value = new DraftWrites(version, () => remember(), pending);
}
watch([title, remark, payload], remember, { deep: true });
async function action(work: () => Promise<void>) {
  if (busy.value) return;
  busy.value = true;
  errors.value = [];
  message.value = '';
  try {
    await work();
  } catch (e) {
    errors.value = [
      e instanceof Error ? e.message : '请求失败',
      ...(e instanceof ApiError
        ? e.fieldErrors.map((f) => `${f.path}: ${f.message}`)
        : []),
    ];
    if (e instanceof ApiError && e.status === 401) emit('expired');
    if (e instanceof ApiError && e.status === 409) {
      conflict.value = true;
      message.value = '409：保留输入和意见，已暂停写入；不会自动重放。';
    }
  } finally {
    busy.value = false;
  }
}
async function loadList() {
  const query = new URLSearchParams({
    page: String(page.value),
    pageSize: '20',
  });
  for (const [k, v] of Object.entries(filters.value)) if (v) query.set(k, v);
  const path =
    tab.value === 'tasks'
      ? '/tasks'
      : tab.value === 'handled'
        ? '/handled'
        : '/applications';
  if (path === '/applications')
    query.set('view', tab.value === 'authorized' ? 'authorized' : 'mine');
  const result = await request<{ items: BusinessApplication[]; total: string }>(
    `${path}?${query}`,
  );
  rows.value = result.items;
  total.value = result.total;
}
async function switchTab(next: string) {
  tab.value = next;
  page.value = 1;
  await action(loadList);
}
function localBody() {
  return clone({
    title: title.value,
    remark: remark.value,
    payload: payload.value,
  });
}
async function open(id: string, recovering = false) {
  if (
    !recovering &&
    (queue.value?.pending ||
      uploads.value.some((u) => !['bound', 'discarded'].includes(u.state)))
  )
    throw new Error('先确认未决写入与已选附件，再切换申请');
  if (
    !recovering &&
    app.value &&
    !window.confirm('打开另一申请？当前本机输入仍可保留，但请先保存。')
  )
    return;
  const data = await request<BusinessApplication>(`/applications/${id}`);
  if (data.type === 'CUSTOM' && data.status === 'DRAFT') {
    emit('custom', id);
    return;
  }
  app.value = data;
  title.value = data.title;
  remark.value = data.remark;
  payload.value = clone(data.payload ?? {});
  makeQueue(data.rowVersion);
  conflict.value = false;
  server.value = null;
  choices.value = [];
  opinion.value = '';
  uploads.value = [];
  preview.value = null;
  if (data.status !== 'DRAFT') {
    const workflow = await request<Partial<BusinessApplication>>(
      `/applications/${id}/workflow`,
    );
    app.value = { ...data, ...workflow };
  }
  remember();
}
async function create() {
  if (app.value && !window.confirm('创建新草稿？请先保存当前输入。')) return;
  if (
    queue.value?.pending ||
    uploads.value.some((u) => !['bound', 'discarded'].includes(u.state))
  )
    throw new Error('请先恢复原请求并处理全部已选附件');
  app.value = null;
  title.value = '';
  remark.value = '';
  payload.value = initialPayload(selectedType.value);
  makeQueue('1');
  const data = await queue.value!.run<BusinessApplication>(
    '/applications',
    'POST',
    { type: selectedType.value },
    false,
  );
  app.value = data;
  title.value = '';
  remark.value = '';
  payload.value = initialPayload(data.type);
  uploads.value = [];
  conflict.value = false;
  opinion.value = '';
  makeQueue(data.rowVersion);
  remember();
  await loadList();
}
async function save() {
  const current = app.value!;
  const result = await queue.value!.run<BusinessApplication>(
    `/applications/${current.id}/draft`,
    'PUT',
    localBody(),
  );
  app.value = { ...current, ...result };
  preview.value = null;
  remember();
}
async function refreshBindings() {
  const data = await request<BusinessApplication>(
    `/applications/${app.value!.id}`,
  );
  app.value = data; // Does not replace live local input.
  // Only successful writes or explicit conflict resolution advance the queue version.
  remember();
}
async function previewRoute() {
  await save();
  preview.value = await request(
    `/applications/${app.value!.id}/preview-route`,
    'POST',
    { expectedVersion: queue.value!.version },
  );
}
async function submit() {
  if (
    !window.confirm(
      '提交后正文与附件冻结，服务器按当前配置重新解析路线。确定提交？',
    )
  )
    return;
  if (
    uploads.value.some((u) => !['bound', 'discarded'].includes(u.state)) ||
    !queue.value?.ready
  )
    throw new Error('队列须清空且全部已选文件绑定成功，才可提交');
  await save();
  const id = app.value!.id;
  const result = await queue.value!.run<BusinessApplication>(
    `/applications/${id}/submit`,
    'POST',
    {},
  );
  app.value = { ...app.value!, ...result };
  localStorage.removeItem(storageKey.value);
  message.value = `提交成功：${result.applicationNo ?? id}`;
  await open(id, true);
  await loadList();
}
async function removeDraft() {
  if (
    !window.confirm('确定删除本人草稿及本单绑定？共享文件和历史申请不会删除。')
  )
    return;
  await queue.value!.run(`/applications/${app.value!.id}`, 'DELETE', {});
  app.value = null;
  queue.value = null;
  localStorage.removeItem(storageKey.value);
  await loadList();
  message.value = '草稿已删除';
}
async function act(kind: string) {
  if (kind === 'REJECT' && !opinion.value.trim())
    throw new Error('驳回必须填写理由');
  if (!window.confirm(`确定执行 ${kind}？`)) return;
  const id = app.value!.id;
  const path =
    kind === 'WITHDRAW'
      ? `/applications/${id}/withdraw`
      : app.value?.currentNode?.id
        ? `/tasks/${app.value.currentNode.id}/${kind.toLowerCase()}`
        : '';
  if (!path) throw new Error('当前申请没有可办理的流程节点，请刷新详情');
  await queue.value!.run(path, 'POST', { opinion: opinion.value });
  await open(id, true);
  await loadList();
  message.value = '操作成功';
}
function rowSets(): string[] {
  return app.value?.type === 'PURCHASE'
    ? ['items', 'quotes']
    : app.value?.type === 'REIMBURSEMENT'
      ? ['items']
      : [];
}
function getRows(set: string): Row[] {
  return (payload.value[set] ?? []) as Row[];
}
function removeRow(set: string, row: Row) {
  const attached = app.value?.bindings.some(
    (b) => b.draftTargetKey === row.clientKey,
  );
  if (
    !window.confirm(
      attached
        ? '该行有附件，保存删行时会解绑本行附件。确定逐行删除？'
        : '确定删除该行？',
    )
  )
    return;
  payload.value[set] = getRows(set).filter(
    (r) => r.clientKey !== row.clientKey,
  );
  for (const upload of uploads.value)
    if (upload.key === row.clientKey && upload.state !== 'bound')
      upload.state = 'discarded';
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
async function uploadFiles(event: Event, purpose: string, key?: string) {
  const input = event.target as HTMLInputElement;
  const batch = Array.from(input.files ?? []).map((file) => ({
    id: crypto.randomUUID(),
    name: file.name,
    file,
    purpose,
    key,
    receiptNumber: receiptNumber.value,
    state: 'selected',
  }));
  uploads.value.push(...batch);
  input.value = '';
  // Persist row keys before uploads; uploads themselves are independent and parallel.
  await action(save);
  if (errors.value.length) return;
  await Promise.all(batch.map((item) => processUpload(item.id)));
}
async function processUpload(id: string) {
  const item = uploads.value.find((u) => u.id === id)!;
  const ownerId = app.value?.id,
    ownerQueue = queue.value;
  const ownsUpload = () =>
    !!ownerId &&
    app.value?.id === ownerId &&
    queue.value === ownerQueue &&
    uploads.value.includes(item);
  try {
    if (!item.fileId) {
      if (!item.file) throw new Error('重新选择文件后上传');
      item.state = 'uploading';
      const form = new FormData();
      form.append('file', item.file);
      item.fileId = (
        await request<{ fileId: string }>('/files', 'POST', form)
      ).fileId;
    }
    if (
      !ownsUpload() ||
      item.state === 'discarded' ||
      !rowExists(payload.value, item.key)
    ) {
      item.state = 'discarded';
      return;
    }
    item.state = 'binding';
    await ownerQueue!.run(
      `/applications/${ownerId}/bindings`,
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
      () =>
        ownsUpload() &&
        rowExists(payload.value, item.key) &&
        item.state !== 'discarded',
    );
    if (!ownsUpload()) return;
    item.state = rowExists(payload.value, item.key) ? 'bound' : 'discarded';
    await refreshBindings();
  } catch (e) {
    item.state = queue.value?.pending ? 'uncertain' : 'failed';
    errors.value = [e instanceof Error ? e.message : '附件失败'];
    if (e instanceof ApiError && e.status === 409) conflict.value = true;
    if (e instanceof ApiError && e.status === 401) emit('expired');
  }
}
async function unbind(binding: Binding) {
  if (!window.confirm('仅解绑本单附件，确定？')) return;
  await queue.value!.run(
    `/applications/${app.value!.id}/bindings/${binding.id}`,
    'DELETE',
    {},
  );
  await refreshBindings();
}
async function retry() {
  const intent = queue.value!.pending!;
  const result = await queue.value!.retry<BusinessApplication>();
  if (intent.method === 'DELETE' && !intent.path.includes('/bindings/')) {
    app.value = null;
    queue.value = null;
    localStorage.removeItem(storageKey.value);
    await loadList();
    return;
  }
  if (!app.value && result.id) app.value = result;
  if (intent.path.endsWith('/bindings')) {
    for (const u of uploads.value)
      if (u.fileId === intent.body.fileId) u.state = 'bound';
  }
  await refreshBindings();
  message.value =
    '原键原正文请求已确认；已重新读取服务器草稿及绑定，本机输入未覆盖。';
}
async function readConflict() {
  server.value = await request<BusinessApplication>(
    `/applications/${app.value!.id}`,
  );
  if (server.value.status !== 'DRAFT') {
    message.value =
      '服务器已非草稿；本地输入与意见保留，可只读刷新，禁止覆盖。';
    return;
  }
  choices.value = mergeChoices(localBody(), server.value);
}
function merge() {
  const result = applyMerge(choices.value);
  const data = server.value!;
  title.value = result.title;
  remark.value = result.remark;
  payload.value = result.payload;
  app.value = data;
  makeQueue(data.rowVersion);
  conflict.value = false;
  server.value = null;
  choices.value = [];
  remember();
  message.value =
    '逐项合并完成，服务器行键和附件已保留。尚未保存，请人工检查后保存。';
}
async function restoreLocal() {
  const raw = localStorage.getItem(storageKey.value);
  if (!raw) throw new Error('本账号没有本机输入');
  const saved = JSON.parse(raw) as {
    appId: string;
    title: string;
    remark: string;
    payload: Payload;
    pending: WriteIntent | null;
  };
  if (saved.appId) {
    const data = await request<BusinessApplication>(
      `/applications/${saved.appId}`,
    );
    app.value = data;
    title.value = saved.title;
    remark.value = saved.remark;
    payload.value = saved.payload;
    makeQueue(data.rowVersion, saved.pending);
    if (saved.pending) {
      message.value = '先用原键恢复未决请求，确认后再读取并逐项合并。';
      return;
    }
    server.value = data;
    choices.value = mergeChoices(localBody(), data);
    conflict.value = true;
  } else if (saved.pending) {
    app.value = null;
    title.value = saved.title;
    remark.value = saved.remark;
    payload.value = saved.payload;
    makeQueue('1', saved.pending);
    message.value = '创建结果未知，请原键恢复，不要重新创建。';
  }
}
function fieldLabel(key: string) {
  return (
    (
      {
        reason: '申请原因',
        expectedDate: '到货日期',
        project: '部门或项目',
        budget: '预算（两位小数）',
        freightAmount: '运费',
        otherAmount: '其他费用',
        otherReason: '其他费用说明',
        selectedQuoteKey: '拟选报价行键',
        selectionReason: '选择说明',
        singleSourceReason: '单一来源原因',
        nonLowestReason: '非最低价原因',
        origin: '出发地',
        destination: '目的地',
        startAt: '开始 UTC（例 2026-12-01T01:00:00Z）',
        endAt: '结束 UTC',
        purpose: '用途 / 出差目的',
        companions: '同行人',
        transport: '交通方式 TRAIN/PLANE/CAR/BUS/SHIP/OTHER',
        transportOtherReason: '其他交通说明',
        description: '报销说明',
        relatedApplicationId: '本人已通过采购/差旅 ID',
        independentReason: '独立报销说明',
        name: '名称',
        specification: '规格',
        quantity: '数量（最多三位小数）',
        unit: '单位',
        unitPrice: '含税单价',
        supplier: '供应商',
        quoteDate: '报价日期',
        total: '整单含运费报价',
        sourceType: '来源 OFFLINE/ONLINE',
        purchaseUrl: '线上链接',
        basisText: '报价依据',
        type: '类型 TRANSPORT/ACCOMMODATION/MEALS/OFFICE/OTHER',
        expenseDate: '费用日期',
        amount: '金额',
        noReceipt: '无票（与票据互斥）',
        noReceiptReason: '无票原因',
      } as Record<string, string>
    )[key] ?? key
  );
}
let timer: ReturnType<typeof setTimeout> | undefined;
async function pollDetail() {
  if (
    document.visibilityState === 'visible' &&
    app.value &&
    app.value.status !== 'DRAFT'
  ) {
    try {
      const data = await request<Partial<BusinessApplication>>(
        `/applications/${app.value.id}/workflow`,
      );
      if (data.rowVersion !== app.value.rowVersion)
        message.value = '详情已有变化，意见保留；请主动刷新后重新确认动作。';
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) emit('expired');
    }
  }
  timer = setTimeout(pollDetail, 10000);
}
onMounted(() => {
  void action(loadList);
  timer = setTimeout(pollDetail, 10000);
});
onUnmounted(() => {
  if (timer) clearTimeout(timer);
});
</script>
<template>
  <section>
    <h2>申请与办理</h2>
    <nav>
      <button
        v-for="(label, key) in {
          mine: '我的申请',
          authorized: '有权申请',
          tasks: '待办',
          handled: '已办（每单一次）',
        }"
        :key="key"
        :disabled="busy"
        @click="switchTab(key)"
      >
        {{ label }}
      </button>
    </nav>
    <form
      class="grid"
      @submit.prevent="
        page = 1;
        action(loadList);
      "
    >
      <label v-for="(_, key) in filters" :key="key">
        {{ key }}
        <input
          v-model="filters[key]"
          :maxlength="key === 'keyword' ? 100 : 200"
        />
      </label>
      <button :disabled="busy">筛选 / 刷新</button>
    </form>
    <p v-if="busy" role="status">正在加载或处理，请勿重复操作…</p>
    <p v-if="!busy && !rows.length">没有匹配申请，筛选条件已保留。</p>
    <button
      v-for="row in rows"
      :key="row.id"
      class="list-button"
      :disabled="busy"
      @click="action(() => open(row.id))"
    >
      {{ row.applicationNo || '未提交草稿' }} · {{ row.title || '未命名' }} ·
      {{ row.status }}
    </button>
    <div class="actions">
      <button
        :disabled="busy || page === 1"
        @click="
          page--;
          action(loadList);
        "
      >
        上一页
      </button>
      <span>第 {{ page }} 页 / 共 {{ total }} 条</span>
      <button
        :disabled="busy || rows.length < 20"
        @click="
          page++;
          action(loadList);
        "
      >
        下一页
      </button>
    </div>
    <div class="actions">
      <select v-model="selectedType">
        <option value="PURCHASE">采购</option>
        <option value="TRAVEL">差旅</option>
        <option value="REIMBURSEMENT">报销</option>
      </select>
      <button :disabled="busy" @click="action(create)">创建固定业务草稿</button>
      <button :disabled="busy" @click="action(restoreLocal)">
        恢复本账号本机输入
      </button>
    </div>
    <article v-if="app">
      <h2>
        {{ app.applicationNo || '草稿（无正式编号）' }} · {{ app.type }} ·
        {{ app.status }}
      </h2>
      <p>版本 {{ app.rowVersion }}。金额与路线以服务端冻结结果为准。</p>
      <fieldset :disabled="!canWrite">
        <label>
          标题
          <input v-model="title" maxlength="200" />
        </label>
        <label
          v-for="(value, key) in payload"
          v-show="!Array.isArray(value)"
          :key="key"
        >
          {{ fieldLabel(String(key)) }}
          <input v-if="!Array.isArray(value)" v-model="payload[key]" />
        </label>
        <template v-for="set in rowSets()" :key="set">
          <h3>{{ set === 'quotes' ? '整单比价' : '明细' }}</h3>
          <article v-for="row in getRows(set)" :key="String(row.clientKey)">
            <small>稳定行键 {{ row.clientKey }}</small>
            <label
              v-for="(_, key) in row"
              v-show="key !== 'clientKey'"
              :key="key"
            >
              {{ fieldLabel(String(key)) }}
              <input
                v-if="key === 'noReceipt'"
                v-model="row[key]"
                type="checkbox"
              />
              <input v-else-if="key !== 'clientKey'" v-model="row[key]" />
            </label>
            <a
              v-if="
                row.purchaseUrl && /^https?:\/\//.test(String(row.purchaseUrl))
              "
              :href="String(row.purchaseUrl)"
              target="_blank"
              rel="noopener noreferrer"
            >
              在浏览器打开报价链接（服务端不抓取）
            </a>
            <template v-if="set === 'quotes' || app.type === 'REIMBURSEMENT'">
              <label v-if="app.type === 'REIMBURSEMENT'">
                本次所选每张票的票号（可空）
                <input v-model="receiptNumber" />
              </label>
              <label>
                添加该行附件
                <input
                  type="file"
                  accept="image/jpeg,image/png,application/pdf"
                  multiple
                  @change="
                    uploadFiles(
                      $event,
                      set === 'quotes' ? 'QUOTE_EVIDENCE' : 'EXPENSE_RECEIPT',
                      String(row.clientKey),
                    )
                  "
                />
              </label>
            </template>
            <button type="button" @click="removeRow(set, row)">
              删除此行（保存时解绑）
            </button>
          </article>
          <button type="button" @click="addRow(set)">增加一行</button>
        </template>
        <label>
          备注
          <textarea v-model="remark" maxlength="2000" />
        </label>
        <label>
          通用附件
          <input
            type="file"
            accept="image/jpeg,image/png,application/pdf"
            multiple
            @change="uploadFiles($event, 'GENERAL')"
          />
        </label>
      </fieldset>
      <article v-for="binding in app.bindings" :key="binding.id">
        <a
          :href="`/api/v1/files/${binding.fileId}/preview?applicationId=${app.id}`"
          target="_blank"
          rel="noopener"
        >
          {{ binding.originalName || binding.fileId }}
        </a>
        <p>
          用途 {{ binding.purpose }} / 行
          {{ binding.draftTargetKey || '整单' }} / 票号
          {{ binding.receiptNumber || '未填' }}
        </p>
        <button
          v-if="!readOnly"
          :disabled="!canWrite"
          @click="action(() => unbind(binding))"
        >
          解绑本单附件
        </button>
      </article>
      <p v-if="app.receiptWarnings?.hasWarning" class="notice">
        ⚠
        {{
          app.receiptWarnings.message
        }}（仅相同字节预警，不认定重复报销，不阻断）
        <a
          v-for="match in app.receiptWarnings.matches"
          :key="match.applicationId"
          href="#"
          @click.prevent="action(() => open(match.applicationId))"
        >
          {{ match.applicationNo }}
        </a>
      </p>
      <article v-for="upload in uploads" :key="upload.id">
        {{ upload.name }} · {{ upload.state }}
        <button
          v-if="upload.state === 'failed'"
          :disabled="busy || !!queue?.pending || conflict"
          @click="processUpload(upload.id)"
        >
          重试附件
        </button>
        <button
          v-if="!['bound', 'binding', 'uncertain'].includes(upload.state)"
          @click="upload.state = 'discarded'"
        >
          放弃未绑定文件
        </button>
      </article>
      <div v-if="!readOnly" class="actions">
        <button
          :disabled="!canWrite"
          @click="
            action(async () => {
              await save();
              message = '草稿保存成功';
            })
          "
        >
          保存草稿
        </button>
        <button :disabled="!canWrite" @click="action(previewRoute)">
          保存并预览预计审批路径
        </button>
        <button
          :disabled="
            !canWrite ||
            uploads.some((u) => !['bound', 'discarded'].includes(u.state)) ||
            !queue?.ready
          "
          @click="action(submit)"
        >
          保存并提交
        </button>
        <button :disabled="!canWrite" @click="action(removeDraft)">
          删除草稿
        </button>
      </div>
      <div v-if="preview">
        <h3>预计路径，不锁定配置；正式提交重新解析</h3>
        <pre>{{ JSON.stringify(preview, null, 2) }}</pre>
      </div>
      <template v-if="readOnly">
        <h3>冻结正文与审批进度（只读）</h3>
        <pre>{{ JSON.stringify(app.formSnapshot, null, 2) }}</pre>
        <pre>{{ JSON.stringify(app.nodes, null, 2) }}</pre>
        <h3>历史记录</h3>
        <pre>{{ JSON.stringify(app.history, null, 2) }}</pre>
        <label>
          办理意见（冲突时保留）
          <textarea v-model="opinion" maxlength="2000" />
        </label>
        <button
          v-for="kind in app.allowedActions.filter((a) =>
            ['APPROVE', 'REJECT', 'WITHDRAW'].includes(a),
          )"
          :key="kind"
          :disabled="busy || conflict || !!queue?.pending"
          @click="action(() => act(kind))"
        >
          {{ kind }}
        </button>
        <button
          :disabled="busy"
          @click="
            action(async () => {
              const saved = opinion;
              await open(app!.id, true);
              opinion = saved;
            })
          "
        >
          刷新详情（保留意见，不重放）
        </button>
      </template>
    </article>
    <section v-if="queue?.pending">
      <p>
        请求结果未知，后续写入已停止。必须使用原键与原正文确认，不能把当前输入塞入旧键。
      </p>
      <button :disabled="busy || !!queue.active" @click="action(retry)">
        原键恢复未决请求，再读取绑定
      </button>
    </section>
    <section v-if="conflict">
      <h3>逐项合并，不整体覆盖旧明细</h3>
      <button :disabled="busy" @click="action(readConflict)">
        读取服务器版本与附件（保留本地）
      </button>
      <article v-for="choice in choices" :key="choice.path">
        <strong>{{ choice.path }}</strong>
        <div class="grid">
          <pre>本地 {{ JSON.stringify(choice.local, null, 2) }}</pre>
          <pre>服务器 {{ JSON.stringify(choice.server, null, 2) }}</pre>
        </div>
        <select v-model="choice.choice">
          <option value="">逐项选择</option>
          <option value="local">保留本地这一项</option>
          <option value="server">采用服务器这一项</option>
        </select>
      </article>
      <p v-if="server">
        服务器附件和行键保留，删除有附件的行需合并后逐行再次确认。
      </p>
      <button
        v-if="choices.length"
        :disabled="choices.some((c) => !c.choice)"
        @click="merge"
      >
        确认所有差异，采用服务器附件和版本（不保存）
      </button>
    </section>
    <div aria-live="polite">
      <p>{{ message }}</p>
      <ul v-if="errors.length" role="alert">
        <li v-for="error in errors" :key="error">{{ error }}</li>
      </ul>
    </div>
  </section>
</template>
