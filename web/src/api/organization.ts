/** Explicit resource keys prevent a grantee user ID from becoming a grant revocation ID. */
export function administrativeTarget(
  resource: string,
  row: Record<string, unknown>,
): string {
  const key =
    resource === 'users'
      ? 'userId'
      : resource === 'departments'
        ? 'departmentId'
        : resource === 'grants'
          ? 'grantId'
          : '';
  if (!key || typeof row[key] !== 'string' || !row[key])
    throw new Error('服务器管理对象缺少资源主键，禁止写入');
  return row[key];
}
