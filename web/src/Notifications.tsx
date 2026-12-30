import { useState } from 'react';
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  getNotificationPreferences,
  getNotifications,
  markAllNotificationsRead,
  markNotificationRead,
  updateNotificationPreference,
  type NotificationItem,
  type NotificationPreference,
} from './api';
import { CheckIcon, CommentIcon, FlagIcon, HeartIcon, InboxIcon, UsersIcon } from './icons';
import { creatorPath, navigate, toPath, videoPath } from './router';
import { inboxPollMs, useRealtimeConnected } from './realtime';
import { relativeTime } from './ui';

/** Icon plus colour tone per notification kind, so the list scans at a glance. */
const TYPE_STYLE: Record<string, { tone: string; icon: React.ReactNode }> = {
  MODERATION_REJECTED: { tone: 'tone-danger', icon: <FlagIcon size={18} /> },
  MODERATION_REINSTATED: { tone: 'tone-success', icon: <CheckIcon size={18} /> },
  APPEAL_APPROVED: { tone: 'tone-success', icon: <CheckIcon size={18} /> },
  APPEAL_DENIED: { tone: 'tone-danger', icon: <FlagIcon size={18} /> },
  PROCESSING_READY: { tone: 'tone-success', icon: <CheckIcon size={18} /> },
  PROCESSING_FAILED: { tone: 'tone-danger', icon: <FlagIcon size={18} /> },
  VIDEO_PUBLISHED: { tone: 'tone-success', icon: <CheckIcon size={18} /> },
  VIDEO_SUSPENDED: { tone: 'tone-danger', icon: <FlagIcon size={18} /> },
  NEW_COMMENT: { tone: 'tone-brand', icon: <CommentIcon size={18} /> },
  COMMENT_REPLY: { tone: 'tone-brand', icon: <CommentIcon size={18} /> },
  COMMENT_MENTION: { tone: 'tone-brand', icon: <CommentIcon size={18} /> },
  NEW_FOLLOWER: { tone: 'tone-brand', icon: <UsersIcon size={18} /> },
  NEW_LIKE: { tone: 'tone-brand', icon: <HeartIcon size={18} filled /> },
};

/**
 * Video notifications whose target is not guaranteed to be publicly viewable via `/video/{id}`:
 * unpublished drafts, failed uploads, rejected/denied/suspended videos, and just-approved appeals
 * whose reinstatement runs asynchronously.
 */
const OWNER_VIDEO_TYPES = new Set([
  'PROCESSING_READY',
  'PROCESSING_FAILED',
  'MODERATION_REJECTED',
  'APPEAL_APPROVED',
  'APPEAL_DENIED',
  'VIDEO_SUSPENDED',
]);

const MY_VIDEOS_PATH = toPath({ view: { kind: 'feed' }, sheet: 'myVideos' });

/** Resolves the route to open when clicking a notification, or null when no safe target exists. */
export function notificationTarget(
  n: Pick<NotificationItem, 'type' | 'relatedVideoId' | 'relatedCommentId' | 'actorId' | 'actorDisplayName'>,
): string | null {
  if (OWNER_VIDEO_TYPES.has(n.type)) {
    return MY_VIDEOS_PATH;
  }
  if (n.relatedVideoId) {
    return videoPath(n.relatedVideoId, n.relatedCommentId);
  }
  if (n.type === 'NEW_FOLLOWER' && n.actorId && n.actorDisplayName) {
    return creatorPath(n.actorId);
  }
  return null;
}

const PREFERENCE_LABELS: Record<string, string> = {
  NEW_LIKE: 'Likes',
  NEW_COMMENT: 'Comments',
  COMMENT_REPLY: 'Replies',
  COMMENT_MENTION: 'Mentions',
  NEW_FOLLOWER: 'New followers',
};

/** Basic in-app notifications (brief section 20, Milestone 7). */
export function Notifications() {
  const queryClient = useQueryClient();
  const streamConnected = useRealtimeConnected();
  const [prefsOpen, setPrefsOpen] = useState(false);

  const list = useInfiniteQuery({
    queryKey: ['notifications'],
    queryFn: ({ pageParam }: { pageParam: string | null }) => getNotifications(pageParam),
    initialPageParam: null as string | null,
    getNextPageParam: (lastPage) => lastPage.nextCursor,
    refetchInterval: inboxPollMs(streamConnected),
  });

  const preferences = useQuery({
    queryKey: ['notificationPreferences'],
    queryFn: getNotificationPreferences,
    enabled: prefsOpen,
  });

  const togglePreference = useMutation({
    mutationFn: ({ type, enabled }: { type: string; enabled: boolean }) =>
      updateNotificationPreference(type, enabled),
    onSuccess: (updated: NotificationPreference[]) => {
      queryClient.setQueryData(['notificationPreferences'], updated);
    },
  });

  const markRead = useMutation({
    mutationFn: markNotificationRead,
    onSuccess: () => {
      markAll.reset();
      return queryClient.invalidateQueries({ queryKey: ['notifications'] });
    },
  });

  const markAll = useMutation({
    mutationFn: markAllNotificationsRead,
    onSuccess: () => {
      markRead.reset();
      return queryClient.invalidateQueries({ queryKey: ['notifications'] });
    },
  });

  const items: NotificationItem[] = list.data?.pages.flatMap((p) => p.items) ?? [];
  // Account-wide, not just this page: an inbox with a long history under-reported
  // the badge when it counted only the rows on screen.
  const unreadCount = list.data?.pages[0]?.unreadCount ?? 0;
  const newestItem = items[0];
  const actionError =
    (markAll.isError && ((markAll.error as Error)?.message || "Couldn't mark notifications as read.")) ||
    (markRead.isError && ((markRead.error as Error)?.message || "Couldn't mark notification as read.")) ||
    null;

  if (list.isPending) {
    return (
      <div className="empty">
        <div className="spinner" />
      </div>
    );
  }

  if (list.isError && items.length === 0) {
    return (
      <div className="empty">
        <InboxIcon />
        <span className="empty-text">Couldn't load notifications.</span>
        <button className="btn-ghost btn-sm" onClick={() => void list.refetch()}>
          Retry
        </button>
      </div>
    );
  }

  return (
    <div>
      <div className="sheet-toolbar">
        <span className="sheet-toolbar-label">
          {unreadCount > 0
            ? `${unreadCount} unread ${unreadCount === 1 ? 'notification' : 'notifications'}`
            : 'Inbox settings'}
        </span>
        <div className="notif-toolbar-actions">
          {unreadCount > 0 && (
            <button
              className="btn-ghost btn-sm"
              disabled={markAll.isPending}
              onClick={() =>
                markAll.mutate(
                  newestItem
                    ? { createdAt: newestItem.createdAt, notificationId: newestItem.notificationId }
                    : undefined,
                )
              }
            >
              {markAll.isPending ? 'Clearing…' : 'Mark all read'}
            </button>
          )}
          <button
            className="btn-ghost btn-sm"
            aria-expanded={prefsOpen}
            onClick={() => setPrefsOpen((open) => !open)}
          >
            {prefsOpen ? 'Hide settings' : 'Settings'}
          </button>
        </div>
      </div>

      {prefsOpen && (
        <div className="notif-prefs" data-testid="notification-preferences">
          {preferences.isPending ? (
            <span className="notif-pref-hint">Loading preferences…</span>
          ) : preferences.isError ? (
            <span className="notif-pref-hint">Could not load preferences.</span>
          ) : (
            (preferences.data ?? []).map((pref) => (
              <label key={pref.type} className="notif-pref-row">
                <span>{PREFERENCE_LABELS[pref.type] ?? pref.type}</span>
                <input
                  type="checkbox"
                  checked={pref.enabled}
                  disabled={togglePreference.isPending}
                  onChange={(e) =>
                    togglePreference.mutate({ type: pref.type, enabled: e.target.checked })
                  }
                />
              </label>
            ))
          )}
          {togglePreference.isError && (
            <span className="status-line is-error">
              {(togglePreference.error as Error)?.message || 'Could not update preference.'}
            </span>
          )}
          <span className="notif-pref-hint">
            Moderation, appeal, and processing updates stay enabled.
          </span>
        </div>
      )}

      {list.isError && items.length > 0 && (
        <div className="status-line is-error">
          <span>
            {list.isFetchNextPageError
              ? "Couldn't load older notifications."
              : "Couldn't refresh notifications."}
          </span>
          <button
            className="btn-ghost btn-sm"
            onClick={() => void (list.isFetchNextPageError ? list.fetchNextPage() : list.refetch())}
          >
            Retry
          </button>
        </div>
      )}

      {actionError && <div className="status-line is-error">{actionError}</div>}

      {items.length === 0 ? (
        <div className="empty">
          <InboxIcon />
          <span className="empty-text">No notifications yet.</span>
        </div>
      ) : (
        <ul className="notif-list">
          {items.map((n) => {
            const style = TYPE_STYLE[n.type];
            const target = notificationTarget(n);
            return (
              <li
                key={n.notificationId}
                data-testid={`notification-${n.notificationId}`}
                className={`notif-item${n.read ? '' : ' unread'}`}
              >
                <span className={`notif-icon ${style?.tone ?? ''}`}>
                  {style?.icon ?? <InboxIcon size={18} />}
                </span>
                <div className="notif-body">
                  {/* Opening a linked notification also marks it read, since
                      having looked at the thing is what "read" means. */}
                  {target ? (
                    <button
                      type="button"
                      className="notif-message notif-message-link"
                      onClick={() => {
                        if (!n.read) markRead.mutate(n.notificationId);
                        navigate(target);
                      }}
                    >
                      {n.message}
                    </button>
                  ) : (
                    <div className="notif-message">{n.message}</div>
                  )}
                  <div className="notif-foot">
                    <span className="notif-time" title={n.createdAt}>
                      {relativeTime(n.createdAt)}
                    </span>
                    {!n.read && (
                      <button
                        className="btn-ghost btn-sm"
                        onClick={() => markRead.mutate(n.notificationId)}
                        disabled={markRead.isPending}
                      >
                        Mark read
                      </button>
                    )}
                  </div>
                </div>
                {!n.read && <span className="notif-dot" />}
              </li>
            );
          })}
        </ul>
      )}

      {list.hasNextPage && (
        <button
          className="btn-ghost btn-sm comment-more"
          disabled={list.isFetchingNextPage}
          onClick={() => void list.fetchNextPage()}
        >
          {list.isFetchingNextPage ? 'Loading…' : 'Load older'}
        </button>
      )}
    </div>
  );
}
