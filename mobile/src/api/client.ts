import { healthEndpoint } from './health';
let token = '';
export class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
  ) {
    super(message);
  }
}
interface Envelope<T> {
  data?: T;
  message?: string;
  fieldErrors?: { path: string; message: string }[];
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
        const raw = response.data as Envelope<T>;
        if (response.statusCode >= 400) {
          reject(
            new ApiError(
              response.statusCode,
              [
                raw.message ?? '请求失败',
                ...(raw.fieldErrors ?? []).map(
                  (f) => `${f.path}: ${f.message}`,
                ),
              ].join('；'),
            ),
          );
          return;
        }
        resolve((raw.data ?? raw) as T);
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
          if (response.statusCode >= 400)
            throw new ApiError(response.statusCode, raw.message ?? '上传失败');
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
