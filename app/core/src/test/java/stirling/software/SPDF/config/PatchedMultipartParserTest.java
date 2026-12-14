package stirling.software.SPDF.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.CodeSource;
import java.util.zip.CRC32;

import org.jboss.resteasy.reactive.common.util.MultipartParser;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
import org.jboss.resteasy.reactive.server.core.multipart.MultiPartParserDefinition;
import org.jboss.resteasy.reactive.server.jaxrs.HttpHeadersImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import jakarta.ws.rs.core.HttpHeaders;

/**
 * Guards the two copied Quarkus multipart classes: they must load from this module's classes
 * directory (removed-resources config active) and the CR-jump boundary scan must preserve bytes
 * across 64 KB read-chunk edges, including CR-only payload line endings.
 */
class PatchedMultipartParserTest {

    private static final int CHUNK = 64 * 1024;
    private static final String BOUNDARY = "StirlingBoundary64k";

    @Test
    @DisplayName("copied parser classes load from our classes dir, not the Quarkus jars")
    void copiedParserClassesLoadFromOwnClassesDirectory() throws Exception {
        assertOwnClasses(MultipartParser.class);
        assertOwnClasses(MultiPartParserDefinition.class);
    }

    private static void assertOwnClasses(Class<?> type) throws Exception {
        CodeSource source = type.getProtectionDomain().getCodeSource();
        assertThat(source).as("code source of %s", type.getName()).isNotNull();
        String location = source.getLocation().toURI().toString();
        assertThat(location)
                .as("code source of %s", type.getName())
                .doesNotEndWith(".jar")
                .contains("app/core/build/classes/java/main");
    }

    @Test
    @DisplayName("removed-resources and 64K chunk properties still cover both copied classes")
    void applicationPropertiesKeepRemovedResourcesAndChunkSize() throws IOException {
        String properties;
        try (InputStream in =
                Thread.currentThread()
                        .getContextClassLoader()
                        .getResourceAsStream("application.properties")) {
            assertThat(in).as("application.properties on test classpath").isNotNull();
            properties = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(properties)
                .contains("quarkus.http.limits.max-chunk-size=64K")
                .contains("io.quarkus.resteasy.reactive\\:resteasy-reactive-common")
                .contains("org/jboss/resteasy/reactive/common/util/MultipartParser.class")
                .contains("io.quarkus.resteasy.reactive\\:resteasy-reactive")
                .contains(
                        "org/jboss/resteasy/reactive/server/core/multipart/MultiPartParserDefinition.class");
    }

    @Test
    @DisplayName(">64MB upload with CR-only payload lines and boundary split at a 64KB chunk edge")
    void largeUploadWithCrOnlyPayloadLinesAndBoundarySplitAcrossChunkEdge() throws Exception {
        byte[] head =
                RawMultipartBody.partHead(BOUNDARY, "file", "big.bin", "application/octet-stream");
        byte[] tail = RawMultipartBody.closingTail(BOUNDARY);
        byte[] pattern = crOnlyPattern();

        long payloadLength = 64L * 1024 * 1024 + 4096;
        // Put the tail's leading CRLF--boundary three bytes before a 64 KB read edge.
        long remainder = (head.length + payloadLength) % CHUNK;
        long adjustment = ((CHUNK - 3 - remainder) + CHUNK) % CHUNK;
        payloadLength += adjustment;

        CRC32 expectedCrc = new CRC32();
        updateRepeated(expectedCrc, pattern, payloadLength);

        RecordingHandler handler = new RecordingHandler(false);
        MultipartParser.ParseState state =
                MultipartParser.beginParse(
                        handler, BOUNDARY.getBytes(StandardCharsets.US_ASCII), "UTF-8");
        byte[] chunk = new byte[CHUNK];
        long total = head.length + payloadLength + tail.length;
        for (long offset = 0; offset < total; offset += CHUNK) {
            int length = (int) Math.min(CHUNK, total - offset);
            fill(chunk, 0, length, offset, head, pattern, payloadLength, tail);
            state.parse(ByteBuffer.wrap(chunk, 0, length));
        }

        assertThat(state.isComplete()).isTrue();
        assertThat(handler.parts).isEqualTo(1);
        assertThat(handler.dataBytes).isEqualTo(payloadLength);
        assertThat(handler.crc.getValue()).isEqualTo(expectedCrc.getValue());
        assertThat(handler.disposition).contains("filename=\"big.bin\"");
    }

    @Test
    @DisplayName("boundary split at every offset across the 64KB chunk edge preserves payload")
    void boundarySplitAtEveryOffsetAcrossChunkEdge() throws Exception {
        byte[] head =
                RawMultipartBody.partHead(
                        BOUNDARY, "file", "split.bin", "application/octet-stream");
        byte[] tail = RawMultipartBody.closingTail(BOUNDARY);
        int boundaryTokenLength = 4 + BOUNDARY.length(); // CRLF-- + boundary
        byte[] pattern = crOnlyPattern();
        byte[] nearBoundary =
                ("\r\n--"
                                + BOUNDARY.substring(0, BOUNDARY.length() - 1)
                                + "X\r\n--"
                                + BOUNDARY.substring(0, BOUNDARY.length() - 1)
                                + "Y")
                        .getBytes(StandardCharsets.UTF_8);

        for (int splitOffset = 1; splitOffset <= boundaryTokenLength; splitOffset++) {
            long payloadLength = CHUNK + 512;
            long remainder = (head.length + payloadLength) % CHUNK;
            long adjustment = ((CHUNK - splitOffset - remainder) + CHUNK) % CHUNK;
            payloadLength += adjustment + nearBoundary.length;

            byte[] payload = new byte[(int) payloadLength];
            fillRepeated(payload, 0, payload.length - nearBoundary.length, pattern);
            System.arraycopy(
                    nearBoundary,
                    0,
                    payload,
                    payload.length - nearBoundary.length,
                    nearBoundary.length);

            RecordingHandler handler = new RecordingHandler(true);
            MultipartParser.ParseState state =
                    MultipartParser.beginParse(
                            handler, BOUNDARY.getBytes(StandardCharsets.US_ASCII), "UTF-8");
            byte[] body =
                    RawMultipartBody.rawBody(
                            BOUNDARY, "file", "split.bin", "application/octet-stream", payload);
            for (int offset = 0; offset < body.length; offset += CHUNK) {
                int length = Math.min(CHUNK, body.length - offset);
                state.parse(ByteBuffer.wrap(body, offset, length));
            }

            assertThat(state.isComplete()).as("split offset %d", splitOffset).isTrue();
            assertThat(handler.sink.toByteArray())
                    .as("payload at split offset %d", splitOffset)
                    .isEqualTo(payload);
        }
    }

    @Test
    @DisplayName("parseBlocking reads 64KB chunks and parses a raw body through the exchange")
    void parseBlockingReads64KBChunks() throws Exception {
        byte[] body =
                ("--B\r\nContent-Disposition: form-data; name=\"field\"\r\n\r\nvalue\r\n--B--\r\n")
                        .getBytes(StandardCharsets.UTF_8);
        RecordingInputStream in = new RecordingInputStream(body);
        ResteasyReactiveRequestContext exchange = mock(ResteasyReactiveRequestContext.class);
        HttpHeadersImpl headers = mock(HttpHeadersImpl.class);
        when(exchange.getHttpHeaders()).thenReturn(headers);
        when(headers.getHeaderString(HttpHeaders.CONTENT_TYPE))
                .thenReturn("multipart/form-data; boundary=B");
        when(exchange.getFormData()).thenReturn(null);
        when(exchange.getInputStream()).thenReturn(in);

        MultiPartParserDefinition definition = new MultiPartParserDefinition(() -> Runnable::run);
        var parser = definition.create(exchange, java.util.Set.of());

        assertThat(parser).isNotNull();
        assertThat(parser.parseBlocking()).isNotNull();
        assertThat(in.maxRequestedLength).isEqualTo(CHUNK);
        verify(exchange).setFormData(any());
    }

    @Test
    @DisplayName("CR-only line endings inside part headers are rejected as malformed")
    void crOnlyHeaderLineEndingsAreRejected() {
        byte[] body =
                ("--"
                                + BOUNDARY
                                + "\r\nContent-Disposition: form-data; name=\"file\""
                                + "\rX-Broken: yes\r\rdata\r\n--"
                                + BOUNDARY
                                + "--\r\n")
                        .getBytes(StandardCharsets.UTF_8);

        MultipartParser.ParseState state =
                MultipartParser.beginParse(
                        new RecordingHandler(false),
                        BOUNDARY.getBytes(StandardCharsets.US_ASCII),
                        "UTF-8");
        assertThatThrownBy(() -> state.parse(ByteBuffer.wrap(body)))
                .isInstanceOf(MultipartParser.MalformedMessageException.class);
    }

    private static byte[] crOnlyPattern() {
        byte[] pattern = new byte[4096];
        for (int i = 0; i < pattern.length; i++) {
            pattern[i] =
                    switch (i % 16) {
                        case 0, 4, 8, 12 -> MultipartParser.CR; // CR-only lines, no LF
                        case 1 -> 'a';
                        case 2 -> 'b';
                        case 3 -> 'c';
                        default -> (byte) ('d' + (i % 16));
                    };
        }
        return pattern;
    }

    private static void fillRepeated(byte[] target, int offset, int length, byte[] pattern) {
        for (int i = 0; i < length; i++) {
            target[offset + i] = pattern[i % pattern.length];
        }
    }

    private static void updateRepeated(CRC32 crc, byte[] pattern, long length) {
        byte[] block = new byte[pattern.length * 16];
        for (int i = 0; i < block.length; i++) {
            block[i] = pattern[i % pattern.length];
        }
        long remaining = length;
        while (remaining > 0) {
            int n = (int) Math.min(block.length, remaining);
            crc.update(block, 0, n);
            remaining -= n;
        }
    }

    private static void fill(
            byte[] dest,
            int destOffset,
            int length,
            long bodyOffset,
            byte[] head,
            byte[] pattern,
            long payloadLength,
            byte[] tail) {
        int out = destOffset;
        long pos = bodyOffset;
        int remaining = length;
        while (remaining > 0) {
            if (pos < head.length) {
                int n = (int) Math.min(remaining, head.length - pos);
                System.arraycopy(head, (int) pos, dest, out, n);
                out += n;
                pos += n;
                remaining -= n;
            } else if (pos < head.length + payloadLength) {
                long payloadPos = pos - head.length;
                int n = (int) Math.min(remaining, head.length + payloadLength - pos);
                int p = (int) (payloadPos % pattern.length);
                int written = 0;
                while (written < n) {
                    int step = Math.min(n - written, pattern.length - p);
                    System.arraycopy(pattern, p, dest, out + written, step);
                    written += step;
                    p = 0;
                }
                out += n;
                pos += n;
                remaining -= n;
            } else {
                long tailPos = pos - head.length - payloadLength;
                int n = (int) Math.min(remaining, tail.length - tailPos);
                System.arraycopy(tail, (int) tailPos, dest, out, n);
                out += n;
                pos += n;
                remaining -= n;
            }
        }
    }

    private static final class RecordingInputStream extends ByteArrayInputStream {
        private int maxRequestedLength;

        private RecordingInputStream(byte[] bytes) {
            super(bytes);
        }

        @Override
        public synchronized int read(byte[] b, int off, int len) {
            maxRequestedLength = Math.max(maxRequestedLength, len);
            return super.read(b, off, len);
        }
    }

    private static final class RecordingHandler implements MultipartParser.PartHandler {
        private final ByteArrayOutputStream sink = new ByteArrayOutputStream();
        private final boolean collectBytes;
        private final CRC32 crc = new CRC32();
        private int parts;
        private long dataBytes;
        private String disposition;

        private RecordingHandler(boolean collectBytes) {
            this.collectBytes = collectBytes;
        }

        @Override
        public void beginPart(
                org.jboss.resteasy.reactive.common.util.CaseInsensitiveMap<String> headers) {
            parts++;
            disposition = headers.getFirst("Content-Disposition");
        }

        @Override
        public void data(ByteBuffer buffer) throws IOException {
            int n = buffer.remaining();
            dataBytes += n;
            crc.update(buffer.duplicate());
            if (collectBytes) {
                byte[] bytes = new byte[n];
                buffer.duplicate().get(bytes);
                sink.write(bytes);
            }
        }

        @Override
        public void endPart() {
            // nothing to finalize
        }
    }
}
