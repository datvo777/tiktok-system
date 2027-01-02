package com.shortvideo.search.web;

import com.shortvideo.search.domain.RevokedHitFilter;
import com.shortvideo.search.domain.SearchIndexService;
import com.shortvideo.search.domain.SearchRateLimiter;
import com.shortvideo.shared.security.ClientIpResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Search API (brief section 20, Milestone 7). */
@RestController
@RequestMapping("/api/v1/search")
@Tag(name = "Search")
@Validated
public class SearchController {

    private static final int DEFAULT_LIMIT = 20;

    private final SearchIndexService indexService;

    private final RevokedHitFilter revoked;
    private final SearchRateLimiter rateLimiter;
    private final ClientIpResolver clientIpResolver;

    public SearchController(
            SearchIndexService indexService,
            RevokedHitFilter revoked,
            SearchRateLimiter rateLimiter,
            ClientIpResolver clientIpResolver) {
        this.indexService = indexService;
        this.revoked = revoked;
        this.rateLimiter = rateLimiter;
        this.clientIpResolver = clientIpResolver;
    }

    @GetMapping
    @Operation(summary = "Search published videos by creator name, title, or description")
    public SearchDtos.SearchResponse search(
            // Unbounded before: a multi-megabyte q was forwarded verbatim to
            // OpenSearch. No injection risk (q is a bound value in a structured
            // match clause), but no cost ceiling either.
            @RequestParam @NotBlank @Size(max = 128) String q,
            @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page,
            @RequestParam(defaultValue = "" + DEFAULT_LIMIT) @Min(1) @Max(50) int limit,
            HttpServletRequest request) {
        rateLimiter.checkAllowed(clientIpResolver.resolve(request));
        // One extra hit answers "is there another page?" without a second count
        // query; it is dropped before the page is returned.
        var raw = indexService.search(q, page * limit, limit + 1);
        boolean hasMore = raw.size() > limit;
        // Filtered after paging, so a page with a revoked video in it comes back short.
        var hits = revoked.withoutRevoked(hasMore ? raw.subList(0, limit) : raw).stream()
                .map(SearchDtos.SearchHit::from)
                .toList();
        return new SearchDtos.SearchResponse(q, page, hits, hasMore);
    }
}
