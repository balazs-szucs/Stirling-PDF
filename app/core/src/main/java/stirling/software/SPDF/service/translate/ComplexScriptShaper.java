package stirling.software.SPDF.service.translate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.Bidi;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import stirling.software.SPDF.service.translate.DocumentFonts.Style;
import stirling.software.jpdfium.model.ShapedGlyph;
import stirling.software.jpdfium.panama.FontLib;

/**
 * Shapes complex-script and bidirectional text lines into positioned glyph IDs using JPDFium's
 * bundled HarfBuzz engine and the JDK BiDi algorithm. Output fonts must be loaded without
 * subsetting so PDFBox writes {@code /CIDToGIDMap /Identity} matching HarfBuzz glyph IDs.
 */
final class ComplexScriptShaper {

    private static final int MAX_SHAPE_CACHE = 20_000;
    private static final Map<String, Map<Integer, Boolean>> COVERAGE_CACHE = new HashMap<>();
    private static final Map<String, Map<String, List<ShapedGlyph>>> SHAPE_CACHE = new HashMap<>();

    record ShapedRun(String fontName, String logicalText, List<ShapedGlyph> glyphs) {}

    record ShapedLine(String logicalText, List<ShapedRun> runs, float widthEm) {}

    private ComplexScriptShaper() {}

    static boolean needsShaping(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (isComplexScript(Character.UnicodeScript.of(cp))) {
                return true;
            }
        }
        return false;
    }

    static boolean isRtlLanguage(String language) {
        if (language == null) {
            return false;
        }
        String lang = language.toLowerCase(Locale.ROOT);
        return lang.startsWith("ar")
                || lang.startsWith("he")
                || lang.startsWith("iw")
                || lang.startsWith("fa")
                || lang.startsWith("ur");
    }

    static boolean startsRtl(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            byte dir = Character.getDirectionality(cp);
            if (dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT
                    || dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) {
                return true;
            }
            if (dir == Character.DIRECTIONALITY_LEFT_TO_RIGHT) {
                return false;
            }
        }
        return false;
    }

    /** True for target scripts that still lack a bundled font for shaping. */
    static boolean isUnsupportedTargetLanguage(String language) {
        if (language == null) {
            return false;
        }
        String lang = language.toLowerCase(Locale.ROOT);
        return lang.startsWith("bn")
                || lang.startsWith("pa")
                || lang.startsWith("gu")
                || lang.startsWith("ta")
                || lang.startsWith("te")
                || lang.startsWith("kn")
                || lang.startsWith("si")
                || lang.startsWith("lo")
                || lang.startsWith("km")
                || lang.startsWith("my")
                || lang.startsWith("am")
                || lang.startsWith("ti");
    }

    static List<String> candidateFonts(String targetLanguage, String text, Style style) {
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        String lang = targetLanguage == null ? "" : targetLanguage.toLowerCase(Locale.ROOT);
        boolean arabic = hasScript(text, Character.UnicodeScript.ARABIC);
        boolean hebrew = hasScript(text, Character.UnicodeScript.HEBREW);
        boolean devanagari = hasScript(text, Character.UnicodeScript.DEVANAGARI);
        boolean thai = hasScript(text, Character.UnicodeScript.THAI);
        boolean malayalam = hasScript(text, Character.UnicodeScript.MALAYALAM);
        boolean tibetan = hasScript(text, Character.UnicodeScript.TIBETAN);
        if (arabic || lang.startsWith("ar") || lang.startsWith("fa") || lang.startsWith("ur")) {
            ordered.add("NotoSansArabic-Regular.ttf");
        }
        if (hebrew || lang.startsWith("he") || lang.startsWith("iw")) {
            ordered.add("NotoSansHebrew-Regular.ttf");
        }
        if (devanagari || lang.startsWith("hi") || lang.startsWith("mr") || lang.startsWith("ne")) {
            ordered.add("NotoSansDevanagari-Regular.ttf");
        }
        if (thai || lang.startsWith("th")) {
            ordered.add("NotoSansThai-Regular.ttf");
        }
        if (malayalam || lang.startsWith("ml")) {
            ordered.add("NotoSansMalayalam-Regular.ttf");
        }
        if (tibetan || lang.startsWith("bo") || lang.startsWith("dz")) {
            ordered.add("NotoSerifTibetan-Regular.ttf");
        }
        ordered.add(DocumentFonts.latinFaceName(style));
        ordered.add("LiberationSans-Regular.ttf");
        ordered.add("NotoSans-Regular.ttf");
        ordered.add("DejaVuSans.ttf");

        List<String> available = new ArrayList<>(ordered.size());
        for (String name : ordered) {
            try {
                DocumentFonts.bundledFont(name);
                available.add(name);
            } catch (IOException ignored) {
                // optional fallback face
            }
        }
        return available;
    }

    static boolean coversAll(List<String> fonts, String text) {
        if (fonts.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || isJoinControl(cp)) {
                continue;
            }
            boolean ok = false;
            for (String font : fonts) {
                if (covers(font, cp)) {
                    ok = true;
                    break;
                }
            }
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    static ShapedLine shapeLine(String text, List<String> fonts, boolean baseRtl) {
        if (text.isEmpty() || fonts.isEmpty()) {
            return new ShapedLine(text, List.of(), 0f);
        }
        Bidi bidi =
                new Bidi(
                        text,
                        baseRtl ? Bidi.DIRECTION_RIGHT_TO_LEFT : Bidi.DIRECTION_LEFT_TO_RIGHT);
        int runCount = bidi.getRunCount();
        byte[] levels = new byte[runCount];
        Integer[] order = new Integer[runCount];
        for (int r = 0; r < runCount; r++) {
            levels[r] = (byte) bidi.getRunLevel(r);
            order[r] = r;
        }
        Bidi.reorderVisually(levels, 0, order, 0, runCount);

        List<ShapedRun> shapedRuns = new ArrayList<>();
        float totalWidthEm = 0f;
        for (int k = 0; k < runCount; k++) {
            int r = order[k];
            String runText = text.substring(bidi.getRunStart(r), bidi.getRunLimit(r));
            if (runText.isEmpty()) {
                continue;
            }
            boolean runRtl = (levels[r] & 1) == 1;
            List<FontSpan> spans = splitByFont(fonts, runText);
            if (runRtl) {
                Collections.reverse(spans);
            }
            for (FontSpan span : spans) {
                String shapeInput =
                        runRtl && !hasStrongRtl(span.text())
                                ? mirrorBrackets(span.text())
                                : span.text();
                List<ShapedGlyph> glyphs = shapeUnit(span.font(), shapeInput);
                for (ShapedGlyph glyph : glyphs) {
                    totalWidthEm += glyph.advanceX();
                }
                shapedRuns.add(new ShapedRun(span.font(), span.text(), glyphs));
            }
        }
        return new ShapedLine(text, List.copyOf(shapedRuns), totalWidthEm);
    }

    static float measureEm(String text, List<String> fonts, boolean baseRtl) {
        return shapeLine(text, fonts, baseRtl).widthEm();
    }

    static List<String> breakGraphemes(String text) {
        BreakIterator it = BreakIterator.getCharacterInstance(Locale.ROOT);
        it.setText(text);
        List<String> clusters = new ArrayList<>();
        int start = it.first();
        for (int end = it.next(); end != BreakIterator.DONE; start = end, end = it.next()) {
            clusters.add(text.substring(start, end));
        }
        return clusters;
    }

    static List<String> tokenizeForLineBreak(String text, String targetLanguage) {
        String lang = targetLanguage == null ? "" : targetLanguage.toLowerCase(Locale.ROOT);
        boolean nonSpacedIndic =
                lang.startsWith("th")
                        || lang.startsWith("bo")
                        || lang.startsWith("dz")
                        || hasScript(text, Character.UnicodeScript.THAI)
                        || hasScript(text, Character.UnicodeScript.TIBETAN);
        if (!nonSpacedIndic) {
            return List.of();
        }
        Locale locale = lang.startsWith("th") ? Locale.forLanguageTag("th") : Locale.ROOT;
        BreakIterator it = BreakIterator.getLineInstance(locale);
        it.setText(text);
        List<String> pieces = new ArrayList<>();
        int start = it.first();
        for (int end = it.next(); end != BreakIterator.DONE; start = end, end = it.next()) {
            pieces.add(text.substring(start, end));
        }
        return pieces;
    }

    static String utf16BeHexWithBom(String text) {
        byte[] bytes = ("\uFEFF" + text).getBytes(StandardCharsets.UTF_16BE);
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(String.format("%02X", b));
        }
        return hex.toString();
    }

    private record FontSpan(String font, String text) {}

    private static List<FontSpan> splitByFont(List<String> fonts, String text) {
        List<FontSpan> spans = new ArrayList<>();
        String currentFont = null;
        StringBuilder buf = new StringBuilder();
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            String chosen;
            if (isJoinControl(cp) && currentFont != null) {
                chosen = currentFont;
            } else {
                chosen = fontFor(fonts, cp);
            }
            if (currentFont != null && !currentFont.equals(chosen)) {
                spans.add(new FontSpan(currentFont, buf.toString()));
                buf.setLength(0);
            }
            currentFont = chosen;
            buf.appendCodePoint(cp);
        }
        if (currentFont != null && !buf.isEmpty()) {
            spans.add(new FontSpan(currentFont, buf.toString()));
        }
        return spans;
    }

    private static String fontFor(List<String> fonts, int codePoint) {
        for (String font : fonts) {
            if (covers(font, codePoint)) {
                return font;
            }
        }
        return fonts.get(0);
    }

    private static boolean covers(String fontName, int codePoint) {
        synchronized (COVERAGE_CACHE) {
            Map<Integer, Boolean> map =
                    COVERAGE_CACHE.computeIfAbsent(fontName, k -> new HashMap<>());
            Boolean known = map.get(codePoint);
            if (known != null) {
                return known;
            }
            boolean result;
            try {
                boolean[] covered =
                        FontLib.coversText(
                                DocumentFonts.bundledFont(fontName), new int[] {codePoint});
                result = covered.length > 0 && covered[0];
            } catch (IOException | RuntimeException e) {
                result = false;
            }
            map.put(codePoint, result);
            return result;
        }
    }

    private static List<ShapedGlyph> shapeUnit(String fontName, String text) {
        synchronized (SHAPE_CACHE) {
            Map<String, List<ShapedGlyph>> map =
                    SHAPE_CACHE.computeIfAbsent(fontName, k -> new HashMap<>());
            List<ShapedGlyph> cached = map.get(text);
            if (cached != null) {
                return cached;
            }
            List<ShapedGlyph> glyphs;
            try {
                glyphs =
                        List.copyOf(
                                FontLib.shapeText(DocumentFonts.bundledFont(fontName), text, 1f));
            } catch (IOException | RuntimeException e) {
                glyphs = List.of();
            }
            if (map.size() < MAX_SHAPE_CACHE) {
                map.put(text, glyphs);
            }
            return glyphs;
        }
    }

    private static boolean hasStrongRtl(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            byte dir = Character.getDirectionality(cp);
            if (dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT
                    || dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) {
                return true;
            }
        }
        return false;
    }

    private static String mirrorBrackets(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            int mirrored =
                    switch (cp) {
                        case '(' -> ')';
                        case ')' -> '(';
                        case '[' -> ']';
                        case ']' -> '[';
                        case '{' -> '}';
                        case '}' -> '{';
                        case '«' -> '»';
                        case '»' -> '«';
                        case '‹' -> '›';
                        case '›' -> '‹';
                        default -> cp;
                    };
            out.appendCodePoint(mirrored);
        }
        return out.toString();
    }

    private static boolean isJoinControl(int cp) {
        return cp == 0x200C
                || cp == 0x200D
                || cp == 0x200E
                || cp == 0x200F
                || cp == 0x061C
                || cp == 0x00AD;
    }

    private static boolean hasScript(String text, Character.UnicodeScript script) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.UnicodeScript.of(cp) == script) {
                return true;
            }
        }
        return false;
    }

    private static boolean isComplexScript(Character.UnicodeScript script) {
        return switch (script) {
            case ARABIC,
                    HEBREW,
                    DEVANAGARI,
                    BENGALI,
                    GURMUKHI,
                    GUJARATI,
                    ORIYA,
                    TAMIL,
                    TELUGU,
                    KANNADA,
                    MALAYALAM,
                    SINHALA,
                    THAI,
                    LAO,
                    TIBETAN,
                    MYANMAR,
                    KHMER,
                    SYRIAC,
                    NKO,
                    MONGOLIAN,
                    ADLAM ->
                    true;
            default -> false;
        };
    }
}
