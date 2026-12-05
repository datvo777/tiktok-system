package com.shortvideo.eligibility.api;

/**
 * The durable eligibility allow behind public playback (brief section 8), shared by the endpoint that
 * issues a public session and the media gateway that re-checks it, so the two cannot drift apart.
 * Revocation is not covered here: each caller checks it in its own place in the authority order.
 *
 * <p>A {@code reason} says which conjunct failed. It is for logs: a viewer must not be told which.
 */
public sealed interface PublicEligibility {

    record Allowed(VideoEligibilityView video, String creatorAccountId) implements PublicEligibility {}

    record Refused(String reason) implements PublicEligibility {}

    /** A missing projection row is unknown state, and unknown denies (Rule 9). */
    static PublicEligibility evaluate(EligibilityDirectory directory, String videoId) {
        VideoEligibilityView video = directory
                .findVideoEligibility(videoId)
                .filter(VideoEligibilityView::isVideoEligible)
                .orElse(null);
        if (video == null) {
            return new Refused("Video is not publicly eligible");
        }
        return directory
                .findAccountEligibility(video.creatorId())
                .filter(AccountEligibilityView::isAccountEligible)
                .filter(account -> account.accountId() != null)
                .<PublicEligibility>map(account -> new Allowed(video, account.accountId()))
                .orElseGet(() -> new Refused("Creator account is not eligible"));
    }
}
