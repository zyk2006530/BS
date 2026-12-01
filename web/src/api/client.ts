type FieldError = { path: string; message: string };
function normalizeFieldErrors(value: unknown): FieldError[] {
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
export class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
    public fieldErrors: { path: string; message: string }[] = [],
  ) {
    super(message);
  }
}
let csrf = '';
export async function request<T>(
  path: string,
  method = 'GET',
  body?: unknown,
  key?: string,
): Promise<T> {
  if (method !== 'GET' && !csrf) {
    const context = await request<{ csrfToken: string }>('/auth/csrf');
    csrf = context.csrfToken;
  }
  const headers: Record<string, string> = {};
  if (method !== 'GET') headers['X-CSRF-Token'] = csrf;
  if (key) headers['Idempotency-Key'] = key;
  if (body && !(body instanceof FormData))
    headers['Content-Type'] = 'application/json';
  const response = await fetch(`/api/v1${path}`, {
    method,
    credentials: 'same-origin',
    headers,
    body:
      body instanceof FormData
        ? body
        : body === undefined
          ? undefined
          : JSON.stringify(body),
  });
  if (response.status === 204) return undefined as T;
  const result = await response.json();
  if (!response.ok)
    throw new ApiError(
      response.status,
      result.message ?? '请求失败',
      normalizeFieldErrors(result.fieldErrors),
    );
  const data = result.data ?? result;
  if (data.csrfToken) csrf = data.csrfToken;
  return data as T;
}
export function clearSession(): void {
  csrf = '';
}
export const requestKey = () => crypto.randomUUID();
