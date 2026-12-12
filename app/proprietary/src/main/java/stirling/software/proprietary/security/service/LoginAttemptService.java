package stirling.software.proprietary.security.service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import stirling.software.common.model.ApplicationProperties;
import stirling.software.proprietary.security.model.AttemptCounter;

/**
 * Tracks failed login attempts and locks accounts after too many failures.
 *
 * <p>Counters can be scoped per client IP + username (the form/API password paths) so failures from
 * one source cannot lock the account for everyone else; the username-only overloads remain for
 * callers without a request context (SSO handlers, admin unlock). The cache is bounded: expired
 * counters are dropped lazily, and when the cap is reached the least recently failed counters are
 * evicted so attacker-chosen usernames cannot grow memory without limit.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class LoginAttemptService {

    /** Hard cap on tracked counters; expired entries are evicted first, then the oldest. */
    static final int MAX_TRACKED_ATTEMPTS = 10_000;

    private static final String KEY_SEPARATOR = "|";

    private final ApplicationProperties applicationProperties;

    private int MAX_ATTEMPT;

    private long ATTEMPT_INCREMENT_TIME;

    private ConcurrentHashMap<String, AttemptCounter> attemptsCache;

    private boolean isBlockedEnabled = true;

    @PostConstruct
    public void init() {
        MAX_ATTEMPT = applicationProperties.getSecurity().getLoginAttemptCount();
        if (MAX_ATTEMPT == -1) {
            isBlockedEnabled = false;
            log.info("Login attempt tracking is disabled.");
        }
        ATTEMPT_INCREMENT_TIME =
                TimeUnit.MINUTES.toMillis(
                        applicationProperties.getSecurity().getLoginResetTimeMinutes());
        attemptsCache = new ConcurrentHashMap<>();
    }

    public void loginSucceeded(String key) {
        if (!isBlockedEnabled || key == null || key.trim().isEmpty()) {
            return;
        }
        removeAllForUsername(normalizeUsername(key));
    }

    public void loginSucceeded(String key, String clientIp) {
        if (!isBlockedEnabled || key == null || key.trim().isEmpty()) {
            return;
        }
        attemptsCache.remove(effectiveKey(key, clientIp));
    }

    public void loginFailed(String key) {
        loginFailed(key, null);
    }

    public void loginFailed(String key, String clientIp) {
        if (!isBlockedEnabled || key == null || key.trim().isEmpty()) {
            return;
        }
        String effectiveKey = effectiveKey(key, clientIp);
        AttemptCounter attemptCounter = attemptsCache.get(effectiveKey);
        if (attemptCounter != null && isExpired(attemptCounter)) {
            attemptsCache.remove(effectiveKey, attemptCounter);
            attemptCounter = null;
        }
        if (attemptCounter == null) {
            evictIfFull();
            attemptCounter =
                    attemptsCache.computeIfAbsent(effectiveKey, ignored -> new AttemptCounter());
        }
        if (attemptCounter.shouldReset(ATTEMPT_INCREMENT_TIME)) {
            attemptCounter.reset();
        }
        // The first failure counts too: lockout engages after MAX_ATTEMPT failures, not one more.
        attemptCounter.increment();
    }

    public boolean isBlocked(String key) {
        return isBlocked(key, null);
    }

    public boolean isBlocked(String key, String clientIp) {
        if (!isBlockedEnabled || key == null || key.trim().isEmpty()) {
            return false;
        }
        String effectiveKey = effectiveKey(key, clientIp);
        AttemptCounter attemptCounter = attemptsCache.get(effectiveKey);
        if (attemptCounter == null) {
            return false;
        }
        if (isExpired(attemptCounter)) {
            attemptsCache.remove(effectiveKey, attemptCounter);
            return false;
        }
        return attemptCounter.getAttemptCount() >= MAX_ATTEMPT;
    }

    public void resetAttempts(String key) {
        if (key == null || key.trim().isEmpty()) {
            return;
        }
        removeAllForUsername(normalizeUsername(key));
    }

    public boolean isBlockingEnabled() {
        return isBlockedEnabled;
    }

    public List<String> getAllBlockedUsers() {
        if (!isBlockedEnabled) {
            return List.of();
        }
        LinkedHashSet<String> blocked = new LinkedHashSet<>();
        for (Map.Entry<String, AttemptCounter> entry : attemptsCache.entrySet()) {
            AttemptCounter counter = entry.getValue();
            if (counter.getAttemptCount() >= MAX_ATTEMPT && !isExpired(counter)) {
                blocked.add(usernameOf(entry.getKey()));
            }
        }
        return List.copyOf(blocked);
    }

    public int getRemainingAttempts(String key) {
        return getRemainingAttempts(key, null);
    }

    public int getRemainingAttempts(String key, String clientIp) {
        if (!isBlockedEnabled || key == null || key.trim().isEmpty()) {
            // Arbitrarily high number if tracking is disabled
            return Integer.MAX_VALUE;
        }
        String effectiveKey = effectiveKey(key, clientIp);
        AttemptCounter attemptCounter = attemptsCache.get(effectiveKey);
        if (attemptCounter == null || isExpired(attemptCounter)) {
            if (attemptCounter != null) {
                attemptsCache.remove(effectiveKey, attemptCounter);
            }
            return MAX_ATTEMPT;
        }
        return MAX_ATTEMPT - attemptCounter.getAttemptCount();
    }

    private boolean isExpired(AttemptCounter attemptCounter) {
        // A zero window means "not configured via init()" (e.g. reflective tests); never expire.
        return ATTEMPT_INCREMENT_TIME > 0 && attemptCounter.shouldReset(ATTEMPT_INCREMENT_TIME);
    }

    private void evictIfFull() {
        if (attemptsCache.size() < MAX_TRACKED_ATTEMPTS) {
            return;
        }
        attemptsCache.entrySet().removeIf(entry -> isExpired(entry.getValue()));
        while (attemptsCache.size() >= MAX_TRACKED_ATTEMPTS) {
            String oldestKey = null;
            long oldestTime = Long.MAX_VALUE;
            for (Map.Entry<String, AttemptCounter> entry : attemptsCache.entrySet()) {
                long lastAttempt = entry.getValue().getLastAttemptTime();
                if (lastAttempt < oldestTime) {
                    oldestTime = lastAttempt;
                    oldestKey = entry.getKey();
                }
            }
            if (oldestKey == null || !attemptsCache.containsKey(oldestKey)) {
                break;
            }
            attemptsCache.remove(oldestKey);
        }
    }

    private void removeAllForUsername(String normalizedUsername) {
        String suffix = KEY_SEPARATOR + normalizedUsername;
        attemptsCache
                .keySet()
                .removeIf(key -> key.equals(normalizedUsername) || key.endsWith(suffix));
    }

    private static String effectiveKey(String key, String clientIp) {
        String username = normalizeUsername(key);
        if (clientIp == null || clientIp.trim().isEmpty()) {
            return username;
        }
        return clientIp.trim().toLowerCase(Locale.ROOT) + KEY_SEPARATOR + username;
    }

    private static String normalizeUsername(String key) {
        return key.trim().toLowerCase(Locale.ROOT);
    }

    private static String usernameOf(String effectiveKey) {
        int separator = effectiveKey.indexOf(KEY_SEPARATOR);
        return separator >= 0 ? effectiveKey.substring(separator + 1) : effectiveKey;
    }
}
