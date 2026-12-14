package stirling.software.proprietary.security.oauth2;

import java.util.LinkedHashMap;

import org.apache.hc.client5.http.entity.DeflateInputStreamFactory;
import org.apache.hc.client5.http.entity.GZIPInputStreamFactory;
import org.apache.hc.client5.http.entity.InputStreamFactory;

/** Outbound HTTP for identity-provider calls, limited to gzip and deflate responses. */
public final class IdpHttpClient {

    private IdpHttpClient() {}

    // brotli dec 0.1.2 on the classpath truncates br bodies after a one-byte read (#9033).
    public static LinkedHashMap<String, InputStreamFactory> contentDecoders() {
        LinkedHashMap<String, InputStreamFactory> decoders = new LinkedHashMap<>();
        decoders.put("gzip", GZIPInputStreamFactory.getInstance());
        decoders.put("x-gzip", GZIPInputStreamFactory.getInstance());
        decoders.put("deflate", DeflateInputStreamFactory.getInstance());
        return decoders;
    }
}
