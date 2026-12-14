package stirling.software.SPDF.config;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPOutputStream;

import io.quarkus.smallrye.openapi.runtime.OpenApiDocumentService;
import io.smallrye.openapi.runtime.io.Format;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpHeaders;
import io.vertx.ext.web.Router;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

/**
 * springdoc served /v1/api-docs as JSON; SmallRye defaults to YAML unless asked for JSON. This
 * terminates JSON requests itself: the documents are built once at startup, so caching the raw and
 * gzipped variants here turns every hit into a copy (+304 when unchanged) instead of a fresh 2.5 MB
 * deflate per request. YAML and explicit-format requests fall through to SmallRye.
 */
@ApplicationScoped
public class OpenApiJsonDefault {

    private static final String BASE = "/v1/api-docs";

    // "management" is reserved in SmallRye OpenAPI config (management.enabled), so the document is
    // registered as management-api while the public springdoc URL stays /v1/api-docs/management.
    private static final Map<String, String> DOCUMENT_ALIASES =
            Map.of("management", "management-api");

    @Inject OpenApiDocumentService documentService;

    private final Map<String, CachedDocument> cache = new ConcurrentHashMap<>();

    static String documentName(String requestName) {
        return DOCUMENT_ALIASES.getOrDefault(requestName, requestName);
    }

    void init(@Observes Router router) {
        router.routeWithRegex(BASE + "(/[^/]+)?")
                .order(Integer.MIN_VALUE + 1)
                .handler(
                        ctx -> {
                            String accept = ctx.request().getHeader(HttpHeaders.ACCEPT);
                            boolean wantsYaml = accept != null && accept.contains("yaml");
                            if (wantsYaml || ctx.request().getParam("format") != null) {
                                ctx.next();
                                return;
                            }
                            String path = ctx.request().path();
                            String name =
                                    path.length() > BASE.length()
                                            ? path.substring(BASE.length() + 1)
                                            : "";
                            CachedDocument doc =
                                    cache.computeIfAbsent(documentName(name), this::load);
                            if (doc == null) {
                                ctx.next();
                                return;
                            }
                            String ifNoneMatch = ctx.request().getHeader(HttpHeaders.IF_NONE_MATCH);
                            if (doc.etag.equals(ifNoneMatch)) {
                                ctx.response().setStatusCode(304).end();
                                return;
                            }
                            String encoding = ctx.request().getHeader(HttpHeaders.ACCEPT_ENCODING);
                            boolean gzip = encoding != null && encoding.contains("gzip");
                            byte[] body = gzip ? doc.gzip : doc.raw;
                            var response = ctx.response();
                            response.setStatusCode(200);
                            response.putHeader(
                                    HttpHeaders.CONTENT_TYPE, "application/json;charset=UTF-8");
                            response.putHeader(
                                    HttpHeaders.CONTENT_LENGTH, String.valueOf(body.length));
                            response.putHeader(HttpHeaders.ETAG, doc.etag);
                            response.putHeader(HttpHeaders.CACHE_CONTROL, "public, max-age=3600");
                            response.putHeader(
                                    HttpHeaders.VARY, HttpHeaders.ACCEPT_ENCODING.toString());
                            if (gzip) {
                                response.putHeader(HttpHeaders.CONTENT_ENCODING, "gzip");
                            }
                            response.end(Buffer.buffer(body));
                        });
    }

    private CachedDocument load(String name) {
        try {
            byte[] raw = documentService.getDocument(name, Format.JSON);
            if (raw == null || raw.length == 0) {
                raw = documentService.getDocument("<default>", Format.JSON);
            }
            if (raw == null || raw.length == 0) {
                return null;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
                gzip.write(raw);
            }
            String etag =
                    "\""
                            + HexFormat.of()
                                    .formatHex(MessageDigest.getInstance("SHA-256").digest(raw))
                            + "\"";
            return new CachedDocument(raw, baos.toByteArray(), etag);
        } catch (Exception e) {
            return null;
        }
    }

    private record CachedDocument(byte[] raw, byte[] gzip, String etag) {}
}
