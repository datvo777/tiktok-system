package com.shortvideo.notification.domain;

/** The comment a notification is about; {@code parentCommentId} is null unless it is a reply. */
public record CommentReference(String commentId, String parentCommentId) {}
