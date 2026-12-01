import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, clearSession, request } from '../src/api/client';
afterEach(() => {
  clearSession();
  vi.unstubAllGlobals();
});
describe('authenticated API boundary', () => {
  it.each([
    ['real security conflict empty map', {}, []],
    [
      'field map',
      { expectedVersion: '已过期' },
      [{ path: 'expectedVersion', message: '已过期' }],
    ],
    [
      'fixed business error list',
      [{ path: 'payload.budget', message: '金额不合法' }],
      [{ path: 'payload.budget', message: '金额不合法' }],
    ],
    ['missing fields', undefined, []],
    ['null fields', null, []],
    ['malformed list entries', [null, {}, { path: 1, message: false }], []],
    ['malformed map entries', { budget: null }, []],
  ])(
    'normalizes %s without losing the HTTP conflict',
    async (_, fields, expected) => {
      const fetcher = vi.fn().mockResolvedValue(
        new Response(
          JSON.stringify({
            code: 'APPLICATION_CONFLICT',
            retryable: false,
            requestId: 'real-error-structure',
            message: 'Request could not be completed',
            fieldErrors: fields,
          }),
          { status: 409 },
        ),
      );
      vi.stubGlobal('fetch', fetcher);
      const error = await request('/applications/1').catch((e: unknown) => e);
      expect(error).toBeInstanceOf(ApiError);
      expect(error).toMatchObject({ status: 409, fieldErrors: expected });
      expect(
        (error as ApiError).fieldErrors.map((field) => field.path),
      ).toEqual((expected as { path: string }[]).map((field) => field.path));
      expect(fetcher).toHaveBeenCalledTimes(1);
    },
  );
  it('bootstraps CSRF and keeps immutable write key/version strings', async () => {
    const fetcher = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ data: { csrfToken: 'before-login' } })),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ data: { csrfToken: 'session-token' } })),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({ data: { rowVersion: '9007199254740993' } }),
        ),
      );
    vi.stubGlobal('fetch', fetcher);
    await request('/auth/login', 'POST', { username: 'u', password: 'p' });
    await request(
      '/applications/1/draft',
      'PUT',
      { expectedVersion: '9007199254740992' },
      'same-key',
    );
    expect(fetcher.mock.calls[0]?.[0]).toBe('/api/v1/auth/csrf');
    expect(fetcher.mock.calls[1]?.[1].headers['X-CSRF-Token']).toBe(
      'before-login',
    );
    expect(fetcher.mock.calls[2]?.[1].headers).toMatchObject({
      'X-CSRF-Token': 'session-token',
      'Idempotency-Key': 'same-key',
    });
    expect(fetcher.mock.calls[2]?.[1].body).toBe(
      '{"expectedVersion":"9007199254740992"}',
    );
    expect(fetcher.mock.calls[2]?.[1].credentials).toBe('same-origin');
  });
  it('returns structured conflicts without replaying writes', async () => {
    const fetcher = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ csrfToken: 'token' })),
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            message: '版本冲突',
            fieldErrors: [{ path: 'expectedVersion', message: '已过期' }],
          }),
          { status: 409 },
        ),
      );
    vi.stubGlobal('fetch', fetcher);
    await expect(
      request(
        '/applications/1/submit',
        'POST',
        { expectedVersion: '1' },
        'key',
      ),
    ).rejects.toMatchObject({
      status: 409,
      message: '版本冲突',
      fieldErrors: [{ path: 'expectedVersion', message: '已过期' }],
    });
    expect(fetcher).toHaveBeenCalledTimes(2);
    expect(ApiError).toBeDefined();
  });
});
