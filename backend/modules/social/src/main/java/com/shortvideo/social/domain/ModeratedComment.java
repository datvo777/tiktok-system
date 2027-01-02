package com.shortvideo.social.domain;

import java.time.Instant;

/** A comment as a moderator sees it; {@code deletedAt} is null while it is still shown. */
public record ModeratedComment(
        String commentId,
        String videoId,
        String accountId,
        String body,
        Instant createdAt,
        String parentCommentId,
        Instant deletedAt) {}
