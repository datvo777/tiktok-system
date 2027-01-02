package com.shortvideo.notification.web;

import com.shortvideo.notification.domain.NotificationExceptions;
import com.shortvideo.notification.domain.NotificationService;
import com.shortvideo.notification.domain.NotificationView;
import java.util.List;

public final class NotificationDtos {

    /**
     * @param unreadCount across the whole account, not just this page -- the
     *     badge previously counted only what the client had fetched.
     */
    public record NotificationListResponse(
            List<NotificationResponse> items, String nextCursor, long unreadCount) {
        public static NotificationListResponse from(NotificationService.NotificationPage page) {
            return new NotificationListResponse(
                    page.items().stream().map(NotificationResponse::from).toList(),
                    page.nextCursor(),
                    page.unreadCount());
        }
    }

    /**
     * Optional watermark identifying the newest notification the caller actually saw, so anything
     * that arrived between loading the list and clicking "Mark all read" stays unread.
     */
    public record MarkAllReadRequest(String upToCreatedAt, String upToNotificationId) {
        public java.time.Instant parsedCreatedAt() {
            if (upToCreatedAt == null || upToCreatedAt.isBlank()) {
                return null;
            }
            try {
                return java.time.Instant.parse(upToCreatedAt);
            } catch (java.time.format.DateTimeParseException e) {
                throw new NotificationExceptions.InvalidRequest("Invalid upToCreatedAt timestamp");
            }
        }

        public java.util.UUID parsedNotificationId() {
            if (upToNotificationId == null || upToNotificationId.isBlank()) {
                return null;
            }
            try {
                return java.util.UUID.fromString(upToNotificationId);
            } catch (IllegalArgumentException e) {
                throw new NotificationExceptions.InvalidRequest("Invalid upToNotificationId");
            }
        }
    }

    public record MarkAllReadResponse(int markedRead) {}

    public record NotificationPreferenceItem(String type, boolean enabled) {
        public static NotificationPreferenceItem from(NotificationService.PreferenceView view) {
            return new NotificationPreferenceItem(view.type(), view.enabled());
        }
    }

    public record NotificationPreferencesResponse(List<NotificationPreferenceItem> items) {
        public static NotificationPreferencesResponse from(List<NotificationService.PreferenceView> views) {
            return new NotificationPreferencesResponse(
                    views.stream().map(NotificationPreferenceItem::from).toList());
        }
    }

    public record UpdatePreferenceRequest(Boolean enabled) {}

    public record NotificationResponse(
            String notificationId,
            String type,
            String message,
            String relatedVideoId,
            boolean read,
            String createdAt,
            String relatedCommentId,
            String actorId,
            String actorDisplayName) {
        public static NotificationResponse from(NotificationView view) {
            return new NotificationResponse(
                    view.notificationId(),
                    view.type(),
                    view.message(),
                    view.relatedVideoId(),
                    view.read(),
                    view.createdAt().toString(),
                    view.relatedCommentId(),
                    view.actorId(),
                    view.actorDisplayName());
        }
    }

    private NotificationDtos() {}
}
