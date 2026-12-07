package com.beertracker.notification.controller;

import com.beertracker.notification.dto.PagedResponse;
import com.beertracker.notification.dto.WarningResponse;
import com.beertracker.notification.entity.Warning.WarningStatus;
import com.beertracker.notification.scheduler.ConsumptionEvaluationScheduler;
import com.beertracker.notification.service.NotificationService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/notifications/warnings")
public class WarningController {

    private static final Logger log = LoggerFactory.getLogger(WarningController.class);

    private final NotificationService notificationService;
    private final ConsumptionEvaluationScheduler evaluator;

    /**
     * Feature flag FEATURE_LIVE_WARNINGS (off by default): warnings are always current. Without it,
     * a new warning appears only after the next scheduler run (every 5 minutes). With it, every
     * GET /notifications/warnings first evaluates the user live (7 calls to the tracking service
     * plus database writes) and then lists the warnings.
     */
    @Value("${FEATURE_LIVE_WARNINGS:false}")
    private boolean liveWarnings;

    /**
     * Feature flag FEATURE_CACHED_LIVE_WARNINGS (off by default, G2 Lab 4 stretch): like
     * FEATURE_LIVE_WARNINGS, but the live evaluation runs at most once per user every
     * LIVE_WARNINGS_CACHE_SECONDS (default 60). Warnings are at most a minute old instead of up to
     * five, and only the first GET /notifications/warnings per user and minute pays the 7 calls to
     * the tracking service. The cost moves from every request into the tail: a gate that only looks
     * at the median does not see it. The cache is per pod and in memory.
     */
    @Value("${FEATURE_CACHED_LIVE_WARNINGS:false}")
    private boolean cachedLiveWarnings;

    @Value("${LIVE_WARNINGS_CACHE_SECONDS:60}")
    private long liveWarningsCacheSeconds;

    private final Map<UUID, Instant> lastLiveEvaluation = new ConcurrentHashMap<>();

    public WarningController(NotificationService notificationService,
                             ConsumptionEvaluationScheduler evaluator) {
        this.notificationService = notificationService;
        this.evaluator = evaluator;
    }

    @PostConstruct
    void logFeatureFlags() {
        log.info("Feature LIVE_WARNINGS {}", liveWarnings ? "ON" : "off");
        log.info("Feature CACHED_LIVE_WARNINGS {} (cache {} s)",
                cachedLiveWarnings ? "ON" : "off", liveWarningsCacheSeconds);
    }

    /**
     * GET /notifications/warnings?status=ACTIVE|RESOLVED|ACKNOWLEDGED&page=0&size=20
     * Returns a paginated list of warnings for the authenticated user.
     */
    @GetMapping
    public ResponseEntity<PagedResponse<WarningResponse>> getWarnings(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) WarningStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {

        UUID userId = extractUserId(jwt);
        if (liveWarnings || (cachedLiveWarnings && liveEvaluationDue(userId))) {
            evaluator.evaluateUserLive(userId);
        }
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "triggeredAt"));
        PagedResponse<WarningResponse> response = notificationService.getWarnings(userId, status, pageable);
        return ResponseEntity.ok(response);
    }

    /**
     * POST /notifications/warnings/{id}/acknowledge
     * Acknowledges a warning owned by the authenticated user.
     */
    @PostMapping("/{id}/acknowledge")
    public ResponseEntity<WarningResponse> acknowledge(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID id) {

        UUID userId = extractUserId(jwt);
        WarningResponse response = notificationService.acknowledge(id, userId);
        return ResponseEntity.ok(response);
    }

    /** True at most once per user and cache period; records the evaluation time atomically. */
    private boolean liveEvaluationDue(UUID userId) {
        Instant now = Instant.now();
        boolean[] due = {false};
        lastLiveEvaluation.compute(userId, (id, last) -> {
            if (last == null || !now.isBefore(last.plusSeconds(liveWarningsCacheSeconds))) {
                due[0] = true;
                return now;
            }
            return last;
        });
        return due[0];
    }

    private UUID extractUserId(Jwt jwt) {
        // The subject claim ("sub") holds the user's UUID from the identity provider.
        String subject = jwt.getSubject();
        return UUID.fromString(subject);
    }
}
