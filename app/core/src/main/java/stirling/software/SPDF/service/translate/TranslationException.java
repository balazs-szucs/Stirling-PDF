package stirling.software.SPDF.service.translate;

/** Translation failed in a way the caller must surface instead of silently returning a copy. */
public final class TranslationException extends RuntimeException {

    public TranslationException(String message) {
        super(message);
    }

    public TranslationException(String message, Throwable cause) {
        super(message, cause);
    }
}
