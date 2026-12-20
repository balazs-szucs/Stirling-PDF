package stirling.software.SPDF.service.translate;

import static java.util.regex.Pattern.CASE_INSENSITIVE;

import java.util.regex.Pattern;

/** Heuristics that keep equations, math glyphs, code, and non-linguistic lines untouched. */
final class FormulaDetector {

    private static final String MATH_FONT_TOKENS =
            "cmmi|cmsy|cmex|msam|msbm|symbol|math|mtmi|mtsy|mtex|mtextra|advmt|symbolpi"
                    + "|euler|stix.*math|latinmodern.*math"
                    + "|asana|pxmi|pxsy|pxex|txmi|txsy|txex|newpxmi|newpxsy|newpxex|pxmia|txmia";
    private static final String MONO_FONT_TOKENS =
            "mono|courier|consol|menlo|monaco|code|inconsolata|sourcecode";
    private static final String PROTECTED_FONT_TOKENS =
            "barcode|idautomation|code39|code128|datamatrix|pdf417|dingbat|wingding|webding"
                    + "|marlett|advpi|advpspi|europapi|universal.*pi|pifont|symbolpi|mtextra"
                    + "|bookshelfsymbol|msoutlook|starbats|opensymbol"
                    + "|awesome|symbola|mdl2|glyphicons|icomoon|materialicons"
                    + "|fontawesome|emoji|icon|maestro|emmentaler|bravura|gonville|petrucci"
                    + "|feta|lilypond";
    private static final String HARD_MATH_SYMBOLS =
            "∑∏∫∬∭∮√∞∂∇≈≠≤≥±∓∈∉∋⊂⊃⊆⊇∪∩∀∃∅∴∵⇒⇔↦⊕⊗⊥∥∠∡∢∛∜∝∟ℵℏℓ℘ℜℑℝℕℤℂℚ";
    private static final Pattern MATH_FONT = fontPattern(MATH_FONT_TOKENS);
    private static final Pattern MONO_FONT = fontPattern(MONO_FONT_TOKENS);
    private static final Pattern PROTECTED_FONT = fontPattern(PROTECTED_FONT_TOKENS);
    private static final Pattern EQUATION_PATTERN =
            Pattern.compile(
                    "(?<![A-Za-z0-9])[A-Za-zα-ωΑ-Ω0-9)\\]}]\\s*[=≈≤≥≠]\\s*[-+A-Za-zα-ωΑ-Ω0-9({\\[]");
    private static final Pattern URL_PATTERN =
            Pattern.compile("(?i)(https?://|www\\.|mailto:)\\S+");
    private static final Pattern LITERAL_WORD =
            Pattern.compile("(?i)(true|false|null|none|undefined)");

    private FormulaDetector() {}

    private static Pattern fontPattern(String tokens) {
        return Pattern.compile(tokens, CASE_INSENSITIVE);
    }

    static boolean isMathFont(String fontName) {
        return fontName != null && !fontName.isEmpty() && MATH_FONT.matcher(fontName).find();
    }

    static boolean isMonospaceFont(String fontName) {
        return fontName != null && !fontName.isEmpty() && MONO_FONT.matcher(fontName).find();
    }

    static boolean isProtectedFont(String fontName) {
        return fontName != null && !fontName.isEmpty() && PROTECTED_FONT.matcher(fontName).find();
    }

    static boolean isHardMathSymbol(int codePoint) {
        return HARD_MATH_SYMBOLS.indexOf(codePoint) >= 0
                || (codePoint >= 0x1D400 && codePoint <= 0x1D7FF);
    }

    static boolean looksLikeEquation(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        if (text.contains("://") || text.contains("www.")) {
            return false;
        }
        return EQUATION_PATTERN.matcher(text).find();
    }

    /**
     * Conservative test: skip standalone equations and math-dominant lines while keeping long prose
     * sentences with only a few inline variables or symbols (such as "at redshift z = 2.22" or
     * "(τ_90 ~ 257 s)") translatable as complete paragraphs.
     */
    static boolean isFormulaLine(String text, int mathFontGlyphs, int hardMathSymbols) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String trimmed = text.trim();
        int letters = 0;
        int nonSpace = 0;
        for (int i = 0; i < trimmed.length(); ) {
            int cp = trimmed.codePointAt(i);
            if (!Character.isWhitespace(cp)) {
                nonSpace++;
                if (Character.isLetter(cp)) {
                    letters++;
                }
            }
            i += Character.charCount(cp);
        }
        if (nonSpace == 0) {
            return true;
        }
        if (hardMathSymbols >= 1) {
            return true;
        }
        if (mathFontGlyphs > 0 && (nonSpace < 35 || mathFontGlyphs * 3 >= nonSpace)) {
            return true;
        }
        if (!looksLikeEquation(trimmed)) {
            return false;
        }
        if (trimmed.length() < 60) {
            return true;
        }
        int matches = 0;
        var matcher = EQUATION_PATTERN.matcher(trimmed);
        while (matcher.find()) {
            matches++;
        }
        if (matches >= 2) {
            return true;
        }
        return letters * 10 < nonSpace * 6;
    }

    static boolean isBulletGlyph(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) {
                continue;
            }
            if ("•●▪◦‣·–—".indexOf(cp) < 0) {
                return false;
            }
        }
        return true;
    }

    static boolean isNonLinguistic(String text) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        if (trimmed.length() == 1) {
            Character.UnicodeScript script = Character.UnicodeScript.of(trimmed.codePointAt(0));
            return script != Character.UnicodeScript.HAN
                    && script != Character.UnicodeScript.HIRAGANA
                    && script != Character.UnicodeScript.KATAKANA
                    && script != Character.UnicodeScript.HANGUL;
        }
        int letters = 0;
        for (int i = 0; i < trimmed.length(); ) {
            int cp = trimmed.codePointAt(i);
            if (Character.isLetter(cp)) {
                letters++;
            }
            i += Character.charCount(cp);
        }
        if (letters == 0) {
            return true;
        }
        if (URL_PATTERN.matcher(trimmed).matches()) {
            return true;
        }
        return LITERAL_WORD.matcher(trimmed).matches();
    }
}
