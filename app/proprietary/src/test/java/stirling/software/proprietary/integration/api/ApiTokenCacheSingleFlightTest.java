package stirling.software.proprietary.integration.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.ObjectMapper;

class ApiTokenCacheSingleFlightTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger logins = new AtomicInteger();
    private final CountDownLatch loginEntered = new CountDownLatch(1);
    private final CountDownLatch releaseLogin = new CountDownLatch(1);
    private final AtomicBoolean failFirst = new AtomicBoolean(false);
    private final AtomicBoolean holdFirstLogin = new AtomicBoolean(true);

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.createContext(
                "/auth/login",
                exchange -> {
                    int attempt = logins.incrementAndGet();
                    if (failFirst.compareAndSet(true, false)) {
                        respond(exchange, 401);
                        return;
                    }
                    if (holdFirstLogin.get()) {
                        loginEntered.countDown();
                        try {
                            releaseLogin.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    exchange.getResponseHeaders().add("X-Auth-Token", "token-" + attempt);
                    respond(exchange, 200);
                });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        releaseLogin.countDown();
        server.stop(0);
    }

    private static void respond(HttpExchange exchange, int status) throws IOException {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private ApiConnectionSettings settings() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("baseUrl", baseUrl);
        config.put("authType", "TOKEN_LOGIN");
        config.put("loginPath", "/auth/login");
        config.put("loginBody", Map.of("username", "api", "password", "s3cr3t"));
        config.put("tokenResponseHeader", "X-Auth-Token");
        config.put("tokenHeaderName", "X-Auth-Token");
        return ApiConnectionSettings.from(config);
    }

    private ApiTokenCache cache() {
        return new ApiTokenCache(
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                new ObjectMapper());
    }

    @Test
    @DisplayName("concurrent first token calls share exactly one login HTTP request")
    void concurrentFirstUseDoesOneLogin() throws Exception {
        int workers = 8;
        ApiTokenCache cache = cache();
        ApiConnectionSettings settings = settings();
        CountDownLatch start = new CountDownLatch(1);
        List<String> results = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            Thread t =
                    Thread.ofVirtual()
                            .name("token-worker-" + i)
                            .start(
                                    () -> {
                                        try {
                                            start.await();
                                            results.add(cache.token(settings));
                                        } catch (Throwable e) {
                                            failures.add(e);
                                        }
                                    });
            threads.add(t);
        }
        start.countDown();
        assertThat(loginEntered.await(5, TimeUnit.SECONDS))
                .as("login request never reached the server")
                .isTrue();
        awaitWorkersWaitingOrLoginStorm(threads, workers);
        int loginsWhileBlocked = logins.get();
        releaseLogin.countDown();
        for (Thread t : threads) {
            t.join(5000);
        }

        assertThat(failures).isEmpty();
        assertThat(loginsWhileBlocked).isEqualTo(1);
        assertThat(logins.get()).isEqualTo(1);
        assertThat(results).hasSize(workers).allMatch("token-1"::equals);
    }

    @Test
    @DisplayName("failed login caches nothing and the next call retries")
    void failedLoginIsNotCached() throws Exception {
        failFirst.set(true);
        holdFirstLogin.set(false);
        ApiTokenCache cache = cache();
        ApiConnectionSettings settings = settings();

        assertThatThrownBy(() -> cache.token(settings))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("HTTP 401");
        assertThat(logins.get()).isEqualTo(1);

        assertThat(cache.token(settings)).isEqualTo("token-2");
        assertThat(logins.get()).isEqualTo(2);
    }

    private static void awaitWorkersWaitingOrLoginStorm(List<Thread> threads, int workers) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            long active = threads.stream().filter(t -> t.isAlive() && isRunning(t)).count();
            long startedWaiting =
                    threads.stream().filter(t -> t.getState() != Thread.State.NEW).count();
            if (startedWaiting == workers && active == 0) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("workers did not settle while the login request was held");
    }

    private static boolean isRunning(Thread t) {
        return t.getState() == Thread.State.RUNNABLE;
    }
}
