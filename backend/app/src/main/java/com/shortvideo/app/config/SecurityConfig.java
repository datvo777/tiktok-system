package com.shortvideo.app.config;

import com.shortvideo.shared.revocation.DurableRevocationReader;
import com.shortvideo.shared.revocation.RevocationCache;
import com.shortvideo.shared.security.CredentialFreshnessCache;
import com.shortvideo.shared.security.CredentialFreshnessReader;
import com.shortvideo.shared.security.RoleFreshnessCache;
import com.shortvideo.shared.security.RoleFreshnessReader;
import com.shortvideo.shared.security.JwtAuthenticationFilter;
import com.shortvideo.shared.security.JwtService;
import com.shortvideo.shared.security.SessionCookies;
import com.shortvideo.shared.security.SessionTokenDenyList;
import com.shortvideo.shared.security.Roles;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    private static final int MIN_SCRAPE_TOKEN_LENGTH = 32;
    /** The value in .env.example. It is published, so it reads /actuator/prometheus for anyone who has seen the repository. */
    static final String SAMPLE_SCRAPE_TOKEN = "local-dev-metrics-token-change-me-0123456789";

    @Bean
    public PasswordEncoder passwordEncoder() {
        // BCrypt for the local MVP (brief section 12.1). Argon2id is the other
        // sanctioned choice; do not downgrade to an unsalted digest.
        return new BCryptPasswordEncoder(10);
    }

    @Bean
    public JwtAuthenticationFilter jwtAuthenticationFilter(
            JwtService jwtService,
            SessionCookies sessionCookies,
            SessionTokenDenyList denyList,
            RevocationCache revocationCache,
            DurableRevocationReader revocationReader,
            CredentialFreshnessCache credentialFreshnessCache,
            CredentialFreshnessReader credentialFreshnessReader,
            RoleFreshnessCache roleFreshnessCache,
            RoleFreshnessReader roleFreshnessReader) {
        return new JwtAuthenticationFilter(
                jwtService,
                sessionCookies,
                denyList,
                revocationCache,
                revocationReader,
                credentialFreshnessCache,
                credentialFreshnessReader,
                roleFreshnessCache,
                roleFreshnessReader);
    }

    /**
     * Whether the OpenAPI document and Swagger UI are reachable without
     * authentication.
     *
     * <p>Left open, those two paths enumerate the complete API surface —
     * including every {@code /internal/**} admin route — to anyone who can reach
     * the host. That is a fine trade locally and a poor one anywhere else, so the
     * default is closed and a deployment has to opt in:
     * {@code shortvideo.security.public-api-docs=true}.
     */
    @Bean
    public SecurityFilterChain filterChain(
            HttpSecurity http,
            JwtAuthenticationFilter jwtFilter,
            @Value("${shortvideo.security.public-api-docs:false}") boolean publicApiDocs,
            @Value("${shortvideo.metrics.scrape-token:}") String metricsScrapeToken,
            @Value("${shortvideo.jwt.allow-insecure-secret:false}") boolean allowInsecure,
            com.shortvideo.shared.security.MfaProperties mfa,
            org.springframework.beans.factory.ObjectProvider<com.shortvideo.notification.realtime.StreamOpenGate> streamGate)
            throws Exception {
        requireUsableScrapeToken(metricsScrapeToken, allowInsecure);
        http
                // Stateless bearer/cookie auth. Cross-site POSTs cannot carry the
                // SameSite=Lax session cookie, which is what stands in for CSRF
                // tokens locally. Relaxing SameSite means adding CSRF tokens back.
                .csrf(csrf -> csrf.disable())
                .cors(cors -> cors.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // A request that returned a SseEmitter (or any async result) is dispatched a
                        // second time when it completes. That dispatch is the container finishing a
                        // request that was already authorised, and it cannot be started from outside.
                        // Authorising it again fails: the JWT filter does not run on async dispatch
                        // (and could not succeed if it did, since /auth/refresh revokes the very token
                        // the stream was opened with), so the response was cut off with "Unable to
                        // handle the Spring Security Exception because the response is already
                        // committed" instead of ending cleanly.
                        .dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ASYNC).permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/accounts").permitAll()
                        .requestMatchers("/api/v1/auth/login", "/api/v1/auth/logout").permitAll()
                        // The second step of signing in: identified by the pending token from the password step,
                        // not by a session, because there is none yet. Absent (404) when the factor is off.
                        .requestMatchers("/api/v1/auth/mfa/verify").permitAll()
                        // Container probes only. The aggregate /actuator/health
                        // response carries datasource URLs, broker addresses and
                        // disk paths, so it is not public even though liveness and
                        // readiness are — and neither of those discloses detail.
                        .requestMatchers("/actuator/health/liveness", "/actuator/health/readiness").permitAll()
                        // Public only where a deployment has explicitly said so;
                        // otherwise admin-only, like the rest of the internal surface.
                        .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html")
                        .access((authentication, context) -> new AuthorizationDecision(
                                publicApiDocs
                                        || (authentication.get() != null
                                                && authentication.get().getAuthorities().stream()
                                                        .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority())))))
                        // Prometheus has no session, so it presents a shared token (see
                        // MetricsScrapeFilter) that yields a role valid for this one route.
                        // Admins keep access; nothing else under /actuator is opened.
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus")
                        .hasAnyRole("ADMIN", MetricsScrapeFilter.ROLE)
                        // Everything else actuator exposes — the aggregate health
                        // report, prometheus, metrics, info — enumerates internal
                        // topology and is admin-only.
                        .requestMatchers("/actuator/**").hasRole("ADMIN")
                        // The admin API. Staff roles are judged here, in one place, and again by each controller.
                        //
                        // A moderator reaches only the routes listed next: the review queue, the report queue,
                        // reading and removing a comment, and quarantine, the reversible hold a report may
                        // call for (lifting it, and removing the video, are ADMIN). Everything else under
                        // /internal, including a route added later, is ADMIN-only until it is deliberately
                        // listed here.
                        .requestMatchers(
                                HttpMethod.GET,
                                "/internal/v1/videos/*",
                                "/internal/v1/reports/open",
                                "/internal/v1/comments/*")
                        .access(internalAccess(mfa, Roles.MODERATING))
                        .requestMatchers(
                                HttpMethod.POST,
                                "/internal/v1/videos/*/approve",
                                "/internal/v1/videos/*/reject",
                                "/internal/v1/videos/*/quarantine",
                                "/internal/v1/videos/*/moderator-playback-session",
                                "/internal/v1/reports/*/resolve",
                                "/internal/v1/comments/*/remove")
                        .access(internalAccess(mfa, Roles.MODERATING))
                        .requestMatchers("/internal/**")
                        .access(internalAccess(mfa, java.util.Set.of(Roles.ADMIN)))
                        // ---------------------------------------------------------------
                        // The anonymous read tier.
                        //
                        // Everything below is public *content*: what the feed would
                        // already show any signed-in stranger. Nothing here is
                        // viewer-specific, and nothing here writes.
                        //
                        // Reading is what makes a shared link, a search result or a
                        // creator page worth anything — with the whole API behind a
                        // session, every one of those terminated at a signup wall.
                        // Participating still requires an account: liking,
                        // commenting, following, saving, reporting and uploading are
                        // all POST/DELETE and none of them are listed here.
                        //
                        // GET-only, and enumerated one route at a time rather than by
                        // prefix, so that adding an endpoint under one of these paths
                        // is private by default and becomes public only deliberately.
                        // ---------------------------------------------------------------
                        .requestMatchers(HttpMethod.GET, "/api/v1/feed").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/feed/videos/*").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/search").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/creators/*").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/creators/*/videos").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/videos/*/poster").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/videos/*/counts").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/videos/*/comments").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/videos/*/comments/*").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/videos/*/comments/*/replies").permitAll()
                        // Minting a public playback session: the endpoint itself
                        // re-checks the full eligibility invariant and binds the
                        // token to a signed device cookie, so this is not a way to
                        // reach anything the feed would not already list.
                        .requestMatchers(HttpMethod.POST, "/api/v1/videos/*/public-playback-session").permitAll()

                        // Media was already authorized per request by the gateway
                        // (Rule 18) — this line was a second, coarser lock in front
                        // of it. Removing it lets a signed-out viewer play a public
                        // video; the gateway still requires a valid playback cookie
                        // AND a matching identity, which for a signed-out viewer is
                        // the signed device cookie. The filter continues to ignore
                        // bearer tokens on this path (Rule 17).
                        .requestMatchers("/media/**").permitAll()

                        // Everything not named above: private.
                        .anyRequest().authenticated())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) -> {
                            if (request.getAttribute(JwtAuthenticationFilter.AUTH_STATE_UNAVAILABLE) != null) {
                                // Random, so clients that were all refused by the same blip do not all come back together.
                                response.setHeader("Retry-After", String.valueOf(
                                        java.util.concurrent.ThreadLocalRandom.current().nextInt(3, 11)));
                                writeProblem(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                                        "Service Unavailable", "Could not verify the session right now. Try again shortly.",
                                        "AUTH_STATE_UNAVAILABLE");
                                return;
                            }
                            if (request.getAttribute(JwtAuthenticationFilter.SESSION_LIFETIME_EXCEEDED) != null) {
                                // A different answer to the same status, so the client can tell "your session
                                // reached its limit, sign in again" from "your credentials are wrong".
                                writeProblem(response, HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized",
                                        "Your session has reached its maximum length. Sign in again.",
                                        "SESSION_LIFETIME_EXCEEDED");
                                return;
                            }
                            writeProblem(response, HttpServletResponse.SC_UNAUTHORIZED,
                                    "Unauthorized", "Valid credentials are required");
                        })
                        .accessDeniedHandler((request, response, deniedException) -> {
                            if (request.getAttribute(JwtAuthenticationFilter.MFA_REQUIRED) != null) {
                                writeProblem(response, HttpServletResponse.SC_FORBIDDEN, "Forbidden",
                                        "This area needs a sign-in with a second factor.", "MFA_REQUIRED");
                                return;
                            }
                            writeProblem(response, HttpServletResponse.SC_FORBIDDEN,
                                    "Forbidden", "You may not access this resource");
                        }))
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class);

        // First of the three: a refused open must cost nothing, so it is turned away before the JWT
        // filter does its Redis and PostgreSQL lookups. Absent unless realtime is enabled.
        com.shortvideo.notification.realtime.StreamOpenGate gate = streamGate.getIfAvailable();
        if (gate != null) {
            http.addFilterBefore(
                    new com.shortvideo.notification.realtime.StreamOpenGateFilter(gate), JwtAuthenticationFilter.class);
        }

        if (!metricsScrapeToken.isEmpty()) {
            // Ahead of the JWT filter, which leaves an already-authenticated request alone.
            http.addFilterBefore(new MetricsScrapeFilter(metricsScrapeToken), JwtAuthenticationFilter.class);
        }

        return http.build();
    }

    /**
     * Whether the caller holds one of {@code roles} and, when the second factor is on and their role
     * requires it, signed in with one. The 403 for a missing factor is marked so the response can say
     * why, and a client can send the person to enrol or sign in again.
     */
    private static org.springframework.security.authorization.AuthorizationManager<
                    org.springframework.security.web.access.intercept.RequestAuthorizationContext>
            internalAccess(com.shortvideo.shared.security.MfaProperties mfa, java.util.Set<String> roles) {
        return (authentication, context) -> {
            var who = authentication.get();
            boolean entitled = who != null && who.isAuthenticated() && who.getAuthorities().stream()
                    .anyMatch(a -> roles.contains(a.getAuthority().replaceFirst("^ROLE_", "")));
            if (!entitled) {
                return new AuthorizationDecision(false);
            }
            if (mfa.isEnabled()
                    && who.getPrincipal() instanceof com.shortvideo.shared.security.AuthenticatedAccount caller
                    && mfa.getRequiredRoles().stream().anyMatch(caller.roles()::contains)
                    && !caller.hasSecondFactor()) {
                context.getRequest().setAttribute(JwtAuthenticationFilter.MFA_REQUIRED, Boolean.TRUE);
                return new AuthorizationDecision(false);
            }
            return new AuthorizationDecision(true);
        };
    }

    /**
     * @param allowInsecure the same switch the {@code local} and {@code test} profiles use to permit the
     *     published JWT placeholder; the sample scrape token is the same kind of throwaway
     */
    static void requireUsableScrapeToken(String token, boolean allowInsecure) {
        if (token.isEmpty()) {
            return;
        }
        if (token.length() < MIN_SCRAPE_TOKEN_LENGTH) {
            // A short token would be a guessable credential on a route that lists internal metrics.
            throw new IllegalStateException("shortvideo.metrics.scrape-token must be at least "
                    + MIN_SCRAPE_TOKEN_LENGTH + " characters, or empty to disable scraping with a token");
        }
        if (SAMPLE_SCRAPE_TOKEN.equals(token) && !allowInsecure) {
            throw new IllegalStateException("shortvideo.metrics.scrape-token is still the sample from "
                    + ".env.example, which is public. Set METRICS_SCRAPE_TOKEN to a random value "
                    + "(openssl rand -hex 32), or leave it empty to disable scraping with a token.");
        }
    }

    private void writeProblem(HttpServletResponse response, int status, String title, String detail)
            throws java.io.IOException {
        writeProblem(response, status, title, detail, null);
    }

    private void writeProblem(HttpServletResponse response, int status, String title, String detail, String code)
            throws java.io.IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write(
                "{\"type\":\"about:blank\",\"title\":\"" + title + "\",\"status\":" + status
                        + ",\"detail\":\"" + detail + "\""
                        + (code == null ? "" : ",\"code\":\"" + code + "\"") + "}");
    }
}
