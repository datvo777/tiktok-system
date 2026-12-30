package com.shortvideo.notification.domain;

/**
 * Shared notification type constants and read-time rendering for actor-backed social notifications.
 */
public final class NotificationTypes {

    public static final String NEW_LIKE = "NEW_LIKE";
    public static final String NEW_COMMENT = "NEW_COMMENT";
    public static final String COMMENT_REPLY = "COMMENT_REPLY";
    public static final String COMMENT_MENTION = "COMMENT_MENTION";
    public static final String NEW_FOLLOWER = "NEW_FOLLOWER";

    /**
     * Renders an English fallback sentence for an actor-backed notification using the actor's
     * current display name (or {@code "Someone"} when missing, locked, or deleted). Returns null
     * for notification types whose message is not actor-templated.
     */
    public static String renderActorMessage(String type, String actorDisplayName) {
        String name = actorDisplayName == null || actorDisplayName.isBlank() ? "Someone" : actorDisplayName;
        return switch (type) {
            case NEW_COMMENT -> name + " commented on your video.";
            case COMMENT_REPLY -> name + " replied to your comment.";
            case COMMENT_MENTION -> name + " mentioned you in a comment.";
            case NEW_LIKE -> name + " liked your video.";
            case NEW_FOLLOWER -> name + " followed you.";
            default -> null;
        };
    }

    /** Actor-name-free placeholder persisted for backward compatibility and event payloads. */
    public static String fallbackMessage(String type) {
        return renderActorMessage(type, null);
    }

    private NotificationTypes() {}
}
