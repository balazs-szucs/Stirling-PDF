package stirling.software.SPDF.service.translate;

/** Translated PDF bytes plus the run report; returned by the byte-oriented engine entry point. */
public record TranslationOutcome(byte[] pdf, TranslationReport report) {}
