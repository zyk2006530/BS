<script setup lang="ts">
import { onMounted, onUnmounted, ref, watch } from 'vue';
import { ApiError, request } from './api/client';
import { administrativeTarget } from './api/organization';
import StatisticsChart from './StatisticsChart.vue';
const emit = defineEmits<{
  expired: [];
  open: [id: string];
  tasksChanged: [];
}>();
const props = defineProps<{ section: string }>();
const busy = ref(false),
  errors = ref<string[]>([]),
  message = ref('');
const data = ref<Record<string, unknown> | null>(null),
  items = ref<Record<string, unknown>[]>([]);
const boundary = ref(''),
  revision = ref('0'),
  taskDigest = ref(''),
  unread = ref('0');
const scope = ref('PERSONAL'),
  departmentId = ref(''),
  from = ref(''),
  to = ref('');
const profile = ref({
  userId: '',
  rowVersion: '',
  name: '',
  email: '',
  status: '',
  mustChangePassword: false,
  configVersion: '',
});
const oldPassword = ref(''),
  newPassword = ref(''),
  requestedDepartmentId = ref('');
const resource = ref('users'),
  configVersion = ref(''),
  target = ref(''),
  expectedVersion = ref(''),
  reason = ref('');
const adminAction = ref('confirm'),
  form = ref<Record<string, string>>({
    departmentId: '',
    status: 'ACTIVE',
    roles: 'EMPLOYEE',
    temporaryPassword: '',
    name: '',
    enabled: 'true',
    managerUserId: '',
    userId: '',
    ability: 'READ_BODY',
    scope: 'DEPARTMENT',
    validFrom: '',
    validUntil: '',
    newApproverId: '',
  });
const adminConflict = ref(false),
  configSnapshot = ref<unknown>(null);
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
      adminConflict.value = true;
      message.value =
        '409：输入已保留，不自动重放。请读取服务器版本，逐项确认后重新操作。';
    }
  } finally {
    busy.value = false;
  }
}
async function load() {
  data.value = null;
  items.value = [];
  if (props.section === 'profile') {
    profile.value = await request('/profile');
  } else if (props.section === 'notifications') {
    const result = await request<{
      items: Record<string, unknown>[];
      readBoundary: string;
    }>('/notifications?page=1&pageSize=100');
    items.value = result.items;
    boundary.value = result.readBoundary;
  } else if (props.section === 'statistics') {
    const params = new URLSearchParams({ scope: scope.value });
    if (departmentId.value) params.set('departmentId', departmentId.value);
    if (from.value) params.set('submittedFrom', from.value);
    if (to.value) params.set('submittedTo', to.value);
    data.value = await request(`/statistics?${params}`);
  } else {
    configVersion.value = (
      await request<{ configVersion: string }>('/admin/config')
    ).configVersion;
    items.value = (
      await request<{ items: Record<string, unknown>[] }>(
        `/admin/${resource.value}?pageSize=100`,
      )
    ).items;
  }
}
async function saveProfile() {
  const result = await request<{ rowVersion: string }>('/profile', 'PATCH', {
    expectedVersion: profile.value.rowVersion,
    name: profile.value.name,
    email: profile.value.email,
  });
  profile.value.rowVersion = result.rowVersion;
  message.value = '资料已保存';
}
async function changePassword() {
  if (!window.confirm('改密会撤销全部会话，需要重新登录，确定？')) return;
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
    expectedVersion: profile.value.rowVersion,
    expectedConfigVersion: profile.value.configVersion,
    requestedDepartmentId: requestedDepartmentId.value,
  });
  await load();
  message.value = '已重新申请确认';
}
async function markRead(id?: string) {
  if (
    !id &&
    !window.confirm(
      '仅标记本次打开列表时的签名边界之前的通知。后到消息保持未读，确定？',
    )
  )
    return;
  await request(
    id ? `/notifications/${id}/read` : '/notifications/read-all',
    'POST',
    id ? {} : { readBoundary: boundary.value },
  );
  await load();
  await sync();
  message.value = '已读状态已更新';
}
function select(row: Record<string, unknown>) {
  target.value = administrativeTarget(resource.value, row);
  expectedVersion.value = String(row.rowVersion ?? '');
  for (const key of Object.keys(form.value))
    if (row[key] !== undefined && row[key] !== null)
      form.value[key] = Array.isArray(row[key])
        ? (row[key] as string[]).join(',')
        : String(row[key]);
  reason.value = '';
  adminConflict.value = false;
}
async function adminWrite() {
  if (!reason.value.trim()) throw new Error('变更原因必填');
  if (!window.confirm('确认本次管理修改？权限由服务器重新验证，不会隐式交接。'))
    return;
  const base = {
    expectedConfigVersion: configVersion.value,
    reason: reason.value,
  };
  const object = { ...base, expectedVersion: expectedVersion.value };
  let path = '',
    method = 'POST',
    body: Record<string, unknown> = {};
  if (resource.value === 'users') {
    path = `/admin/users/${target.value}/${adminAction.value}`;
    body = object;
    if (adminAction.value === 'confirm')
      body = { ...object, departmentId: form.value.departmentId };
    if (adminAction.value === 'roles') {
      method = 'PUT';
      body = {
        ...object,
        roles: form.value.roles!.split(',').map((r) => r.trim()),
      };
    }
    if (adminAction.value === 'reset-password')
      body = { ...object, temporaryPassword: form.value.temporaryPassword };
    if (adminAction.value === 'update') {
      path = `/admin/users/${target.value}`;
      method = 'PATCH';
      body = {
        ...object,
        status: form.value.status,
        ...(form.value.departmentId
          ? { departmentId: form.value.departmentId }
          : {}),
      };
    }
  } else if (resource.value === 'departments') {
    path = `/admin/departments${target.value ? '/' + target.value : ''}`;
    method = target.value ? 'PATCH' : 'POST';
    body = {
      ...(target.value ? object : base),
      name: form.value.name,
      enabled: form.value.enabled === 'true',
      ...(target.value && form.value.managerUserId
        ? { managerUserId: form.value.managerUserId }
        : {}),
    };
    if (target.value && adminAction.value === 'clearManager')
      body.clearManager = true;
  } else if (resource.value === 'grants') {
    path = `/admin/grants${adminAction.value === 'revoke' ? '/' + target.value + '/revoke' : ''}`;
    if (adminAction.value === 'revoke') body = base;
    else {
      const enterprise = form.value.scope === 'ENTERPRISE';
      if (
        enterprise &&
        !window.confirm('企业级授权会扩大到全企业指定能力，确认该范围与期限？')
      )
        return;
      body = {
        ...base,
        userId: form.value.userId,
        ability: form.value.ability,
        scope: form.value.scope,
        validFrom: form.value.validFrom,
        validUntil: form.value.validUntil,
        ...(enterprise
          ? { enterpriseConfirmed: true }
          : { departmentId: form.value.departmentId }),
      };
    }
  } else throw new Error('审计与邮件只读，不支持修改');
  await request(path, method, body);
  form.value.temporaryPassword = '';
  await load();
  message.value = '管理修改成功';
}
async function refreshAdminConflict() {
  configSnapshot.value = {
    config: await request('/admin/config'),
    objects: await request(`/admin/${resource.value}?pageSize=100`),
  };
}
let timer: ReturnType<typeof setTimeout> | undefined;
let backoff = 10000;
let disposed = false;
async function sync() {
  if (document.visibilityState !== 'visible') return;
  const result = await request<{
    inboxRevision: string;
    unreadCount: string;
    taskDigest: string;
    notificationChanged: boolean;
  }>(`/notification-sync?inboxRevision=${revision.value}`);
  unread.value = result.unreadCount;
  if (taskDigest.value && taskDigest.value !== result.taskDigest) {
    message.value = '当前任务摘要已变化，已刷新任务列表。';
    emit('tasksChanged');
  }
  if (result.notificationChanged && props.section === 'notifications')
    await load();
  revision.value = result.inboxRevision;
  taskDigest.value = result.taskDigest;
}
async function poll() {
  try {
    await sync();
    backoff = 10000;
  } catch (e) {
    backoff = Math.min(60000, backoff * 2);
    if (e instanceof ApiError && e.status === 401) emit('expired');
  }
  if (!disposed) timer = setTimeout(poll, backoff);
}
function foreground() {
  if (document.visibilityState === 'visible') {
    if (timer) clearTimeout(timer);
    void poll();
  }
}
watch(
  () => props.section,
  () => {
    errors.value = [];
    void action(load);
  },
);
onMounted(() => {
  void action(load);
  void poll();
  document.addEventListener('visibilitychange', foreground);
});
onUnmounted(() => {
  disposed = true;
  if (timer) clearTimeout(timer);
  document.removeEventListener('visibilitychange', foreground);
});
</script>
<template>
  <section>
    <h2>
      {{
        section === 'profile'
          ? '安全资料'
          : section === 'notifications'
            ? '通知收件箱'
            : section === 'statistics'
              ? '授权统计'
              : '组织与授权管理'
      }}
    </h2>
    <p v-if="busy" role="status">正在加载或处理…</p>
    <button :disabled="busy" @click="action(load)">
      刷新（管理冲突时输入保留）
    </button>
    <template v-if="section === 'profile'">
      <p>
        状态 {{ profile.status }} ·
        {{
          profile.mustChangePassword
            ? '必须先修改密码'
            : '资料不授予部门或角色修改权'
        }}
      </p>
      <label>
        姓名
        <input v-model="profile.name" maxlength="80" />
      </label>
      <label>
        邮箱
        <input v-model="profile.email" type="email" maxlength="254" />
      </label>
      <button
        :disabled="busy || profile.mustChangePassword"
        @click="action(saveProfile)"
      >
        保存资料
      </button>
      <label>
        原密码
        <input
          v-model="oldPassword"
          type="password"
          autocomplete="current-password"
        />
      </label>
      <label>
        新密码
        <input
          v-model="newPassword"
          type="password"
          autocomplete="new-password"
        />
      </label>
      <button :disabled="busy" @click="action(changePassword)">
        修改密码并撤销全部会话
      </button>
      <template v-if="profile.status === 'REJECTED'">
        <label>
          重新申请部门 ID
          <input v-model="requestedDepartmentId" />
        </label>
        <button :disabled="busy" @click="action(reapply)">重新申请确认</button>
      </template>
    </template>
    <template v-else-if="section === 'notifications'">
      <p>
        未读 {{ unread }} ·
        前台每10秒同步；网络失败最多60秒退避，回到前台立即刷新。
      </p>
      <button :disabled="busy || !boundary" @click="action(() => markRead())">
        按签名边界全部已读
      </button>
      <p v-if="!busy && !items.length">暂无通知</p>
      <article v-for="item in items" :key="String(item.id)">
        <h3>{{ item.summary }}</h3>
        <p>{{ item.createdAt }} · {{ item.readAt ? '已读' : '未读' }}</p>
        <button
          :disabled="busy"
          @click="action(() => markRead(String(item.id)))"
        >
          标记已读
        </button>
        <button @click="emit('open', String(item.applicationId))">
          打开申请（重新校验正文权限）
        </button>
      </article>
    </template>
    <template v-else-if="section === 'statistics'">
      <div class="grid">
        <label>
          范围
          <select v-model="scope">
            <option>PERSONAL</option>
            <option>DEPARTMENT</option>
            <option>ENTERPRISE</option>
          </select>
        </label>
        <label>
          部门 ID
          <input v-model="departmentId" />
        </label>
        <label>
          提交起日（北京，含）
          <input v-model="from" type="date" />
        </label>
        <label>
          提交止日（北京，不含）
          <input v-model="to" type="date" />
        </label>
      </div>
      <button :disabled="busy" @click="action(load)">查询统计</button>
      <StatisticsChart :counts="data?.typeCounts" />
      <template v-if="data">
        <p>{{ data.summary }}</p>
        <h3>已提交数量 {{ data.submittedTotal }}</h3>
        <p>
          采购预计额 / 差旅预算 /
          报销额分列，仅通过冻结额；不是合计支出，自定义仅数量。
        </p>
        <pre>{{ JSON.stringify(data.approvedAmounts, null, 2) }}</pre>
        <h3>状态与类型分布（文字摘要）</h3>
        <pre>{{
          JSON.stringify(
            {
              statusCounts: data.statusCounts,
              typeCounts: data.typeCounts,
              current: data.current,
            },
            null,
            2,
          )
        }}</pre>
        <p>
          草稿与待办是当前存量，不受提交区间限制。仅统计权限不提供正文钻取。
        </p>
      </template>
      <p v-else>
        暂无统计结果；失败后不显示过期数字。数量坐标：采购 / 差旅 / 报销 /
        自定义。
      </p>
    </template>
    <template v-else>
      <p>
        管理身份不授予业务正文或统计读取权。配置版本
        {{ configVersion }}。审计、邮件只读。
      </p>
      <select v-model="resource" @change="action(load)">
        <option value="users">用户</option>
        <option value="departments">部门</option>
        <option value="grants">独立数据授权</option>
        <option value="audit-records">审计</option>
        <option value="mail-deliveries">邮件投递</option>
      </select>
      <p v-if="!busy && !items.length">暂无记录</p>
      <article
        v-for="(item, index) in items"
        :key="String(item.userId ?? item.id ?? index)"
      >
        <pre>{{ JSON.stringify(item, null, 2) }}</pre>
        <button
          v-if="!['audit-records', 'mail-deliveries'].includes(resource)"
          @click="select(item)"
        >
          选择该对象（保留对象版本）
        </button>
      </article>
      <fieldset
        v-if="!['audit-records', 'mail-deliveries'].includes(resource)"
        :disabled="busy || adminConflict"
      >
        <h3>管理写入</h3>
        <label>
          目标 ID（新建部门/授权可空）
          <input v-model="target" />
        </label>
        <label>
          对象 expectedVersion
          <input v-model="expectedVersion" />
        </label>
        <label>
          操作
          <select v-model="adminAction">
            <option
              v-for="kind in resource === 'users'
                ? ['confirm', 'reject', 'update', 'roles', 'reset-password']
                : resource === 'departments'
                  ? ['save', 'clearManager']
                  : ['create', 'revoke']"
              :key="kind"
            >
              {{ kind }}
            </option>
          </select>
        </label>
        <label v-for="(_, key) in form" :key="key">
          {{ key }}
          <input
            v-model="form[key]"
            :type="key === 'temporaryPassword' ? 'password' : 'text'"
          />
        </label>
        <label>
          变更原因
          <textarea v-model="reason" maxlength="2000" />
        </label>
        <button @click="action(adminWrite)">二次确认后执行</button>
      </fieldset>
      <template v-if="adminConflict">
        <button :disabled="busy" @click="action(refreshAdminConflict)">
          读取服务器版本与对象，保留本地输入
        </button>
        <pre>{{ JSON.stringify(configSnapshot, null, 2) }}</pre>
        <p>
          逐项对照后，重新选择服务器对象、检查保留的输入与原因，再手工提交。不会自动重放。
        </p>
        <button v-if="configSnapshot" @click="adminConflict = false">
          已逐项检查（仍须刷新配置并选择目标新版本）
        </button>
      </template>
    </template>
    <div aria-live="polite">
      <p>{{ message }}</p>
      <ul v-if="errors.length" role="alert">
        <li v-for="error in errors" :key="error">{{ error }}</li>
      </ul>
    </div>
  </section>
</template>
