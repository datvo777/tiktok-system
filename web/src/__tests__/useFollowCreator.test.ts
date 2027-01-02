import { describe, expect, it } from 'vitest';
import type { CreatorProfile } from '../api';
import { applyOptimisticFollow, creatorQueryKey } from '../useFollowCreator';

const baseProfile: CreatorProfile = {
  accountId: 'creator-1',
  displayName: 'Creator',
  handle: 'creator',
  bio: null,
  followerCount: 10,
  followingCount: 3,
  following: false,
};

describe('creatorQueryKey', () => {
  it('keys creator profiles consistently', () => {
    expect(creatorQueryKey('abc')).toEqual(['creator', 'abc']);
  });
});

describe('applyOptimisticFollow', () => {
  it('increments followerCount when following', () => {
    expect(applyOptimisticFollow(baseProfile, true)).toEqual({
      ...baseProfile,
      following: true,
      followerCount: 11,
    });
  });

  it('decrements followerCount when unfollowing', () => {
    const following = { ...baseProfile, following: true, followerCount: 10 };
    expect(applyOptimisticFollow(following, false)).toEqual({
      ...baseProfile,
      following: false,
      followerCount: 9,
    });
  });

  it('clamps followerCount at zero', () => {
    const zero = { ...baseProfile, following: true, followerCount: 0 };
    expect(applyOptimisticFollow(zero, false)).toEqual({
      ...zero,
      following: false,
      followerCount: 0,
    });
  });

  it('is a no-op when following already matches the target state', () => {
    expect(applyOptimisticFollow(baseProfile, false)).toBe(baseProfile);
    const following = { ...baseProfile, following: true };
    expect(applyOptimisticFollow(following, true)).toBe(following);
  });
});
