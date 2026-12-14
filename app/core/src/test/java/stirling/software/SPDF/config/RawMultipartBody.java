package stirling.software.SPDF.config;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Deterministic raw multipart/form-data builder for parser fixtures. */
final class RawMultipartBody {

    private RawMultipartBody() {}

    static byte[] partHead(String boundary, String fieldName, String fileName, String contentType) {
        return partHead(boundary, fieldName, fileName, contentType, "\r\n");
    }

    static byte[] partHead(
            String boundary,
            String fieldName,
            String fileName,
            String contentType,
            String lineEnding) {
        StringBuilder headers = new StringBuilder();
        headers.append("--").append(boundary).append(lineEnding);
        headers.append("Content-Disposition: form-data; name=\"")
                .append(fieldName)
                .append("\"; filename=\"")
                .append(fileName)
                .append("\"")
                .append(lineEnding);
        headers.append("Content-Type: ").append(contentType).append(lineEnding);
        headers.append(lineEnding);
        return headers.toString().getBytes(StandardCharsets.UTF_8);
    }

    static byte[] closingTail(String boundary) {
        return ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
    }

    static byte[] rawBody(
            String boundary,
            String fieldName,
            String fileName,
            String contentType,
            byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(partHead(boundary, fieldName, fileName, contentType));
        out.writeBytes(payload);
        out.writeBytes(closingTail(boundary));
        return out.toByteArray();
    }
}
