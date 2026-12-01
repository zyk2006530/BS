import { describe, expect, it } from 'vitest';
import { administrativeTarget } from '../src/api/organization';
import { readFileSync } from 'node:fs';
describe('administrative HTTP identity contracts', () => {
  it('grant revocation uses grantId, never grantee userId or generic id', () => {
    expect(
      administrativeTarget('grants', {
        grantId: '9007199254740999',
        userId: '12',
        id: '13',
      }),
    ).toBe('9007199254740999');
    expect(() => administrativeTarget('grants', { userId: '12' })).toThrow(
      '禁止写入',
    );
  });
  it('department selection stays a PATCH target and users use userId', () => {
    expect(
      administrativeTarget('departments', {
        departmentId: '42',
        managerUserId: '8',
      }),
    ).toBe('42');
    expect(
      administrativeTarget('users', { userId: '8', departmentId: '42' }),
    ).toBe('8');
    expect(() => administrativeTarget('departments', { id: '42' })).toThrow(
      '禁止写入',
    );
  });
  it('wires resource-aware selection and rejected profile configuration version', () => {
    const source = readFileSync(
      new URL('../src/ServiceWorkspace.vue', import.meta.url),
      'utf8',
    );
    expect(source).toContain('administrativeTarget(resource.value, row)');
    expect(source).toContain(
      'expectedConfigVersion: profile.value.configVersion',
    );
    expect(source).toContain('/profile/confirmation-request');
    expect(source).toContain('/admin/grants');
    expect(source).toContain('enterpriseConfirmed: true');
    expect(source).toContain("method = 'PATCH'");
  });
});
