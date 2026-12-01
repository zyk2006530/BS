import { healthEndpoint } from './health.ts';
let token = '';
let unauthorized = () => undefined as void;
export function onUnauthorized(handler: () => void) {
  unauthorized = handler;
}
function expire(status: number) {
  if (status === 401) {
    token = '';
    unauthorized();
  }
}
export class ApiError extends Error {
  status: number;
  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}
type FieldError = { path: string; message: string };
export function normalizeFieldErrors(value: unknown): FieldError[] {
  if (Array.isArray(value))
    return value.filter(
      (entry): entry is FieldError =>
        entry !== null &&
        typeof entry === 'object' &&
        typeof entry.path === 'string' &&
        typeof entry.message === 'string',
    );
  if (value !== null && typeof value === 'object')
    return Object.entries(value).flatMap(([path, message]) =>
      typeof message === 'string' ? [{ path, message }] : [],
    );
  return [];
}
interface Envelope<T> {
  data?: T;
  message?: string;
  fieldErrors?: unknown;
}
export function responseData<T>(status: number, value: unknown): T {
  const raw =
    value !== null && typeof value === 'object' ? (value as Envelope<T>) : {};
  if (status >= 400)
    throw new ApiError(
      status,
      [
        raw.message ?? '请求失败',
        ...normalizeFieldErrors(raw.fieldErrors).map(
          (f) => `${f.path}: ${f.message}`,
        ),
      ].join('；'),
    );
  return (raw.data ?? value) as T;
}
export function settleResponse<T>(
  status: number,
  data: unknown,
  resolve: (value: T) => void,
  reject: (reason: unknown) => void,
): void {
  try {
    expire(status);
    resolve(responseData<T>(status, data));
  } catch (error) {
    reject(error);
  }
}
export function setToken(value: string) {
  token = value;
}
export function apiBase() {
  return healthEndpoint(import.meta.env.VITE_API_BASE_URL).replace(
    /\/health$/,
    '',
  );
}
export function request<T>(
  path: string,
  method: 'GET' | 'POST' | 'PUT' | 'DELETE' = 'GET',
  body?: unknown,
  key?: string,
): Promise<T> {
  const url = apiBase() + path;
  const header: Record<string, string> = { 'Content-Type': 'application/json' };
  if (token) header.Authorization = `Bearer ${token}`;
  if (key) header['Idempotency-Key'] = key;
  return new Promise((resolve, reject) =>
    uni.request({
      url,
      method,
      header,
      data: body as Record<string, unknown>,
      timeout: 15000,
      success(response) {
        settleResponse<T>(response.statusCode, response.data, resolve, reject);
      },
      fail() {
        reject(new Error('网络失败，输入已保留。恢复连接后先确认原请求结果。'));
      },
    }),
  );
}
export function upload(filePath: string): Promise<{ fileId: string }> {
  return new Promise((resolve, reject) =>
    uni.uploadFile({
      url: apiBase() + '/files',
      filePath,
      name: 'file',
      header: { Authorization: `Bearer ${token}` },
      success(response) {
        try {
          const raw = JSON.parse(response.data);
          if (response.statusCode >= 400) {
            expire(response.statusCode);
            throw new ApiError(response.statusCode, raw.message ?? '上传失败');
          }
          resolve(raw.data ?? raw);
        } catch (e) {
          reject(e);
        }
      },
      fail() {
        reject(new Error('上传失败，可重新选择文件重试；未完成绑定禁止提交。'));
      },
    }),
  );
}
export const requestKey = () =>
  'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = Math.floor(Math.random() * 16);
    return (c === 'x' ? r : (r & 3) | 8).toString(16);
  });
export function previewFile(fileId: string, applicationId: string) {
  uni.downloadFile({
    url: `${apiBase()}/files/${fileId}/preview?applicationId=${applicationId}`,
    header: { Authorization: `Bearer ${token}` },
    success(result) {
      if (result.statusCode !== 200) {
        uni.showToast({ title: '无权预览或文件不可用', icon: 'none' });
        return;
      }
      uni.openDocument({
        filePath: result.tempFilePath,
        fail() {
          uni.previewImage({ urls: [result.tempFilePath] });
        },
      });
    },
    fail() {
      uni.showToast({ title: '预览失败，输入已保留', icon: 'none' });
    },
  });
}
