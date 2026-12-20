package stirling.software.SPDF.service.translate;

import java.io.IOException;
import java.util.List;

/**
 * Sends batches of text segments to a translation model.
 *
 * <p>Implementations must return one entry per segment they managed to translate, keyed by the
 * segment id they were given. Missing ids are treated as failed segments by the caller, which keeps
 * the original text. Implementations must not log document text.
 */
interface TranslationClient {

    /** One source segment. {@code id} is opaque to the model and echoed back on the result. */
    record Segment(String id, String text) {}

    /**
     * Translates {@code segments} into {@code targetLanguage}. {@code sourceLanguage} may be {@code
     * auto}.
     */
    List<Segment> translate(List<Segment> segments, String sourceLanguage, String targetLanguage)
            throws IOException, InterruptedException;
}
