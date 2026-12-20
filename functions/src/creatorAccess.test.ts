import test from 'node:test';
import assert from 'node:assert/strict';
import { isCreatorApproved } from './creatorAccess';

test('only an explicitly approved active account has Creator access', () => {
  assert.equal(isCreatorApproved({ creatorApproved: true, accountStatus: 'ACTIVE' }), true);
  assert.equal(isCreatorApproved({ creatorApproved: true, accountStatus: 'PENDING' }), false);
  assert.equal(isCreatorApproved({ creatorApproved: false, accountStatus: 'ACTIVE' }), false);
  assert.equal(isCreatorApproved({}), false);
  assert.equal(isCreatorApproved(null), false);
});
