package stirling.software.SPDF.service.translate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import stirling.software.SPDF.service.translate.TranslationClient.Segment;
import stirling.software.common.model.ApplicationProperties;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class LlmTranslationClientTest {

    private final ObjectMapper objectMapper = JsonMapper.builder().build();
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private ApplicationProperties properties(String provider) {
        ApplicationProperties properties = new ApplicationProperties();
        properties.getTranslation().setProvider(provider);
        properties.getTranslation().setModel("test-model");
        properties.getTranslation().setApiKey("secret-key");
        properties
                .getTranslation()
                .setBaseUrl(baseUrl + (provider.equals("anthropic") ? "" : "/v1"));
        properties.getTranslation().setTimeoutSeconds(5);
        return properties;
    }

    private LlmTranslationClient client(ApplicationProperties properties) {
        return new LlmTranslationClient(properties, objectMapper);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test
    void sendsOpenAiCompatibleBatchAndParsesFencedJson() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        server.createContext(
                "/v1/chat/completions",
                exchange -> {
                    authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    requestBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    respond(
                            exchange,
                            200,
                            """
                            {"choices":[{"message":{"content":"```json\\n{\\"translations\\":[{\\"id\\":\\"s0\\",\\"text\\":\\"Hallo\\"},{\\"id\\":\\"s1\\",\\"text\\":\\"Welt\\"}]}\\n```"}}]}
                            """);
                });

        List<Segment> result =
                client(properties("custom"))
                        .translate(
                                List.of(new Segment("s0", "Hello"), new Segment("s1", "World")),
                                "en",
                                "de");

        assertThat(result).containsExactly(new Segment("s0", "Hallo"), new Segment("s1", "Welt"));
        assertThat(authorization.get()).isEqualTo("Bearer secret-key");
        JsonNode request = objectMapper.readTree(requestBody.get());
        assertThat(request.path("model").asString("")).isEqualTo("test-model");
        assertThat(request.path("stream").isBoolean()).isTrue();
        assertThat(request.path("messages").size()).isEqualTo(2);
        JsonNode user =
                objectMapper.readTree(request.path("messages").get(1).path("content").asString(""));
        assertThat(user.path("segments").get(0).path("id").asString("")).isEqualTo("s0");
        assertThat(user.path("segments").get(1).path("text").asString("")).isEqualTo("World");
    }

    @Test
    void retriesServerErrorOnce() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server.createContext(
                "/v1/chat/completions",
                exchange -> {
                    int attempt = requests.incrementAndGet();
                    if (attempt == 1) {
                        respond(exchange, 503, "busy");
                    } else {
                        respond(
                                exchange,
                                200,
                                "{\"choices\":[{\"message\":{\"content\":\"{\\\"translations\\\":[{\\\"id\\\":\\\"a\\\",\\\"text\\\":\\\"ok\\\"}]}\"}}]}");
                    }
                });

        List<Segment> result =
                client(properties("custom"))
                        .translate(List.of(new Segment("a", "text")), "auto", "de");

        assertThat(requests.get()).isEqualTo(2);
        assertThat(result).containsExactly(new Segment("a", "ok"));
    }

    @Test
    void callsAnthropicMessagesFormat() throws Exception {
        AtomicReference<String> apiKey = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();
        server.createContext(
                "/v1/messages",
                exchange -> {
                    apiKey.set(exchange.getRequestHeaders().getFirst("x-api-key"));
                    requestBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    respond(
                            exchange,
                            200,
                            """
                            {"content":[{"type":"text","text":"{\\"translations\\":[{\\"id\\":\\"a\\",\\"text\\":\\"Bonjour\\"}]}"}]}
                            """);
                });

        List<Segment> result =
                client(properties("anthropic"))
                        .translate(List.of(new Segment("a", "Hello")), "en", "fr");

        assertThat(apiKey.get()).isEqualTo("secret-key");
        assertThat(result).containsExactly(new Segment("a", "Bonjour"));
        JsonNode request = objectMapper.readTree(requestBody.get());
        assertThat(request.path("system").asString("")).contains("Translate");
        assertThat(request.path("messages").get(0).path("role").asString("")).isEqualTo("user");
        assertThat(request.path("max_tokens").asInt()).isGreaterThanOrEqualTo(512);
    }

    @Test
    void rejectsInvalidModelJsonAndMissingConfiguration() throws Exception {
        server.createContext(
                "/v1/chat/completions", exchange -> respond(exchange, 200, "{\"choices\":[]}"));
        assertThatThrownBy(
                        () ->
                                client(properties("custom"))
                                        .translate(List.of(new Segment("a", "Hello")), "en", "de"))
                .isInstanceOf(TranslationException.class)
                .hasMessageContaining("no message content");

        ApplicationProperties incomplete = new ApplicationProperties();
        incomplete.getTranslation().setProvider("custom");
        incomplete.getTranslation().setModel("m");
        incomplete.getTranslation().setBaseUrl("");
        incomplete.getAiEngine().getModels().setBaseUrl("");
        assertThatThrownBy(
                        () ->
                                client(incomplete)
                                        .translate(List.of(new Segment("a", "Hello")), "en", "de"))
                .isInstanceOf(TranslationException.class)
                .hasMessageContaining("baseUrl");

        ApplicationProperties unsupported = new ApplicationProperties();
        unsupported.getTranslation().setProvider("unknown");
        unsupported.getTranslation().setModel("m");
        assertThatThrownBy(
                        () ->
                                client(unsupported)
                                        .translate(List.of(new Segment("a", "Hello")), "en", "de"))
                .isInstanceOf(TranslationException.class)
                .hasMessageContaining("Unsupported");
    }

    @Test
    void salvagesCompleteEntriesFromTruncatedResponse() throws Exception {
        server.createContext(
                "/v1/chat/completions",
                exchange ->
                        respond(
                                exchange,
                                200,
                                "{\"choices\":[{\"message\":{\"content\":\"{\\\"translations\\\":[{\\\"id\\\":\\\"s0\\\",\\\"text\\\":\\\"Hallo\\\"},{\\\"id\\\":\\\"s1\\\",\\\"text\\\":\\\"Welt\"}}]}"));

        List<Segment> result =
                client(properties("custom"))
                        .translate(
                                List.of(new Segment("s0", "Hello"), new Segment("s1", "World")),
                                "en",
                                "de");

        assertThat(result).containsExactly(new Segment("s0", "Hallo"));
    }

    @Test
    void toleratesProseAroundJsonAndReturnsOnlyReturnedIds() throws Exception {
        server.createContext(
                "/v1/chat/completions",
                exchange ->
                        respond(
                                exchange,
                                200,
                                "{\"choices\":[{\"message\":{\"content\":\"Here you go: {\\\"translations\\\":[{\\\"id\\\":\\\"b\\\",\\\"text\\\":\\\"zwei\\\"}]} done\"}}]}"));

        List<Segment> result =
                client(properties("custom"))
                        .translate(
                                List.of(new Segment("a", "eins"), new Segment("b", "zwei")),
                                "de",
                                "de");

        assertThat(result).containsExactly(new Segment("b", "zwei"));
    }

    @Test
    void salvagesReversedKeyOrderAndRaisesCjkMaxTokens() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        server.createContext(
                "/v1/chat/completions",
                exchange -> {
                    requestBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    respond(
                            exchange,
                            200,
                            "{\"choices\":[{\"message\":{\"content\":\"{\\\"translations\\\":[{\\\"translation\\\":\\\"Hello\\\",\\\"id\\\":\\\"s0\\\"},{\\\"text\\\":\\\"cut off\"}}]}");
                });

        String cjk = "你好世界".repeat(80);
        List<Segment> result =
                client(properties("custom"))
                        .translate(
                                List.of(new Segment("s0", cjk), new Segment("s1", "世界")),
                                "zh-CN",
                                "en");

        assertThat(result).containsExactly(new Segment("s0", "Hello"));
        JsonNode req = objectMapper.readTree(requestBody.get());
        assertThat(req.path("max_tokens").asInt()).isGreaterThan(900);
    }
}
