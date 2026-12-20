export function isCreatorApproved(account: unknown): boolean {
  if (account === null || typeof account !== 'object') return false;
  const record = account as Record<string, unknown>;
  return record.creatorApproved === true && record.accountStatus === 'ACTIVE';
}
