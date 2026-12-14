package stirling.software.proprietary.policy.remote;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.Predicate;

public final class ExpiringTokenCache {

    public record Token(String value, long expiresInSeconds) {}

    @FunctionalInterface
    public interface Fetch {
        Token fetch() throws IOException;
    }

    private record Entry(String value, Instant refreshAfter) {}

    private final Duration margin;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Entry>> inFlight = new ConcurrentHashMap<>();

    public ExpiringTokenCache(Duration margin) {
        this.margin = margin;
    }

    public String get(String key, Fetch fetch) throws IOException {
        Entry existing = entries.get(key);
        if (existing != null && Instant.now().isBefore(existing.refreshAfter())) {
            return existing.value();
        }

        // Publish a per-key future before fetching so concurrent misses share one network call
        // without holding a map bin lock during the fetch (different keys stay independent).
        CompletableFuture<Entry> mine = new CompletableFuture<>();
        CompletableFuture<Entry> running = inFlight.putIfAbsent(key, mine);
        if (running != null) {
            return await(running);
        }
        try {
            Entry fresh = newEntry(fetch.fetch());
            entries.put(key, fresh);
            mine.complete(fresh);
            return fresh.value();
        } catch (IOException | RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(key, mine);
        }
    }

    private static String await(CompletableFuture<Entry> future) throws IOException {
        try {
            return future.get().value();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for token refresh", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IOException("Token refresh failed", cause);
        }
    }

    public String peek(String key) {
        Entry entry = entries.get(key);
        return entry != null && Instant.now().isBefore(entry.refreshAfter()) ? entry.value() : null;
    }

    public String put(String key, Token token) {
        entries.put(key, newEntry(token));
        return token.value();
    }

    private Entry newEntry(Token token) {
        return new Entry(
                token.value(), Instant.now().plusSeconds(token.expiresInSeconds()).minus(margin));
    }

    public void evictIf(Predicate<String> keyMatches) {
        entries.keySet().removeIf(keyMatches);
    }
}
