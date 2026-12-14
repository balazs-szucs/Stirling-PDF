package stirling.software.proprietary.policy.remote;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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

    public ExpiringTokenCache(Duration margin) {
        this.margin = margin;
    }

    public String get(String key, Fetch fetch) throws IOException {
        // compute() is atomic per key, so concurrent misses share one fetch instead of
        // stampeding the token endpoint; a throwing fetch leaves the map untouched.
        try {
            Entry entry =
                    entries.compute(
                            key,
                            (k, existing) -> {
                                if (existing != null
                                        && Instant.now().isBefore(existing.refreshAfter())) {
                                    return existing;
                                }
                                try {
                                    return newEntry(fetch.fetch());
                                } catch (IOException e) {
                                    throw new UncheckedIOException(e);
                                }
                            });
            return entry.value();
        } catch (UncheckedIOException e) {
            throw e.getCause();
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
