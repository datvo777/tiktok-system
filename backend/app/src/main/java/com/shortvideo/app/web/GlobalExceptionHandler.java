package com.shortvideo.app.web;

import com.shortvideo.account.domain.AccountExceptions;
import com.shortvideo.appeal.domain.AppealExceptions;
import com.shortvideo.feed.web.FeedExceptions;
import com.shortvideo.moderation.domain.ModerationExceptions;
import com.shortvideo.notification.domain.NotificationExceptions;
import com.shortvideo.playback.InvalidMediaPathException;
import com.shortvideo.playback.MediaAuthorizationException;
import com.shortvideo.playback.MediaRangeNotSatisfiableException;
import com.shortvideo.playback.MediaStreamsExhaustedException;
import com.shortvideo.publication.domain.PublicationExceptions;
import com.shortvideo.report.domain.ReportExceptions;
import com.shortvideo.search.domain.SearchRateLimitedException;
import com.shortvideo.search.domain.SearchUnavailableException;
import com.shortvideo.account.mfa.MfaExceptions;
import com.shortvideo.shared.revocation.RevocationConflictException;
import com.shortvideo.shared.security.MfaUnavailableException;
import com.shortvideo.shared.security.TooManyLoginAttemptsException;
import com.shortvideo.shared.security.TooManyRegistrationAttemptsException;
import com.shortvideo.social.domain.SocialExceptions;
import com.shortvideo.upload.domain.UploadExceptions;
import com.shortvideo.video.domain.VideoExceptions;
import jakarta.validation.ConstraintViolationException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Extends {@link ResponseEntityExceptionHandler} so Spring MVC's own exception
 * family keeps its correct status codes. A bare {@code @RestControllerAdvice} with
 * an {@code @ExceptionHandler(Exception.class)} catch-all swallows them: malformed
 * JSON ({@code HttpMessageNotReadableException}), a non-numeric path variable or
 * query parameter ({@code MethodArgumentTypeMismatchException}), an unsupported
 * method or media type — all of which are 4xx — were being reported as 500.
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * Authorization failures must reach Spring Security's {@code accessDeniedHandler},
     * which is what actually renders the 403 configured in {@code SecurityConfig}.
     *
     * <p>This advice runs inside {@code DispatcherServlet}, which is <em>before</em>
     * {@code ExceptionTranslationFilter} in the chain. Without this handler the
     * catch-all below claimed every {@code @PreAuthorize} denial first and answered
     * 500 — access was still correctly refused, but the status was wrong, the
     * denial was logged as an unhandled server error, and the admin client's
     * "403 means no ADMIN role" branch was unreachable. Rethrowing lets the
     * exception continue out to the filter that knows how to translate it.
     */
    @ExceptionHandler({AccessDeniedException.class, AuthorizationDeniedException.class})
    public void authorizationDenied(RuntimeException e) {
        throw e;
    }

    /**
     * Raised by {@code @Validated} on method parameters — e.g. the {@code @Min}/
     * {@code @Max} bounds on the moderation queue's page size. Distinct from
     * {@link MethodArgumentNotValidException}, which covers {@code @Valid} request
     * bodies, and previously fell through to the catch-all as a 500.
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ProblemDetail constraintViolation(ConstraintViolationException e) {
        ProblemDetail detail = problem(HttpStatus.BAD_REQUEST, "Validation failed", "One or more parameters are invalid");
        Map<String, String> errors = new LinkedHashMap<>();
        e.getConstraintViolations()
                .forEach(violation -> errors.putIfAbsent(
                        violation.getPropertyPath().toString(), violation.getMessage()));
        detail.setProperty("errors", errors);
        return detail;
    }

    /**
     * Raised before any password verification, so a throttled caller costs the
     * server nothing. Retry-After tells a well-behaved client when to come back
     * instead of leaving it to spin.
     */
    @ExceptionHandler(TooManyLoginAttemptsException.class)
    public ResponseEntity<ProblemDetail> tooManyLoginAttempts(TooManyLoginAttemptsException e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfter().toSeconds()))
                .body(problem(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Too many attempts",
                        "Too many sign-in attempts. Wait a moment and try again."));
    }

    /**
     * Raised before the password is hashed, so a throttled caller costs the
     * server nothing. Retry-After tells a well-behaved client when to come back.
     */
    @ExceptionHandler(TooManyRegistrationAttemptsException.class)
    public ResponseEntity<ProblemDetail> tooManyRegistrationAttempts(TooManyRegistrationAttemptsException e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfter().toSeconds()))
                .body(problem(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Too many attempts",
                        "Too many registration attempts. Wait a moment and try again."));
    }

    @ExceptionHandler(SearchUnavailableException.class)
    public ProblemDetail searchUnavailable(SearchUnavailableException e) {
        // A dependency being down, not this service failing — 503 tells the client to retry.
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Search unavailable", "Search is temporarily unavailable");
    }

    @ExceptionHandler(SearchRateLimitedException.class)
    public ResponseEntity<ProblemDetail> searchRateLimited(SearchRateLimitedException e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfter().toSeconds()))
                .body(problem(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Too many requests",
                        "Too many searches from this network. Try again shortly."));
    }

    @ExceptionHandler(UploadExceptions.TooManyOpenUploads.class)
    public ProblemDetail tooManyOpenUploads(UploadExceptions.TooManyOpenUploads e) {
        return problem(HttpStatus.CONFLICT, "Too many open uploads", e.getMessage());
    }

    @ExceptionHandler(UploadExceptions.IdempotencyKeyConflict.class)
    public ProblemDetail uploadIdempotencyConflict(UploadExceptions.IdempotencyKeyConflict e) {
        return problem(HttpStatus.CONFLICT, "Idempotency key already used", e.getMessage());
    }

    @ExceptionHandler(UploadExceptions.InvalidMetadata.class)
    public ProblemDetail invalidUploadMetadata(UploadExceptions.InvalidMetadata e) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid upload details", e.getMessage());
    }

    @ExceptionHandler(UploadExceptions.UploadRateLimited.class)
    public ResponseEntity<ProblemDetail> uploadRateLimited(UploadExceptions.UploadRateLimited e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfter().toSeconds()))
                .body(problem(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Too many uploads",
                        "You have started too many uploads recently. Try again later."));
    }

    @ExceptionHandler(UploadExceptions.UploadCapacityExceeded.class)
    public ResponseEntity<ProblemDetail> uploadCapacityExceeded(UploadExceptions.UploadCapacityExceeded e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfter().toSeconds()))
                .body(problem(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Upload capacity exceeded",
                        "Uploads are being started faster than the platform can absorb. Try again shortly."));
    }

    @ExceptionHandler(UploadExceptions.UploadBusy.class)
    public ProblemDetail uploadBusy(UploadExceptions.UploadBusy e) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Upload busy", "Please retry in a moment");
    }

    /** The object store being down is a dependency failure, not this service failing: retryable, and not an error-level log. */
    @ExceptionHandler(UploadExceptions.StorageUnavailable.class)
    public ResponseEntity<ProblemDetail> uploadStorageUnavailable(UploadExceptions.StorageUnavailable e) {
        log.warn("Object store unavailable: {}", e.getMessage(), e.getCause());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "5")
                .body(problem(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Storage unavailable",
                        "Upload storage is temporarily unavailable; retry shortly"));
    }

    @ExceptionHandler(UploadExceptions.AccountNotAllowedToUpload.class)
    public ProblemDetail uploadNotAllowed(UploadExceptions.AccountNotAllowedToUpload e) {
        return problem(HttpStatus.FORBIDDEN, "Upload not allowed", e.getMessage());
    }

    @ExceptionHandler(AccountExceptions.EmailAlreadyRegistered.class)
    public ProblemDetail conflict(AccountExceptions.EmailAlreadyRegistered e) {
        return problem(HttpStatus.CONFLICT, "Email already registered", e.getMessage());
    }

    /**
     * Both bad credentials and a non-active account answer 401 with the same
     * wording, so the response does not reveal which addresses are registered or
     * which accounts are suspended.
     */
    @ExceptionHandler({AccountExceptions.InvalidCredentials.class, AccountExceptions.AccountNotActive.class})
    public ProblemDetail unauthorized(RuntimeException e) {
        return problem(HttpStatus.UNAUTHORIZED, "Unauthorized", "Invalid email or password");
    }

    // ---- second factor: each answer carries a stable `code`, since a status alone cannot tell them apart ----

    @ExceptionHandler(MfaExceptions.InvalidCode.class)
    public ProblemDetail invalidMfaCode(MfaExceptions.InvalidCode e) {
        ProblemDetail problem = problem(HttpStatus.UNAUTHORIZED, "Unauthorized", e.getMessage());
        problem.setProperty("code", "INVALID_MFA_CODE");
        return problem;
    }

    @ExceptionHandler(MfaExceptions.PendingSignInInvalid.class)
    public ProblemDetail pendingSignInInvalid(MfaExceptions.PendingSignInInvalid e) {
        ProblemDetail problem = problem(HttpStatus.UNAUTHORIZED, "Unauthorized", e.getMessage());
        problem.setProperty("code", "MFA_TOKEN_INVALID");
        return problem;
    }

    @ExceptionHandler(MfaExceptions.PasswordIncorrect.class)
    public ProblemDetail mfaPasswordIncorrect(MfaExceptions.PasswordIncorrect e) {
        ProblemDetail problem = problem(HttpStatus.FORBIDDEN, "Forbidden", e.getMessage());
        problem.setProperty("code", "PASSWORD_INCORRECT");
        return problem;
    }

    @ExceptionHandler({MfaExceptions.AlreadyEnrolled.class, MfaExceptions.NoPendingEnrollment.class})
    public ProblemDetail mfaEnrolmentState(RuntimeException e) {
        ProblemDetail problem = problem(HttpStatus.CONFLICT, "Conflict", e.getMessage());
        problem.setProperty("code", e instanceof MfaExceptions.AlreadyEnrolled
                ? "MFA_ALREADY_ENROLLED" : "MFA_NO_PENDING_ENROLLMENT");
        return problem;
    }

    @ExceptionHandler(MfaUnavailableException.class)
    public ResponseEntity<ProblemDetail> mfaUnavailable(MfaUnavailableException e) {
        ProblemDetail problem = problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                "Could not check the code right now. Try again shortly.");
        problem.setProperty("code", "MFA_UNAVAILABLE");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfter().toSeconds()))
                .body(problem);
    }

    /** Malformed, reserved or taken — all things the person can fix by typing something else. */
    @ExceptionHandler({AccountExceptions.InvalidHandle.class, AccountExceptions.InvalidProfile.class})
    public ProblemDetail invalidProfileField(RuntimeException e) {
        return problem(HttpStatus.CONFLICT, "Invalid profile", e.getMessage());
    }

    @ExceptionHandler(AccountExceptions.AccountNotFound.class)
    public ProblemDetail notFound(AccountExceptions.AccountNotFound e) {
        return problem(HttpStatus.NOT_FOUND, "Not found", e.getMessage());
    }

    @ExceptionHandler({AccountExceptions.CannotSuspendSelf.class, AccountExceptions.CannotSuspendLastAdmin.class})
    public ProblemDetail invalidAccountSuspension(RuntimeException e) {
        return problem(HttpStatus.CONFLICT, "Invalid account state change", e.getMessage());
    }

    @ExceptionHandler(InvalidMediaPathException.class)
    public ProblemDetail badMediaPath(InvalidMediaPathException e) {
        // No media bytes, and no echo of the rejected path.
        return problem(HttpStatus.BAD_REQUEST, "Invalid media path", "The requested asset path is not valid");
    }

    @ExceptionHandler(MediaAuthorizationException.Unauthorized.class)
    public ProblemDetail mediaUnauthorized(MediaAuthorizationException.Unauthorized e) {
        return problem(HttpStatus.UNAUTHORIZED, "Unauthorized", "Valid playback credentials are required");
    }

    @ExceptionHandler(MediaAuthorizationException.Forbidden.class)
    public ProblemDetail mediaForbidden(MediaAuthorizationException.Forbidden e) {
        return problem(HttpStatus.FORBIDDEN, "Forbidden", "Playback is not authorized for this request");
    }

    @ExceptionHandler(MediaAuthorizationException.Unavailable.class)
    public ProblemDetail mediaUnavailable(MediaAuthorizationException.Unavailable e) {
        log.warn("Media authorization state unavailable", e);
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Unavailable", "Unable to establish playback safety");
    }

    @ExceptionHandler(MediaAuthorizationException.ObjectMissing.class)
    public ProblemDetail mediaObjectMissing(MediaAuthorizationException.ObjectMissing e) {
        return problem(HttpStatus.NOT_FOUND, "Not found", "The requested media object was not found");
    }

    /** RFC 9110 §15.5.17: 416 must carry the object's true size so a client can retry. */
    @ExceptionHandler(MediaRangeNotSatisfiableException.class)
    public ResponseEntity<ProblemDetail> mediaRangeNotSatisfiable(MediaRangeNotSatisfiableException e) {
        return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                .header(HttpHeaders.CONTENT_RANGE, "bytes */" + e.totalSize())
                .body(problem(
                        HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE,
                        "Range not satisfiable",
                        "The requested byte range lies outside this object"));
    }

    /** Backpressure, not failure: tell the client to come back rather than truncating a 200. */
    @ExceptionHandler(MediaStreamsExhaustedException.class)
    public ResponseEntity<ProblemDetail> mediaStreamsExhausted(MediaStreamsExhaustedException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(problem(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Busy",
                        "The media gateway is at capacity; retry shortly"));
    }

    @ExceptionHandler(VideoExceptions.PlaybackSessionRateLimited.class)
    public ResponseEntity<ProblemDetail> playbackSessionRateLimited(VideoExceptions.PlaybackSessionRateLimited e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfter().toSeconds()))
                .body(problem(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Too many requests",
                        "Too many videos were requested from this network. Try again shortly."));
    }

    @ExceptionHandler({VideoExceptions.VideoNotFound.class, UploadExceptions.UploadNotFound.class})
    public ProblemDetail notFoundGeneric(RuntimeException e) {
        return problem(HttpStatus.NOT_FOUND, "Not found", e.getMessage());
    }

    @ExceptionHandler({
        VideoExceptions.NotVideoOwner.class,
        VideoExceptions.VideoNotReady.class
    })
    public ProblemDetail forbiddenGeneric(RuntimeException e) {
        return problem(HttpStatus.FORBIDDEN, "Forbidden", e.getMessage());
    }

    @ExceptionHandler(UploadExceptions.UploadExpired.class)
    public ProblemDetail uploadExpired(UploadExceptions.UploadExpired e) {
        return problem(HttpStatus.GONE, "Upload expired", e.getMessage());
    }

    /** No object yet: the client may retry complete once its upload finishes. */
    @ExceptionHandler(UploadExceptions.UploadObjectMissing.class)
    public ProblemDetail uploadObjectMissing(UploadExceptions.UploadObjectMissing e) {
        ProblemDetail problem = problem(HttpStatus.CONFLICT, "Upload invalid", e.getMessage());
        problem.setProperty("code", "UPLOAD_OBJECT_MISSING");
        return problem;
    }

    /** The object was replaced mid-verification: completing again re-reads it, so this can be retried at once. */
    @ExceptionHandler(UploadExceptions.UploadChangedDuringVerification.class)
    public ProblemDetail uploadChangedDuringVerification(UploadExceptions.UploadChangedDuringVerification e) {
        ProblemDetail problem = problem(HttpStatus.CONFLICT, "Upload invalid", e.getMessage());
        problem.setProperty("code", "UPLOAD_CHANGED_DURING_VERIFICATION");
        return problem;
    }

    /** The object is there but its size is outside the allowed range: retrying cannot help, the client must upload again. */
    @ExceptionHandler(UploadExceptions.UploadSizeOutOfRange.class)
    public ProblemDetail uploadSizeOutOfRange(UploadExceptions.UploadSizeOutOfRange e) {
        ProblemDetail problem = problem(HttpStatus.CONFLICT, "Upload invalid", e.getMessage());
        problem.setProperty("code", "UPLOAD_SIZE_OUT_OF_RANGE");
        return problem;
    }

    @ExceptionHandler({
        ModerationExceptions.ModerationRecordNotFound.class,
        PublicationExceptions.PublicationNotFound.class,
        AppealExceptions.AppealNotFound.class
    })
    public ProblemDetail moderationOrPublicationNotFound(RuntimeException e) {
        return problem(HttpStatus.NOT_FOUND, "Not found", e.getMessage());
    }

    @ExceptionHandler(PublicationExceptions.PublicationSuspended.class)
    public ProblemDetail publicationSuspended(PublicationExceptions.PublicationSuspended e) {
        return problem(HttpStatus.CONFLICT, "Video suspended", e.getMessage());
    }

    @ExceptionHandler(PublicationExceptions.PublishRateLimited.class)
    public ResponseEntity<ProblemDetail> publishRateLimited(PublicationExceptions.PublishRateLimited e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfter().toSeconds()))
                .body(problem(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Too many changes",
                        "You have changed this too many times recently. Try again later."));
    }

    @ExceptionHandler(PublicationExceptions.NotVideoOwner.class)
    public ProblemDetail notPublicationOwner(PublicationExceptions.NotVideoOwner e) {
        return problem(HttpStatus.FORBIDDEN, "Forbidden", e.getMessage());
    }

    @ExceptionHandler({
        AppealExceptions.NotEligibleForAppeal.class,
        AppealExceptions.AppealNotPending.class,
        AppealExceptions.AppealChanged.class,
        AppealExceptions.RejectionChanged.class
    })
    public ProblemDetail appealInvalid(RuntimeException e) {
        return problem(HttpStatus.CONFLICT, "Appeal invalid", e.getMessage());
    }

    @ExceptionHandler(AppealExceptions.OwnAppeal.class)
    public ProblemDetail appealOwn(AppealExceptions.OwnAppeal e) {
        return problem(HttpStatus.FORBIDDEN, "Conflict of interest", e.getMessage());
    }

    @ExceptionHandler(AppealExceptions.ResubmitTooSoon.class)
    public ResponseEntity<ProblemDetail> appealResubmitTooSoon(AppealExceptions.ResubmitTooSoon e) {
        // Rounded up: a Retry-After of 0 would invite a retry that is refused again.
        long seconds = e.retryAfter().plusSeconds(1).toSeconds();
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(seconds))
                .body(problem(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Too soon to appeal again",
                        "This appeal was denied recently. Try again later."));
    }

    @ExceptionHandler(NotificationExceptions.NotificationNotFound.class)
    public ProblemDetail notificationNotFound(NotificationExceptions.NotificationNotFound e) {
        return problem(HttpStatus.NOT_FOUND, "Not found", e.getMessage());
    }

    @ExceptionHandler(SocialExceptions.VideoNotEligible.class)
    public ProblemDetail videoNotEligible(SocialExceptions.VideoNotEligible e) {
        return problem(HttpStatus.NOT_FOUND, "Not found", e.getMessage());
    }

    @ExceptionHandler(SocialExceptions.CreatorNotFound.class)
    public ProblemDetail creatorNotFound(SocialExceptions.CreatorNotFound e) {
        return problem(HttpStatus.NOT_FOUND, "Not found", e.getMessage());
    }

    @ExceptionHandler(SocialExceptions.CannotFollowSelf.class)
    public ProblemDetail cannotFollowSelf(SocialExceptions.CannotFollowSelf e) {
        return problem(HttpStatus.CONFLICT, "Invalid follow", e.getMessage());
    }

    @ExceptionHandler(SocialExceptions.CommentRateLimited.class)
    public ResponseEntity<ProblemDetail> commentRateLimited(SocialExceptions.CommentRateLimited e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfter().toSeconds()))
                .body(problem(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Too many comments",
                        "You have commented too many times recently. Try again later."));
    }

    @ExceptionHandler(SocialExceptions.WriteRateLimited.class)
    public ResponseEntity<ProblemDetail> socialWriteRateLimited(SocialExceptions.WriteRateLimited e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfter().toSeconds()))
                .body(problem(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Too many requests",
                        "You have done that too many times recently. Try again later."));
    }

    @ExceptionHandler(SocialExceptions.ReadRateLimited.class)
    public ResponseEntity<ProblemDetail> socialReadRateLimited(SocialExceptions.ReadRateLimited e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfter().toSeconds()))
                .body(problem(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Too many requests",
                        "Too many requests from this network. Try again shortly."));
    }

    @ExceptionHandler(SocialExceptions.IdempotencyKeyConflict.class)
    public ProblemDetail commentIdempotencyConflict(SocialExceptions.IdempotencyKeyConflict e) {
        return problem(HttpStatus.CONFLICT, "Idempotency key already used", e.getMessage());
    }

    @ExceptionHandler(SocialExceptions.CommentNotFound.class)
    public ProblemDetail commentNotFound(SocialExceptions.CommentNotFound e) {
        return problem(HttpStatus.NOT_FOUND, "Not found", e.getMessage());
    }

    @ExceptionHandler({ReportExceptions.SubjectNotFound.class, ReportExceptions.ReportNotFound.class})
    public ProblemDetail reportSubjectNotFound(RuntimeException e) {
        return problem(HttpStatus.NOT_FOUND, "Not found", e.getMessage());
    }

    @ExceptionHandler(ReportExceptions.CannotReportSelf.class)
    public ProblemDetail cannotReportSelf(ReportExceptions.CannotReportSelf e) {
        return problem(HttpStatus.CONFLICT, "Invalid report", e.getMessage());
    }

    /** A cursor this service did not issue is a client bug, not a missing page. */
    @ExceptionHandler({SocialExceptions.InvalidCursor.class, NotificationExceptions.InvalidCursor.class})
    public ProblemDetail invalidCursor(RuntimeException e) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid cursor", e.getMessage());
    }

    @ExceptionHandler(NotificationExceptions.InvalidRequest.class)
    public ProblemDetail invalidNotificationRequest(NotificationExceptions.InvalidRequest e) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid request", e.getMessage());
    }

    /** Ineligible and revoked are reported the same way as missing, by design. */
    @ExceptionHandler(FeedExceptions.FeedItemNotFound.class)
    public ProblemDetail feedItemNotFound(FeedExceptions.FeedItemNotFound e) {
        return problem(HttpStatus.NOT_FOUND, "Not found", e.getMessage());
    }

    /** Someone else's collection id is indistinguishable from a missing one, by design. */
    @ExceptionHandler(SocialExceptions.CollectionNotFound.class)
    public ProblemDetail collectionNotFound(SocialExceptions.CollectionNotFound e) {
        return problem(HttpStatus.NOT_FOUND, "Not found", e.getMessage());
    }

    @ExceptionHandler(SocialExceptions.CollectionNameTaken.class)
    public ProblemDetail collectionNameTaken(SocialExceptions.CollectionNameTaken e) {
        return problem(HttpStatus.CONFLICT, "Name already used", e.getMessage());
    }

    @ExceptionHandler(SocialExceptions.InvalidCollectionName.class)
    public ProblemDetail invalidCollectionName(SocialExceptions.InvalidCollectionName e) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid name", e.getMessage());
    }

    @ExceptionHandler(SocialExceptions.CollectionLimitReached.class)
    public ProblemDetail collectionLimitReached(SocialExceptions.CollectionLimitReached e) {
        return problem(HttpStatus.CONFLICT, "Limit reached", e.getMessage());
    }

    @ExceptionHandler(ModerationExceptions.InvalidCursor.class)
    public ProblemDetail invalidCursor(ModerationExceptions.InvalidCursor e) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid cursor", e.getMessage());
    }

    /**
     * An override rather than a second {@code @ExceptionHandler}: the base class
     * already maps this type, and declaring it again here is an ambiguous mapping
     * that fails at context startup. Overriding keeps the per-field {@code errors}
     * map the clients rely on.
     */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException e,
            HttpHeaders headers,
            HttpStatusCode status,
            WebRequest request) {
        ProblemDetail detail = problem(HttpStatus.BAD_REQUEST, "Validation failed", "One or more fields are invalid");
        Map<String, String> errors = new LinkedHashMap<>();
        e.getBindingResult().getFieldErrors()
                .forEach(fieldError -> errors.putIfAbsent(fieldError.getField(), fieldError.getDefaultMessage()));
        detail.setProperty("errors", errors);
        return ResponseEntity.badRequest().body(detail);
    }

    /**
     * Two writers changed the same aggregate at once and the version check refused the second. The
     * first write stands and nothing was lost; the caller can reload and decide again, which is what
     * 409 says. Left unhandled it reached the catch-all below as a 500.
     */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ProblemDetail concurrentModification(OptimisticLockingFailureException e) {
        log.info("Concurrent modification refused: {}", e.getMessage());
        return problem(HttpStatus.CONFLICT, "Conflict", "The resource was changed by someone else; reload and try again");
    }

    /**
     * Lifting a block that was set by a different decision than the one the caller is reversing.
     * Nothing was changed (the caller's transaction rolled back), and the caller has to look at the
     * subject's current state before deciding again, which is what 409 says.
     */
    @ExceptionHandler(RevocationConflictException.class)
    public ProblemDetail revocationConflict(RevocationConflictException e) {
        log.warn("Revocation clear refused: {}", e.getMessage());
        return problem(
                HttpStatus.CONFLICT,
                "Conflict",
                "The block on this item was set by a different decision; nothing was changed. Reload it and review its current state");
    }

    /**
     * The database could not be reached or did not answer in time: an exhausted pool, a restart, a
     * failover, a statement timeout. That is a dependency being down, not this service failing, so
     * the answer is 503 with Retry-After, which a client can act on, instead of the catch-all's 500,
     * which reads as a bug and which clients do not retry. A warning rather than an error with a
     * stack trace: during an outage every request lands here and the trace repeats the same cause.
     *
     * <p>Deliberately narrow. Constraint violations and other data errors are still ours to fix and
     * stay 500; an optimistic-lock conflict has its own 409 above.
     */
    @ExceptionHandler({
        DataAccessResourceFailureException.class,
        QueryTimeoutException.class,
        CannotCreateTransactionException.class
    })
    public ResponseEntity<ProblemDetail> databaseUnavailable(Exception e) {
        log.warn("Database unavailable: {}", e.toString());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "5")
                .body(problem(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Temporarily unavailable",
                        "The service is temporarily unavailable. Try again shortly."));
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail unexpected(Exception e) {
        log.error("Unhandled exception", e);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error", "Unexpected error");
    }

    private ProblemDetail problem(HttpStatus status, String title, String detail) {
        ProblemDetail problem = ProblemDetail.forStatus(status);
        problem.setTitle(title);
        problem.setDetail(detail);
        return problem;
    }
}
