package stirling.software.proprietary.policy.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ExpiringTokenCacheTest {

    @Test
    @DisplayName("concurrent miss fetches once and shares the token; expired entry is replaced")
    void concurrentMissFetchesOnce() throws Exception {
        ExpiringTokenCache cache = new ExpiringTokenCache(Duration.ofMinutes(5));
        // Seed an entry whose refresh deadline is already in the past.
        cache.put("key", new ExpiringTokenCache.Token("stale", 0));
        assertThat(cache.peek("key")).isNull();

        int workers = 8;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch fetchEntered = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);
        AtomicInteger fetchCalls = new AtomicInteger();
        List<String> results = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        ExpiringTokenCache.Fetch fetch =
                () -> {
                    fetchCalls.incrementAndGet();
                    fetchEntered.countDown();
                    try {
                        releaseFetch.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", e);
                    }
                    return new ExpiringTokenCache.Token("fresh", 3600);
                };
        for (int i = 0; i < workers; i++) {
            Thread t =
                    Thread.ofVirtual()
                            .name("expiring-token-" + i)
                            .start(
                                    () -> {
                                        try {
                                            start.await();
                                            results.add(cache.get("key", fetch));
                                        } catch (Throwable e) {
                                            failures.add(e);
                                        }
                                    });
            threads.add(t);
        }
        start.countDown();
        assertThat(fetchEntered.await(5, TimeUnit.SECONDS)).isTrue();
        awaitWorkersWaitingOrFetchStorm(threads, workers);
        int fetchesWhileBlocked = fetchCalls.get();
        releaseFetch.countDown();
        for (Thread t : threads) {
            t.join(5000);
        }

        assertThat(failures).isEmpty();
        assertThat(fetchesWhileBlocked).isEqualTo(1);
        assertThat(fetchCalls.get()).isEqualTo(1);
        assertThat(results).hasSize(workers).allMatch("fresh"::equals);
        assertThat(cache.peek("key")).isEqualTo("fresh");
    }

    @Test
    @DisplayName("a throwing fetch leaves the stale entry untouched and propagates IOException")
    void throwingFetchKeepsStaleEntryAndPropagatesIOException() throws Exception {
        ExpiringTokenCache cache = new ExpiringTokenCache(Duration.ofMinutes(5));
        cache.put("key", new ExpiringTokenCache.Token("stale", 0));

        assertThatThrownBy(
                        () ->
                                cache.get(
                                        "key",
                                        () -> {
                                            throw new IOException("refresh failed");
                                        }))
                .isInstanceOf(IOException.class)
                .hasMessage("refresh failed");

        Map<String, Object> entries = entries(cache);
        assertThat(entries).containsKey("key");
        assertThat(entries.get("key").toString()).contains("stale");

        assertThat(cache.get("key", () -> new ExpiringTokenCache.Token("fresh", 3600)))
                .isEqualTo("fresh");
        assertThat(cache.peek("key")).isEqualTo("fresh");
    }

    @Test
    @DisplayName("a valid cached token does not invoke the fetch function")
    void validEntrySkipsFetch() throws Exception {
        ExpiringTokenCache cache = new ExpiringTokenCache(Duration.ofMinutes(1));
        cache.put("key", new ExpiringTokenCache.Token("live", 3600));
        AtomicInteger calls = new AtomicInteger();

        String token =
                cache.get(
                        "key",
                        () -> {
                            calls.incrementAndGet();
                            return new ExpiringTokenCache.Token("replacement", 3600);
                        });

        assertThat(token).isEqualTo("live");
        assertThat(calls).hasValue(0);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entries(ExpiringTokenCache cache) throws Exception {
        Field field = ExpiringTokenCache.class.getDeclaredField("entries");
        field.setAccessible(true);
        return (Map<String, Object>) field.get(cache);
    }

    private static void awaitWorkersWaitingOrFetchStorm(List<Thread> threads, int workers) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            long active =
                    threads.stream()
                            .filter(t -> t.isAlive() && t.getState() == Thread.State.RUNNABLE)
                            .count();
            long started = threads.stream().filter(t -> t.getState() != Thread.State.NEW).count();
            if (started == workers && active == 0) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("workers did not settle while the fetch was held");
    }
}
