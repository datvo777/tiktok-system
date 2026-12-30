import { describe, expect, it } from 'vitest';
import { notificationTarget } from '../Notifications';

const VIDEO_ID = '11111111-1111-1111-1111-111111111111';
const COMMENT_ID = '22222222-2222-2222-2222-222222222222';
const ACTOR_ID = '33333333-3333-3333-3333-333333333333';

describe('notificationTarget', () => {
  it.each([
    'PROCESSING_READY',
    'PROCESSING_FAILED',
    'MODERATION_REJECTED',
    'APPEAL_APPROVED',
    'APPEAL_DENIED',
    'VIDEO_SUSPENDED',
  ])('routes %s to My videos instead of the public video page', (type) => {
    expect(
      notificationTarget({
        type,
        relatedVideoId: VIDEO_ID,
        relatedCommentId: null,
        actorId: null,
        actorDisplayName: null,
      }),
    ).toBe('/?sheet=my-videos');
  });

  it('routes public video notifications to /video/{id}, preserving comment focus', () => {
    expect(
      notificationTarget({
        type: 'VIDEO_PUBLISHED',
        relatedVideoId: VIDEO_ID,
        relatedCommentId: null,
        actorId: null,
        actorDisplayName: null,
      }),
    ).toBe(`/video/${VIDEO_ID}`);

    expect(
      notificationTarget({
        type: 'NEW_COMMENT',
        relatedVideoId: VIDEO_ID,
        relatedCommentId: COMMENT_ID,
        actorId: ACTOR_ID,
        actorDisplayName: 'Alice',
      }),
    ).toBe(`/video/${VIDEO_ID}?comment=${COMMENT_ID}`);
  });

  it('routes NEW_FOLLOWER to the follower profile only when the actor is still eligible', () => {
    expect(
      notificationTarget({
        type: 'NEW_FOLLOWER',
        relatedVideoId: null,
        relatedCommentId: null,
        actorId: ACTOR_ID,
        actorDisplayName: 'Alice',
      }),
    ).toBe(`/creator/${ACTOR_ID}`);

    expect(
      notificationTarget({
        type: 'NEW_FOLLOWER',
        relatedVideoId: null,
        relatedCommentId: null,
        actorId: ACTOR_ID,
        actorDisplayName: null,
      }),
    ).toBeNull();
  });

  it('returns null when there is neither a video nor a navigable actor', () => {
    expect(
      notificationTarget({
        type: 'UNKNOWN',
        relatedVideoId: null,
        relatedCommentId: null,
        actorId: null,
        actorDisplayName: null,
      }),
    ).toBeNull();
  });
});
