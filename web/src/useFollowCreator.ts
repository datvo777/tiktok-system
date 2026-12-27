import { useMutation, useQueryClient } from '@tanstack/react-query';
import { followCreator, unfollowCreator, type CreatorProfile } from './api';

/** Single source for the creator profile cache key so queries and optimistic writes cannot drift. */
export function creatorQueryKey(creatorId: string) {
  return ['creator', creatorId] as const;
}

/**
 * Pure cache transition for optimistic follow/unfollow. Leaves the profile
 * untouched when it already matches `next` and clamps the count at zero so a
 * lagging cache can never render a negative follower total.
 */
export function applyOptimisticFollow(profile: CreatorProfile, next: boolean): CreatorProfile {
  if (profile.following === next) return profile;
  return {
    ...profile,
    following: next,
    followerCount: Math.max(0, profile.followerCount + (next ? 1 : -1)),
  };
}

/**
 * Shared optimistic follow/unfollow mutation used by both the feed rail and the
 * creator profile page so button state and follower count stay in step via the
 * `['creator', creatorId]` query cache.
 */
export function useFollowCreator(creatorId: string) {
  const queryClient = useQueryClient();
  const creatorKey = creatorQueryKey(creatorId);

  return useMutation({
    mutationFn: async (next: boolean) => {
      if (next) await followCreator(creatorId);
      else await unfollowCreator(creatorId);
      return next;
    },
    onMutate: async (next: boolean) => {
      // Cancel in-flight refetches so an older response cannot overwrite the optimistic write.
      await queryClient.cancelQueries({ queryKey: creatorKey });
      const previous = queryClient.getQueryData<CreatorProfile>(creatorKey);
      if (previous) {
        queryClient.setQueryData<CreatorProfile>(creatorKey, applyOptimisticFollow(previous, next));
      }
      return { previous };
    },
    onError: (_error, _next, context) => {
      if (context?.previous) queryClient.setQueryData(creatorKey, context.previous);
    },
    // Reconcile either way: success confirms the guess, failure has already
    // rolled back, and both want the server's real number.
    onSettled: () => void queryClient.invalidateQueries({ queryKey: creatorKey }),
  });
}
