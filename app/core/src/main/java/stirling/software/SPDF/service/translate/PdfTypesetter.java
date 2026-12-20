package stirling.software.SPDF.service.translate;

import static stirling.software.SPDF.service.translate.PdfTranslationService.isCjk;

import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;

import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.util.Matrix;

import stirling.software.SPDF.service.translate.ComplexScriptShaper.ShapedLine;
import stirling.software.SPDF.service.translate.ComplexScriptShaper.ShapedRun;
import stirling.software.SPDF.service.translate.DocumentFonts.Chain;
import stirling.software.SPDF.service.translate.DocumentFonts.Face;
import stirling.software.SPDF.service.translate.PdfLayout.Alignment;
import stirling.software.SPDF.service.translate.PdfLayout.Glyph;
import stirling.software.SPDF.service.translate.PdfLayout.TextBlock;
import stirling.software.SPDF.service.translate.PdfLayout.TextLine;
import stirling.software.jpdfium.model.ShapedGlyph;

/**
 * Fits translated text into a block's original rectangle and draws it with the selected faces. Text
 * is wrapped in units proportional to font size, so shrinking a block only changes the threshold
 * rather than re-measuring every glyph.
 */
final class PdfTypesetter {

    private static final float MIN_FONT_SIZE = 0.2f;
    private static final float LINE_HEIGHT_FACTOR = 1.2f;
    private static final float FIT_TOLERANCE = 0.75f;
    private static final int FIT_ITERATIONS = 12;

    record TextRun(PDFont font, String text) {}

    record DrawShapedRun(PDType0Font font, List<ShapedGlyph> glyphs) {}

    record PlannedLine(
            float x,
            float baseline,
            List<TextRun> runs,
            String logicalText,
            List<DrawShapedRun> shapedRuns,
            float shapedWidthEm) {
        PlannedLine(float x, float baseline, List<TextRun> runs) {
            this(x, baseline, runs, null, List.of(), 0f);
        }
    }

    record TextPlan(TextBlock block, float fontSize, List<PlannedLine> lines) {}

    private record Token(String text, boolean space, float units) {}

    private record Wrapped(List<String> lines, float maxUnits) {}

    private PdfTypesetter() {}

    static TextPlan plan(
            TextBlock block, String translated, DocumentFonts fonts, String targetLanguage) {
        return plan(block, translated, fonts, targetLanguage, 1f);
    }

    static TextPlan plan(
            TextBlock block,
            String translated,
            DocumentFonts fonts,
            String targetLanguage,
            float sizeScale) {
        String text = normalize(translated);
        if (text.isEmpty() || text.equals(normalize(block.text))) {
            return null;
        }
        if (block.width() <= 1f || block.height() <= 0.5f) {
            return null;
        }
        if (ComplexScriptShaper.needsShaping(text)
                || ComplexScriptShaper.isRtlLanguage(targetLanguage)) {
            return planShaped(block, text, fonts, targetLanguage, sizeScale);
        }
        Chain chain;
        try {
            chain =
                    fonts.chainFor(
                            targetLanguage,
                            text,
                            block.fontName,
                            block.bold,
                            block.italic,
                            block.fontFlags);
        } catch (IOException | RuntimeException e) {
            return null;
        }
        text = expandUnsupported(text, chain);
        if (text == null) {
            return null;
        }
        List<Token> tokens = tokens(text, chain);
        if (tokens.isEmpty()) {
            return null;
        }

        float originalSize = block.fontSize > 0 ? block.fontSize : 12f;
        float firstBaseline = firstBaseline(block);
        float originalLineHeight = originalLineHeight(block, originalSize);
        float high = Math.max(MIN_FONT_SIZE, originalSize * sizeScale);
        float low = Math.min(high, Math.max(MIN_FONT_SIZE, originalSize * 0.25f));
        Wrapped wrapped = wrap(tokens, chain, high, block.width());
        float chosenSize;
        if (fits(
                wrapped,
                chain,
                high,
                block.width(),
                block.height(),
                originalLineHeight,
                originalSize)) {
            chosenSize = high;
        } else {
            Wrapped atLow = wrap(tokens, chain, low, block.width());
            if (!fits(
                    atLow,
                    chain,
                    low,
                    block.width(),
                    block.height(),
                    originalLineHeight,
                    originalSize)) {
                return null;
            }
            chosenSize = low;
            for (int i = 0; i < FIT_ITERATIONS; i++) {
                float mid = (low + high) / 2f;
                Wrapped atMid = wrap(tokens, chain, mid, block.width());
                if (fits(
                        atMid,
                        chain,
                        mid,
                        block.width(),
                        block.height(),
                        originalLineHeight,
                        originalSize)) {
                    low = mid;
                    chosenSize = mid;
                } else {
                    high = mid;
                }
            }
            wrapped = wrap(tokens, chain, chosenSize, block.width());
        }

        float lineHeight =
                Math.max(originalLineHeight * (chosenSize / originalSize), chosenSize * 1.18f);
        List<PlannedLine> lines = new ArrayList<>(wrapped.lines().size());
        Alignment alignment = block.alignment;
        if (PdfTranslationService.hasRtl(block.text)
                && !ComplexScriptShaper.isRtlLanguage(targetLanguage)
                && alignment == Alignment.RIGHT) {
            alignment = Alignment.LEFT;
        }
        for (int i = 0; i < wrapped.lines().size(); i++) {
            String line = wrapped.lines().get(i);
            float width = chain.widthUnits(line) * chosenSize / 1000f;
            float x =
                    switch (alignment) {
                        case LEFT -> block.x0;
                        case CENTER -> block.x0 + (block.width() - width) / 2f;
                        case RIGHT -> block.x1 - width;
                    };
            float baseline = firstBaseline - i * lineHeight;
            lines.add(new PlannedLine(x, baseline, runs(line, chain)));
        }
        return new TextPlan(block, chosenSize, List.copyOf(lines));
    }

    /** Approximate ink bounding boxes for each planned line in PDF user space. */
    static List<float[]> lineBoxes(TextPlan plan) {
        List<float[]> boxes = new ArrayList<>();
        float size = plan.fontSize();
        for (PlannedLine line : plan.lines()) {
            float width = 0f;
            if (!line.shapedRuns().isEmpty()) {
                width = line.shapedWidthEm() * size;
            } else {
                for (TextRun run : line.runs()) {
                    try {
                        width += run.font().getStringWidth(run.text()) / 1000f * size;
                    } catch (IOException | RuntimeException e) {
                        width += run.text().length() * size * 0.5f;
                    }
                }
            }
            float x0 = line.x();
            float x1 = x0 + width;
            float baseline = line.baseline();
            boxes.add(
                    new float[] {
                        Math.min(x0, x1),
                        baseline - size * 0.25f,
                        Math.max(x0, x1),
                        baseline + size * 0.85f
                    });
        }
        return boxes;
    }

    static void draw(PDPageContentStream stream, TextPlan plan) throws IOException {
        stream.saveGraphicsState();
        int rgb = plan.block().color;
        stream.setNonStrokingColor(
                ((rgb >> 16) & 0xFF) / 255f, ((rgb >> 8) & 0xFF) / 255f, (rgb & 0xFF) / 255f);
        double theta = Math.toRadians(plan.block().rotationDegrees);
        float cos = (float) Math.cos(theta);
        float sin = (float) Math.sin(theta);
        for (PlannedLine line : plan.lines()) {
            if (!line.shapedRuns().isEmpty()) {
                drawShapedLine(stream, line, plan.fontSize(), cos, sin);
                continue;
            }
            float contentX = cos * line.x() - sin * line.baseline();
            float contentY = sin * line.x() + cos * line.baseline();
            stream.beginText();
            stream.setTextMatrix(new Matrix(cos, sin, -sin, cos, contentX, contentY));
            for (TextRun run : line.runs()) {
                stream.setFont(run.font(), plan.fontSize());
                stream.showText(run.text());
            }
            stream.endText();
        }
        stream.restoreGraphicsState();
    }

    private static void drawShapedLine(
            PDPageContentStream stream, PlannedLine line, float fontSize, float cos, float sin)
            throws IOException {
        String actualHex =
                line.logicalText() == null
                        ? null
                        : ComplexScriptShaper.utf16BeHexWithBom(line.logicalText());
        if (actualHex != null) {
            stream.appendRawCommands("/Span << /ActualText <" + actualHex + "> >> BDC\n");
        }
        stream.beginText();
        float cursor = line.x();
        PDType0Font currentFont = null;
        for (DrawShapedRun run : line.shapedRuns()) {
            if (run.font() != currentFont) {
                stream.setFont(run.font(), fontSize);
                currentFont = run.font();
            }
            for (ShapedGlyph glyph : run.glyphs()) {
                float localX = cursor + glyph.offsetX() * fontSize;
                float localY = line.baseline() + glyph.offsetY() * fontSize;
                float tx = cos * localX - sin * localY;
                float ty = sin * localX + cos * localY;
                stream.setTextMatrix(new Matrix(cos, sin, -sin, cos, tx, ty));
                stream.appendRawCommands(String.format("<%04X> Tj\n", glyph.glyphId() & 0xFFFF));
                cursor += glyph.advanceX() * fontSize;
            }
        }
        stream.endText();
        if (actualHex != null) {
            stream.appendRawCommands("EMC\n");
        }
    }

    private static TextPlan planShaped(
            TextBlock block,
            String text,
            DocumentFonts fonts,
            String targetLanguage,
            float sizeScale) {
        DocumentFonts.Style style =
                DocumentFonts.styleFor(block.fontName, block.bold, block.italic, block.fontFlags);
        List<String> fontNames = ComplexScriptShaper.candidateFonts(targetLanguage, text, style);
        if (!ComplexScriptShaper.coversAll(fontNames, text)) {
            return null;
        }
        boolean baseRtl =
                ComplexScriptShaper.isRtlLanguage(targetLanguage)
                        || ComplexScriptShaper.startsRtl(text);
        List<Token> tokens = shapedTokens(text, fontNames, baseRtl, targetLanguage);
        if (tokens.isEmpty()) {
            return null;
        }
        float originalSize = block.fontSize > 0 ? block.fontSize : 12f;
        float firstBaseline = firstBaseline(block);
        float originalLineHeight = originalLineHeight(block, originalSize);
        float spaceUnits = ComplexScriptShaper.measureEm(" ", fontNames, baseRtl) * 1000f;
        float high = Math.max(MIN_FONT_SIZE, originalSize * sizeScale);
        float low = Math.min(high, Math.max(MIN_FONT_SIZE, originalSize * 0.25f));
        Wrapped wrapped = wrapShaped(tokens, fontNames, baseRtl, high, block.width(), spaceUnits);
        float chosenSize;
        if (fitsShaped(
                wrapped, high, block.width(), block.height(), originalLineHeight, originalSize)) {
            chosenSize = high;
        } else {
            Wrapped atLow = wrapShaped(tokens, fontNames, baseRtl, low, block.width(), spaceUnits);
            if (!fitsShaped(
                    atLow, low, block.width(), block.height(), originalLineHeight, originalSize)) {
                return null;
            }
            chosenSize = low;
            for (int i = 0; i < FIT_ITERATIONS; i++) {
                float mid = (low + high) / 2f;
                Wrapped atMid =
                        wrapShaped(tokens, fontNames, baseRtl, mid, block.width(), spaceUnits);
                if (fitsShaped(
                        atMid,
                        mid,
                        block.width(),
                        block.height(),
                        originalLineHeight,
                        originalSize)) {
                    low = mid;
                    chosenSize = mid;
                } else {
                    high = mid;
                }
            }
            wrapped = wrapShaped(tokens, fontNames, baseRtl, chosenSize, block.width(), spaceUnits);
        }

        Alignment alignment = block.alignment;
        if (baseRtl && alignment == Alignment.LEFT) {
            alignment = Alignment.RIGHT;
        }
        float lineHeight =
                Math.max(originalLineHeight * (chosenSize / originalSize), chosenSize * 1.18f);
        List<PlannedLine> lines = new ArrayList<>(wrapped.lines().size());
        try {
            for (int i = 0; i < wrapped.lines().size(); i++) {
                String lineText = wrapped.lines().get(i);
                ShapedLine shaped = ComplexScriptShaper.shapeLine(lineText, fontNames, baseRtl);
                List<DrawShapedRun> drawRuns = new ArrayList<>(shaped.runs().size());
                for (ShapedRun run : shaped.runs()) {
                    drawRuns.add(new DrawShapedRun(fonts.shapedFont(run.fontName()), run.glyphs()));
                }
                float width = shaped.widthEm() * chosenSize;
                float x =
                        switch (alignment) {
                            case LEFT -> block.x0;
                            case CENTER -> block.x0 + (block.width() - width) / 2f;
                            case RIGHT -> block.x1 - width;
                        };
                float baseline = firstBaseline - i * lineHeight;
                lines.add(
                        new PlannedLine(
                                x,
                                baseline,
                                List.of(),
                                lineText,
                                List.copyOf(drawRuns),
                                shaped.widthEm()));
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
        return new TextPlan(block, chosenSize, List.copyOf(lines));
    }

    private static boolean fitsShaped(
            Wrapped wrapped,
            float fontSize,
            float maxWidth,
            float maxHeight,
            float originalLineHeight,
            float originalSize) {
        if (wrapped.lines().isEmpty()) {
            return false;
        }
        float width = wrapped.maxUnits() * fontSize / 1000f;
        if (width > maxWidth + FIT_TOLERANCE) {
            return false;
        }
        if (wrapped.lines().size() == 1) {
            return fontSize <= Math.max(maxHeight, originalSize) + FIT_TOLERANCE;
        }
        float lineHeight =
                Math.max(originalLineHeight * (fontSize / originalSize), fontSize * 1.18f);
        float totalHeight = fontSize + (wrapped.lines().size() - 1) * lineHeight;
        return totalHeight <= maxHeight + FIT_TOLERANCE;
    }

    private static List<Token> shapedTokens(
            String text, List<String> fonts, boolean baseRtl, String targetLanguage) {
        List<String> breakPieces = ComplexScriptShaper.tokenizeForLineBreak(text, targetLanguage);
        List<Token> tokens = new ArrayList<>();
        if (!breakPieces.isEmpty()) {
            for (String piece : breakPieces) {
                if (piece.isBlank()) {
                    if (!tokens.isEmpty() && !tokens.get(tokens.size() - 1).space) {
                        tokens.add(new Token(" ", true, 0f));
                    }
                } else {
                    float units = ComplexScriptShaper.measureEm(piece, fonts, baseRtl) * 1000f;
                    tokens.add(new Token(piece, false, units));
                }
            }
            return tokens;
        }
        StringBuilder word = new StringBuilder();
        boolean sawSpace = false;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) {
                if (!word.isEmpty()) {
                    String value = word.toString();
                    word.setLength(0);
                    tokens.add(
                            new Token(
                                    value,
                                    false,
                                    ComplexScriptShaper.measureEm(value, fonts, baseRtl) * 1000f));
                }
                if (!tokens.isEmpty() && !sawSpace && !tokens.get(tokens.size() - 1).space) {
                    tokens.add(new Token(" ", true, 0f));
                    sawSpace = true;
                }
                continue;
            }
            word.appendCodePoint(cp);
            sawSpace = false;
        }
        if (!word.isEmpty()) {
            String value = word.toString();
            tokens.add(
                    new Token(
                            value,
                            false,
                            ComplexScriptShaper.measureEm(value, fonts, baseRtl) * 1000f));
        }
        return tokens;
    }

    private static Wrapped wrapShaped(
            List<Token> tokens,
            List<String> fonts,
            boolean baseRtl,
            float fontSize,
            float maxWidth,
            float spaceUnits) {
        float maxUnits = maxWidth * 1000f / fontSize;
        List<String> lines = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        float currentUnits = 0f;
        float maxLineUnits = 0f;
        boolean pendingSpace = false;
        for (Token token : tokens) {
            if (token.space) {
                if (!current.isEmpty()) {
                    pendingSpace = true;
                }
                continue;
            }
            float joinSpace = pendingSpace ? spaceUnits : 0f;
            if (!current.isEmpty() && currentUnits + joinSpace + token.units <= maxUnits) {
                if (pendingSpace) {
                    current.append(' ');
                    currentUnits += spaceUnits;
                }
                current.append(token.text);
                currentUnits += token.units;
                maxLineUnits = Math.max(maxLineUnits, currentUnits);
                pendingSpace = false;
                continue;
            }
            if (!current.isEmpty()) {
                lines.add(current.toString());
                maxLineUnits = Math.max(maxLineUnits, currentUnits);
                current.setLength(0);
                currentUnits = 0f;
                pendingSpace = false;
            }
            if (token.units <= maxUnits) {
                current.append(token.text);
                currentUnits = token.units;
                maxLineUnits = Math.max(maxLineUnits, currentUnits);
                continue;
            }
            for (String cluster : ComplexScriptShaper.breakGraphemes(token.text)) {
                float units = ComplexScriptShaper.measureEm(cluster, fonts, baseRtl) * 1000f;
                if (!current.isEmpty() && currentUnits + units > maxUnits) {
                    lines.add(current.toString());
                    maxLineUnits = Math.max(maxLineUnits, currentUnits);
                    current.setLength(0);
                    currentUnits = 0f;
                }
                current.append(cluster);
                currentUnits += units;
                maxLineUnits = Math.max(maxLineUnits, currentUnits);
            }
        }
        if (!current.isEmpty()) {
            lines.add(current.toString());
            maxLineUnits = Math.max(maxLineUnits, currentUnits);
        }
        return new Wrapped(List.copyOf(lines), maxLineUnits);
    }

    private static String expandUnsupported(String text, Chain chain) {
        StringBuilder builder = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (chain.supports(cp)) {
                builder.appendCodePoint(cp);
                continue;
            }
            String expanded =
                    Normalizer.normalize(new String(Character.toChars(cp)), Normalizer.Form.NFKC);
            if (expanded.isEmpty()) {
                return null;
            }
            for (int j = 0; j < expanded.length(); ) {
                int expandedCp = expanded.codePointAt(j);
                if (!chain.supports(expandedCp)) {
                    return null;
                }
                j += Character.charCount(expandedCp);
            }
            builder.append(expanded);
        }
        return builder.toString();
    }

    private static List<TextRun> runs(String line, Chain chain) {
        List<TextRun> runs = new ArrayList<>();
        PDFont currentFont = null;
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < line.length(); ) {
            int cp = line.codePointAt(i);
            Face face = chain.faceFor(cp);
            if (face == null) {
                i += Character.charCount(cp);
                continue;
            }
            if (currentFont != null && currentFont != face.font()) {
                runs.add(new TextRun(currentFont, builder.toString()));
                builder.setLength(0);
            }
            currentFont = face.font();
            builder.appendCodePoint(cp);
            i += Character.charCount(cp);
        }
        if (currentFont != null && !builder.isEmpty()) {
            runs.add(new TextRun(currentFont, builder.toString()));
        }
        return runs;
    }

    private static boolean fits(
            Wrapped wrapped,
            Chain chain,
            float fontSize,
            float maxWidth,
            float maxHeight,
            float originalLineHeight,
            float originalSize) {
        if (wrapped.lines().isEmpty()) {
            return false;
        }
        float width = wrapped.maxUnits() * fontSize / 1000f;
        if (width > maxWidth + FIT_TOLERANCE) {
            return false;
        }
        if (wrapped.lines().size() == 1) {
            return fontSize <= Math.max(maxHeight, originalSize) + FIT_TOLERANCE;
        }
        Face metrics = chain.primary();
        float lineHeight =
                Math.max(originalLineHeight * (fontSize / originalSize), fontSize * 1.18f);
        float totalHeight =
                (metrics.ascent() - metrics.descent()) * fontSize
                        + (wrapped.lines().size() - 1) * lineHeight;
        return totalHeight <= maxHeight + FIT_TOLERANCE;
    }

    private static float firstBaseline(TextBlock block) {
        if (block.lines != null && !block.lines.isEmpty()) {
            for (TextLine line : block.lines) {
                if (line.glyphs != null && !line.glyphs.isEmpty()) {
                    double sum = 0;
                    for (Glyph glyph : line.glyphs) {
                        sum += glyph.originY();
                    }
                    return (float) (sum / line.glyphs.size());
                }
            }
        }
        return block.y1 - (block.fontSize > 0 ? block.fontSize * 0.8f : 9.6f);
    }

    private static float originalLineHeight(TextBlock block, float originalSize) {
        if (block.lines != null && block.lines.size() > 1) {
            float previous = Float.NaN;
            double sum = 0;
            int count = 0;
            for (TextLine line : block.lines) {
                if (line.glyphs == null || line.glyphs.isEmpty()) {
                    continue;
                }
                double baselineSum = 0;
                for (Glyph glyph : line.glyphs) {
                    baselineSum += glyph.originY();
                }
                float baseline = (float) (baselineSum / line.glyphs.size());
                if (!Float.isNaN(previous)) {
                    float step = previous - baseline;
                    if (step > 0.1f) {
                        sum += step;
                        count++;
                    }
                }
                previous = baseline;
            }
            if (count > 0) {
                return (float) (sum / count);
            }
        }
        return originalSize * LINE_HEIGHT_FACTOR;
    }

    private static Wrapped wrap(List<Token> tokens, Chain chain, float fontSize, float maxWidth) {
        float maxUnits = maxWidth * 1000f / fontSize;
        return wrapUnits(tokens, chain, maxUnits);
    }

    private static Wrapped wrapUnits(List<Token> tokens, Chain chain, float maxUnits) {
        List<String> lines = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        float currentUnits = 0f;
        float maxLineUnits = 0f;
        boolean pendingSpace = false;
        float spaceUnits = chain.widthUnits(" ");
        if (Float.isNaN(spaceUnits)) {
            spaceUnits = 0f;
        }
        for (Token token : tokens) {
            if (token.space) {
                if (!current.isEmpty()) {
                    pendingSpace = true;
                }
                continue;
            }
            if (!current.isEmpty()
                    && currentUnits + (pendingSpace ? spaceUnits : 0f) + token.units <= maxUnits) {
                if (pendingSpace) {
                    current.append(' ');
                    currentUnits += spaceUnits;
                }
                current.append(token.text);
                currentUnits += token.units;
                maxLineUnits = Math.max(maxLineUnits, currentUnits);
                pendingSpace = false;
                continue;
            }
            if (!current.isEmpty()) {
                lines.add(current.toString());
                maxLineUnits = Math.max(maxLineUnits, currentUnits);
                current.setLength(0);
                currentUnits = 0f;
                pendingSpace = false;
            }
            if (token.units <= maxUnits) {
                current.append(token.text);
                currentUnits = token.units;
                maxLineUnits = Math.max(maxLineUnits, currentUnits);
                continue;
            }
            for (int i = 0; i < token.text.length(); ) {
                int cp = token.text.codePointAt(i);
                String piece = new String(Character.toChars(cp));
                float units = chain.widthUnits(piece);
                if (Float.isNaN(units)) {
                    units = 0f;
                }
                if (!current.isEmpty() && currentUnits + units > maxUnits) {
                    lines.add(current.toString());
                    maxLineUnits = Math.max(maxLineUnits, currentUnits);
                    current.setLength(0);
                    currentUnits = 0f;
                }
                current.append(piece);
                currentUnits += units;
                maxLineUnits = Math.max(maxLineUnits, currentUnits);
                i += Character.charCount(cp);
            }
        }
        if (!current.isEmpty()) {
            lines.add(current.toString());
            maxLineUnits = Math.max(maxLineUnits, currentUnits);
        }
        return new Wrapped(List.copyOf(lines), maxLineUnits);
    }

    private static List<Token> tokens(String text, Chain chain) {
        List<Token> tokens = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        boolean sawSpace = false;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (Character.isWhitespace(cp)) {
                if (!word.isEmpty()) {
                    addWord(tokens, word, chain);
                }
                if (!tokens.isEmpty()
                        && !sawSpace
                        && tokens.get(tokens.size() - 1).space == false) {
                    tokens.add(new Token(" ", true, 0f));
                    sawSpace = true;
                }
                i += Character.charCount(cp);
                continue;
            }
            if (isCjk(cp)) {
                if (!word.isEmpty()) {
                    addWord(tokens, word, chain);
                }
                String single = new String(Character.toChars(cp));
                tokens.add(new Token(single, false, chain.widthUnits(single)));
                sawSpace = false;
            } else {
                word.appendCodePoint(cp);
                sawSpace = false;
            }
            i += Character.charCount(cp);
        }
        if (!word.isEmpty()) {
            addWord(tokens, word, chain);
        }
        return tokens;
    }

    private static void addWord(List<Token> tokens, StringBuilder word, Chain chain) {
        String value = word.toString();
        word.setLength(0);
        tokens.add(new Token(value, false, chain.widthUnits(value)));
    }

    private static String normalize(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder(value.length());
        boolean lastSpace = false;
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0 || cp == '\uFEFF' || cp == '\u200B') {
                continue;
            }
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                if (!builder.isEmpty() && !lastSpace) {
                    builder.append(' ');
                    lastSpace = true;
                }
                continue;
            }
            builder.appendCodePoint(cp);
            lastSpace = false;
        }
        while (!builder.isEmpty() && builder.charAt(builder.length() - 1) == ' ') {
            builder.setLength(builder.length() - 1);
        }
        return builder.toString();
    }
}
