package stirling.software.SPDF.service.translate;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses a 1-based comma-separated page range list such as {@code 1-3,7}. */
public final class PageRanges {

    private static final Pattern RANGE = Pattern.compile("^(\\d+)(?:\\s*-\\s*(\\d+))?$");

    private PageRanges() {}

    /**
     * Resolves {@code spec} against a document with {@code pageCount} pages. A blank spec selects
     * every page. Results are zero-based page indices.
     *
     * @throws TranslationException when the spec is malformed or outside the document
     */
    public static Set<Integer> parse(String spec, int pageCount) {
        Set<Integer> pages = new LinkedHashSet<>();
        if (spec == null || spec.isBlank()) {
            for (int i = 0; i < pageCount; i++) {
                pages.add(i);
            }
            return pages;
        }
        for (String part : spec.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                throw new TranslationException("Page ranges contain an empty item.");
            }
            Matcher matcher = RANGE.matcher(trimmed);
            if (!matcher.matches()) {
                throw new TranslationException(
                        "Invalid page range '" + trimmed + "'; expected forms like 1-3,7.");
            }
            int start = parsePage(matcher.group(1));
            int end = matcher.group(2) == null ? start : parsePage(matcher.group(2));
            if (start < 1) {
                throw new TranslationException("Page numbers start at 1; got '" + trimmed + "'.");
            }
            if (start > end) {
                throw new TranslationException(
                        "Invalid page range '" + trimmed + "': start is after end.");
            }
            if (end > pageCount) {
                throw new TranslationException(
                        "Page range '"
                                + trimmed
                                + "' exceeds the document's "
                                + pageCount
                                + " page(s).");
            }
            for (int page = start; page <= end; page++) {
                pages.add(page - 1);
            }
        }
        return pages;
    }

    private static int parsePage(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new TranslationException("Page number '" + value + "' is out of range.");
        }
    }
}
