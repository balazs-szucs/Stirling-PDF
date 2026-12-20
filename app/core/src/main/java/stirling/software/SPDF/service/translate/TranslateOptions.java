package stirling.software.SPDF.service.translate;

import java.util.Set;

/** Resolved translation configuration for one request. */
public record TranslateOptions(
        String sourceLanguage,
        String targetLanguage,
        Set<Integer> pages,
        boolean preserveFormulas) {}
