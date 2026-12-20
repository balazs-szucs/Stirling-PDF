package stirling.software.SPDF.service.translate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

/**
 * Loads the fonts a translated document needs. Latin output that fits WinAnsi reuses the
 * standard-14 face closest to the source block's family and weight, so no font bytes are embedded
 * and the typography keeps its serif/sans/mono character. Non-Latin targets and characters outside
 * WinAnsi use an embedded subset of the matching bundled Noto or Liberation face, with DejaVu Sans
 * as the last-resort fallback.
 */
final class DocumentFonts {

    private static final String FONT_DIR = "/static/fonts/";
    private static final String FALLBACK = "DejaVuSans.ttf";
    private static final Map<String, byte[]> FONT_BYTES = new HashMap<>();

    enum Family {
        SERIF,
        SANS,
        MONO
    }

    record Style(Family family, boolean bold, boolean italic) {}

    private final PDDocument document;
    private final Map<String, Face> faces = new HashMap<>();
    private final Map<String, PDType0Font> shapedFonts = new HashMap<>();
    private final Map<Style, Face> standardFaces = new HashMap<>();
    private Family fallbackFamily = Family.SANS;

    DocumentFonts(PDDocument document) {
        this.document = document;
    }

    static byte[] bundledFont(String name) throws IOException {
        synchronized (FONT_BYTES) {
            byte[] bytes = FONT_BYTES.get(name);
            if (bytes == null) {
                try (InputStream in = DocumentFonts.class.getResourceAsStream(FONT_DIR + name)) {
                    if (in == null) {
                        throw new IOException("Bundled font not found: " + name);
                    }
                    bytes = in.readAllBytes();
                }
                FONT_BYTES.put(name, bytes);
            }
            return bytes;
        }
    }

    Face face(String name) throws IOException {
        Face cached = faces.get(name);
        if (cached != null) {
            return cached;
        }
        PDFont font = PDType0Font.load(document, new ByteArrayInputStream(bundledFont(name)), true);
        Face face = new Face(font, name);
        faces.put(name, face);
        return face;
    }

    /**
     * Loads an unsubsetted Type0 font so {@code /CIDToGIDMap /Identity} stays intact for raw
     * HarfBuzz glyph IDs. Do not call {@code showText} on this font instance.
     */
    PDType0Font shapedFont(String name) throws IOException {
        PDType0Font cached = shapedFonts.get(name);
        if (cached != null) {
            return cached;
        }
        PDType0Font font =
                PDType0Font.load(document, new ByteArrayInputStream(bundledFont(name)), false);
        shapedFonts.put(name, font);
        return font;
    }

    /** Infers a document-level Latin family for subset fonts whose descriptors omit family bits. */
    void observeDocument(java.util.List<PdfLayout.TextBlock> blocks) {
        long serif = 0;
        long sans = 0;
        for (PdfLayout.TextBlock block : blocks) {
            int weight = Math.max(1, block.text == null ? 1 : block.text.length());
            String name = block.fontName == null ? "" : block.fontName.toLowerCase(Locale.ROOT);
            if ((block.fontFlags & 2) != 0 || isSerifName(name)) {
                serif += weight;
            } else if (isSansName(name)) {
                sans += weight;
            }
        }
        fallbackFamily = serif > sans ? Family.SERIF : Family.SANS;
    }

    private static boolean isSerifName(String name) {
        return name.contains("serif")
                || name.contains("roman")
                || name.contains("times")
                || name.contains("georgia")
                || name.contains("garamond")
                || name.contains("cambria")
                || name.contains("palatino")
                || name.contains("book")
                || name.contains("mincho")
                || name.contains("song")
                || name.contains("sung")
                || name.contains("simsun")
                || name.contains("mingliu")
                || name.contains("caladea")
                || name.contains("tinos")
                || name.contains("nimbusrom")
                || name.contains("urwpalladio")
                || name.contains("century")
                || name.contains("charter")
                || name.contains("baskerville")
                || name.contains("cmr")
                || name.contains("cmbx")
                || name.contains("cmti")
                || name.contains("cmsl")
                || name.contains("lmr")
                || name.contains("lmbx")
                || name.contains("lmti")
                || name.contains("lmsl");
    }

    private static boolean isSansName(String name) {
        return name.contains("sans")
                || name.contains("helvetica")
                || name.contains("arial")
                || name.contains("calibri")
                || name.contains("verdana")
                || name.contains("tahoma")
                || name.contains("segoe")
                || name.contains("roboto")
                || name.contains("inter")
                || name.contains("lato")
                || name.contains("gothic");
    }

    /** Picks the face chain for one block, preserving the source face's family and emphasis. */
    Chain chainFor(String targetLanguage, String text, String sourceFontName, boolean sourceBold)
            throws IOException {
        return chainFor(targetLanguage, text, sourceFontName, sourceBold, false, 0);
    }

    Chain chainFor(
            String targetLanguage,
            String text,
            String sourceFontName,
            boolean sourceBold,
            boolean sourceItalic,
            int sourceFlags)
            throws IOException {
        Style style = styleFor(sourceFontName, sourceBold, sourceItalic, sourceFlags);
        String lowerName = sourceFontName == null ? "" : sourceFontName.toLowerCase(Locale.ROOT);
        boolean familyKnown =
                (sourceFlags & 3) != 0
                        || isSerifName(lowerName)
                        || isSansName(lowerName)
                        || lowerName.contains("courier")
                        || lowerName.contains("mono");
        if (!familyKnown && fallbackFamily == Family.SERIF) {
            style = new Style(Family.SERIF, style.bold(), style.italic());
        }
        String scriptFace = scriptFace(targetLanguage, text);
        if (scriptFace != null) {
            Face primary = face(scriptFace);
            Face fallback = canEncode(primary, text) ? null : face(FALLBACK);
            return new Chain(primary, fallback);
        }
        Face standard = standardFace(style);
        if (canEncode(standard, text)) {
            return new Chain(standard, null);
        }
        Face primary = face(latinFaceName(style));
        Face fallback = null;
        if (!canEncode(primary, text)) {
            fallback = face(FALLBACK);
        }
        return new Chain(primary, fallback);
    }

    /** Kept for callers without source-font information. */
    Chain chainFor(String targetLanguage, String text) throws IOException {
        return chainFor(targetLanguage, text, "", false);
    }

    private String scriptFace(String targetLanguage, String text) {
        String lang = targetLanguage == null ? "" : targetLanguage.toLowerCase(Locale.ROOT);
        boolean han = false;
        boolean kana = false;
        boolean hangul = false;
        boolean arabic = false;
        boolean hebrew = false;
        boolean devanagari = false;
        boolean thai = false;
        boolean malayalam = false;
        boolean tibetan = false;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            Character.UnicodeScript script = Character.UnicodeScript.of(cp);
            switch (script) {
                case HAN -> han = true;
                case HIRAGANA, KATAKANA -> kana = true;
                case HANGUL -> hangul = true;
                case ARABIC -> arabic = true;
                case HEBREW -> hebrew = true;
                case DEVANAGARI -> devanagari = true;
                case THAI -> thai = true;
                case MALAYALAM -> malayalam = true;
                case TIBETAN -> tibetan = true;
                default -> {}
            }
            i += Character.charCount(cp);
        }
        if (kana || lang.startsWith("ja")) {
            return "NotoSansJP-Regular.ttf";
        }
        if (hangul || lang.startsWith("ko")) {
            return "NotoSansKR-Regular.ttf";
        }
        if (han || lang.startsWith("zh")) {
            boolean traditional =
                    lang.startsWith("zh-tw")
                            || lang.startsWith("zh-hk")
                            || lang.startsWith("zh-mo")
                            || lang.equals("zh-hant");
            return traditional ? "NotoSansTC-Regular.ttf" : "NotoSansSC-Regular.ttf";
        }
        if (arabic || lang.startsWith("ar") || lang.startsWith("fa") || lang.startsWith("ur")) {
            return "NotoSansArabic-Regular.ttf";
        }
        if (hebrew || lang.startsWith("he") || lang.startsWith("iw")) {
            return "NotoSansHebrew-Regular.ttf";
        }
        if (devanagari || lang.startsWith("hi") || lang.startsWith("mr") || lang.startsWith("ne")) {
            return "NotoSansDevanagari-Regular.ttf";
        }
        if (thai || lang.startsWith("th")) {
            return "NotoSansThai-Regular.ttf";
        }
        if (malayalam || lang.startsWith("ml")) {
            return "NotoSansMalayalam-Regular.ttf";
        }
        if (tibetan || lang.startsWith("bo")) {
            return "NotoSerifTibetan-Regular.ttf";
        }
        return null;
    }

    static Style styleFor(String fontName, boolean bold) {
        return styleFor(fontName, bold, false, 0);
    }

    static Style styleFor(String fontName, boolean bold, boolean italic) {
        return styleFor(fontName, bold, italic, 0);
    }

    static Style styleFor(String fontName, boolean bold, int flags) {
        return styleFor(fontName, bold, false, flags);
    }

    static Style styleFor(String fontName, boolean bold, boolean italic, int flags) {
        String name = fontName == null ? "" : fontName.toLowerCase(Locale.ROOT);
        boolean isItalic =
                italic
                        || (flags & 64) != 0
                        || name.contains("italic")
                        || name.contains("oblique")
                        || name.contains("slanted")
                        || name.contains("cmti")
                        || name.contains("cmsl")
                        || name.contains("lmti")
                        || name.contains("lmsl")
                        || name.matches(".*(?:^|[+\\-_ ,])(?:i|it|ital|ob|obl|obi|sl)$");
        boolean heavy =
                bold
                        || (flags & 262144) != 0
                        || name.contains("bold")
                        || name.contains("black")
                        || name.contains("heavy")
                        || name.contains("semibold")
                        || name.contains("demibold")
                        || name.contains("demi")
                        || name.contains("extrabold")
                        || name.contains("cmbx")
                        || name.contains("lmbx")
                        || name.matches(".*(?:^|[+\\-_ ,])(?:b|bd|bk|sb)$");
        boolean mono =
                (flags & 1) != 0
                        || name.contains("mono")
                        || name.contains("courier")
                        || name.contains("consol")
                        || name.contains("menlo")
                        || name.contains("typewriter")
                        || name.contains("cmtt")
                        || name.contains("lmtt");
        boolean serif =
                (flags & 2) != 0
                        || name.contains("serif")
                        || name.contains("roman")
                        || name.contains("times")
                        || name.contains("georgia")
                        || name.contains("garamond")
                        || name.contains("cambria")
                        || name.contains("palatino")
                        || name.contains("book")
                        || name.contains("song")
                        || name.contains("sung")
                        || name.contains("mincho")
                        || name.contains("batang")
                        || name.contains("caladea")
                        || name.contains("tinos")
                        || name.contains("simsun")
                        || name.contains("mingliu")
                        || name.contains("nimbusrom")
                        || name.contains("urwpalladio")
                        || name.contains("century")
                        || name.contains("charter")
                        || name.contains("baskerville")
                        || name.contains("cmr")
                        || name.contains("cmbx")
                        || name.contains("cmti")
                        || name.contains("cmsl")
                        || name.contains("lmr")
                        || name.contains("lmbx")
                        || name.contains("lmti")
                        || name.contains("lmsl");
        Family family = mono ? Family.MONO : serif ? Family.SERIF : Family.SANS;
        return new Style(family, heavy, isItalic);
    }

    private Face standardFace(Style style) {
        Face cached = standardFaces.get(style);
        if (cached != null) {
            return cached;
        }
        Standard14Fonts.FontName name =
                switch (style.family()) {
                    case SERIF ->
                            style.italic()
                                    ? (style.bold()
                                            ? Standard14Fonts.FontName.TIMES_BOLD_ITALIC
                                            : Standard14Fonts.FontName.TIMES_ITALIC)
                                    : (style.bold()
                                            ? Standard14Fonts.FontName.TIMES_BOLD
                                            : Standard14Fonts.FontName.TIMES_ROMAN);
                    case MONO ->
                            style.italic()
                                    ? (style.bold()
                                            ? Standard14Fonts.FontName.COURIER_BOLD_OBLIQUE
                                            : Standard14Fonts.FontName.COURIER_OBLIQUE)
                                    : (style.bold()
                                            ? Standard14Fonts.FontName.COURIER_BOLD
                                            : Standard14Fonts.FontName.COURIER);
                    case SANS ->
                            style.italic()
                                    ? (style.bold()
                                            ? Standard14Fonts.FontName.HELVETICA_BOLD_OBLIQUE
                                            : Standard14Fonts.FontName.HELVETICA_OBLIQUE)
                                    : (style.bold()
                                            ? Standard14Fonts.FontName.HELVETICA_BOLD
                                            : Standard14Fonts.FontName.HELVETICA);
                };
        Face face = new Face(new PDType1Font(name), name.getName());
        standardFaces.put(style, face);
        return face;
    }

    static String latinFaceName(Style style) {
        String family =
                switch (style.family()) {
                    case SERIF -> "LiberationSerif";
                    case MONO -> "LiberationMono";
                    case SANS -> "LiberationSans";
                };
        String weight =
                style.italic()
                        ? (style.bold() ? "BoldItalic" : "Italic")
                        : (style.bold() ? "Bold" : "Regular");
        return family + "-" + weight + ".ttf";
    }

    private static boolean canEncode(Face face, String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (!face.supports(cp)) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    static final class Face {
        private final PDFont font;
        private final String name;
        private final Map<Integer, Float> widths = new HashMap<>();

        Face(PDFont font, String name) {
            this.font = font;
            this.name = name;
        }

        PDFont font() {
            return font;
        }

        String name() {
            return name;
        }

        boolean supports(int codePoint) {
            return !Float.isNaN(widthUnits(codePoint));
        }

        /** Width in PDF 1000-unit glyph space, or NaN when the face has no glyph. */
        float widthUnits(int codePoint) {
            Float cached = widths.get(codePoint);
            if (cached != null) {
                return cached;
            }
            float width;
            try {
                String value = new String(Character.toChars(codePoint));
                width = font.getStringWidth(value);
                if (Float.isNaN(width) || width < 0) {
                    width = Float.NaN;
                }
            } catch (IOException | RuntimeException e) {
                width = Float.NaN;
            }
            widths.put(codePoint, width);
            return width;
        }

        float ascent() {
            return 0.8f;
        }

        float descent() {
            return -0.2f;
        }
    }

    /** A primary face plus an optional fallback face, chosen per code point. */
    static final class Chain {
        private final Face primary;
        private final Face fallback;

        Chain(Face primary, Face fallback) {
            this.primary = primary;
            this.fallback = fallback;
        }

        Face primary() {
            return primary;
        }

        /** Returns the face for a code point, or null when neither face covers it. */
        Face faceFor(int codePoint) {
            if (!Float.isNaN(primary.widthUnits(codePoint))) {
                return primary;
            }
            if (fallback != null && !Float.isNaN(fallback.widthUnits(codePoint))) {
                return fallback;
            }
            return null;
        }

        boolean supports(int codePoint) {
            return faceFor(codePoint) != null;
        }

        /** Width in 1000-unit glyph space; returns NaN if any code point is unsupported. */
        float widthUnits(String text) {
            float total = 0f;
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                Face face = faceFor(cp);
                if (face == null) {
                    return Float.NaN;
                }
                total += face.widthUnits(cp);
                i += Character.charCount(cp);
            }
            return total;
        }
    }
}
