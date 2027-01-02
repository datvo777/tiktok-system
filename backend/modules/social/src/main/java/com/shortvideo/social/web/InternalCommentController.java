package com.shortvideo.social.web;

import com.shortvideo.shared.security.AuthenticatedAccount;
import com.shortvideo.shared.security.Roles;
import com.shortvideo.social.domain.ModeratedComment;
import com.shortvideo.social.domain.SocialService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The moderator side of comments: reading a reported one and taking it down. */
@RestController
@RequestMapping("/internal/v1/comments")
@Tag(name = "Comments (internal)")
public class InternalCommentController {

    private final SocialService socialService;

    public InternalCommentController(SocialService socialService) {
        this.socialService = socialService;
    }

    @GetMapping("/{commentId}")
    @PreAuthorize(Roles.CAN_MODERATE)
    @Operation(summary = "A comment or reply as written, including a removed one")
    public ModeratedComment comment(@PathVariable UUID commentId) {
        return socialService.commentForModeration(commentId.toString());
    }

    @PostMapping("/{commentId}/remove")
    @PreAuthorize(Roles.CAN_MODERATE)
    @Operation(summary = "Remove a comment, and the replies under it when it is top-level")
    public ResponseEntity<Void> remove(
            @PathVariable UUID commentId,
            @AuthenticationPrincipal AuthenticatedAccount caller,
            @Valid @RequestBody SocialDtos.RemoveCommentRequest request) {
        socialService.removeCommentAsModerator(commentId.toString(), caller.accountId(), request.reason());
        return ResponseEntity.noContent().build();
    }
}
