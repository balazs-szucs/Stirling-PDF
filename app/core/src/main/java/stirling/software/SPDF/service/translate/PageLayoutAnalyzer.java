package stirling.software.SPDF.service.translate;

import static stirling.software.SPDF.service.translate.PdfTranslationService.isCjk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import stirling.software.SPDF.service.translate.PdfLayout.Alignment;
import stirling.software.SPDF.service.translate.PdfLayout.Glyph;
import stirling.software.SPDF.service.translate.PdfLayout.PageGlyphs;
import stirling.software.SPDF.service.translate.PdfLayout.PageLayout;
import stirling.software.SPDF.service.translate.PdfLayout.ShowOp;
import stirling.software.SPDF.service.translate.PdfLayout.TextBlock;
import stirling.software.SPDF.service.translate.PdfLayout.TextLine;

/** Groups extracted glyphs into lines and lines into paragraph blocks, rejecting formulas. */
final class PageLayoutAnalyzer {

    private static final float LINE_BASELINE_TOLERANCE = 0.35f;
    private static final float SAME_LINE_MAX_GAP_FACTOR = 1.0f;
    private static final float LINE_SPACE_GAP_FACTOR = 0.18f;
    private static final float PARAGRAPH_MAX_GAP_FACTOR = 0.9f;
    private static final float FONT_SIZE_RATIO = 1.04f;
    private static final float HORIZONTAL_OVERLAP = 0.35f;
    private static final Pattern LIST_ITEM =
            Pattern.compile("^([•●▪◦‣·*\\-]|\\d+[.)]|[A-Za-z][.)])\\s+.*");

    private PageLayoutAnalyzer() {}

    static PageLayout analyze(
            PageGlyphs data, float pageWidth, float pageHeight, boolean preserveFormulas) {
        Map<String, FontTraits> fontTraits = new HashMap<>();
        List<float[]> blockedBoxes = new ArrayList<>();
        List<TextLine> lines = buildLines(data.glyphs, preserveFormulas, fontTraits, blockedBoxes);
        List<ShowOp> skippedOps = new ArrayList<>();
        for (ShowOp op : data.showOps) {
            if (op.hasSkippedGlyph && op.hasBounds()) {
                skippedOps.add(op);
                blockedBoxes.add(new float[] {op.boundX0, op.boundY0, op.boundX1, op.boundY1});
            }
        }
        List<MutableBlock> blocks = groupBlocks(lines, blockedBoxes);
        List<TextBlock> eligibleBlocks = new ArrayList<>();
        for (MutableBlock block : blocks) {
            if (crossesSkippedOp(block, skippedOps)) {
                continue;
            }
            TextBlock textBlock = toTextBlock(data.pageIndex, data.rotationDegrees, block);
            if (textBlock != null) {
                eligibleBlocks.add(textBlock);
            }
        }
        return new PageLayout(
                data.pageIndex,
                pageWidth,
                pageHeight,
                List.copyOf(eligibleBlocks),
                data.showOps,
                data.rootScope);
    }

    private static List<TextLine> buildLines(
            List<Glyph> allGlyphs,
            boolean preserveFormulas,
            Map<String, FontTraits> fontTraits,
            List<float[]> blockedBoxes) {
        List<Glyph> glyphs = new ArrayList<>();
        for (Glyph glyph : allGlyphs) {
            if (glyph.upright()) {
                glyphs.add(glyph);
            }
        }
        glyphs.sort(
                Comparator.comparingDouble(Glyph::originY)
                        .reversed()
                        .thenComparingDouble(Glyph::originX));

        List<MutableLine> active = new ArrayList<>();
        List<MutableLine> lines = new ArrayList<>();
        for (Glyph glyph : glyphs) {
            MutableLine candidate = null;
            float bestScore = Float.MAX_VALUE;
            for (int i = active.size() - 1; i >= 0; i--) {
                MutableLine line = active.get(i);
                float maxFont = Math.max(glyph.fontSize(), line.fontSize());
                float baselineDiff = Math.abs(glyph.originY() - line.baselineY());
                if (baselineDiff > LINE_BASELINE_TOLERANCE * maxFont) {
                    continue;
                }
                float minFont = Math.min(glyph.fontSize(), line.fontSize());
                if (minFont <= 0 || maxFont / minFont > 1.8f) {
                    continue;
                }
                float gap = horizontalGap(glyph, line);
                if (gap > Math.max(2f, SAME_LINE_MAX_GAP_FACTOR * maxFont)) {
                    continue;
                }
                float score = baselineDiff + Math.max(0f, gap) * 0.05f;
                if (score < bestScore) {
                    bestScore = score;
                    candidate = line;
                }
            }
            if (candidate != null) {
                candidate.add(glyph);
            } else {
                MutableLine line = new MutableLine(glyph);
                active.add(line);
                lines.add(line);
            }
            active.removeIf(
                    line ->
                            line.baselineY() - glyph.originY()
                                    > 3f * Math.max(line.fontSize(), glyph.fontSize()));
        }

        mergeLineFragments(lines);
        List<TextLine> result = new ArrayList<>(lines.size());
        for (MutableLine line : lines) {
            TextLine textLine = toTextLine(line, preserveFormulas, fontTraits);
            if (textLine != null) {
                result.add(textLine);
            } else if (line.x1 > line.x0 && line.y1 > line.y0) {
                blockedBoxes.add(new float[] {line.x0, line.y0, line.x1, line.y1});
            }
        }
        result.sort(
                Comparator.comparingDouble((TextLine l) -> l.y1)
                        .reversed()
                        .thenComparingDouble(l -> l.x0));
        return result;
    }

    /**
     * Glyph runs from separate text operators can share one visual baseline while arriving in
     * slightly different y order. After greedy grouping they can end up as short left fragments
     * ("USA,", "and") beside the rest of the line; merge such fragments so a visual line produces
     * one TextLine/block instead of overlapping duplicate blocks.
     */
    private static void mergeLineFragments(List<MutableLine> lines) {
        boolean merged = true;
        while (merged) {
            merged = false;
            outer:
            for (int i = 0; i < lines.size(); i++) {
                MutableLine a = lines.get(i);
                for (int j = i + 1; j < lines.size(); j++) {
                    MutableLine b = lines.get(j);
                    float maxFont = Math.max(a.fontSize(), b.fontSize());
                    float minFont = Math.min(a.fontSize(), b.fontSize());
                    if (minFont <= 0 || maxFont / minFont > 1.8f) {
                        continue;
                    }
                    if (Math.abs(a.baselineY() - b.baselineY())
                            > LINE_BASELINE_TOLERANCE * maxFont) {
                        continue;
                    }
                    float gap;
                    if (b.x0 >= a.x1) {
                        gap = b.x0 - a.x1;
                    } else if (a.x0 >= b.x1) {
                        gap = a.x0 - b.x1;
                    } else {
                        gap = 0f;
                    }
                    if (gap > Math.max(2f, SAME_LINE_MAX_GAP_FACTOR * maxFont)) {
                        continue;
                    }
                    for (Glyph glyph : new ArrayList<>(b.glyphs)) {
                        a.add(glyph);
                    }
                    lines.remove(j);
                    merged = true;
                    break outer;
                }
            }
        }
    }

    private static float horizontalGap(Glyph glyph, MutableLine line) {
        if (glyph.x0() >= line.x1) {
            return glyph.x0() - line.x1;
        }
        if (glyph.x1() <= line.x0) {
            return line.x0 - glyph.x1();
        }
        return 0f;
    }

    private static TextLine toTextLine(
            MutableLine line, boolean preserveFormulas, Map<String, FontTraits> fontTraits) {
        List<Glyph> glyphs = new ArrayList<>(line.glyphs);
        glyphs.sort(Comparator.comparingDouble(Glyph::originX).thenComparingDouble(Glyph::originY));
        if (glyphs.isEmpty()) {
            return null;
        }

        StringBuilder text = new StringBuilder();
        Glyph previous = null;
        float x0 = Float.MAX_VALUE;
        float y0 = Float.MAX_VALUE;
        float x1 = -Float.MAX_VALUE;
        float y1 = -Float.MAX_VALUE;
        int mathFontGlyphs = 0;
        int hardMathSymbols = 0;
        int monospaceCount = 0;
        int protectedCount = 0;
        for (Glyph glyph : glyphs) {
            x0 = Math.min(x0, glyph.x0());
            y0 = Math.min(y0, glyph.y0());
            x1 = Math.max(x1, glyph.x1());
            y1 = Math.max(y1, glyph.y1());
            FontTraits traits = fontTraits.get(glyph.fontName());
            if (traits == null) {
                traits = new FontTraits(glyph.fontName());
                fontTraits.put(glyph.fontName(), traits);
            }
            if (traits.math && !FormulaDetector.isBulletGlyph(glyph.text())) {
                mathFontGlyphs++;
            }
            for (int i = 0; i < glyph.text().length(); ) {
                int cp = glyph.text().codePointAt(i);
                if (FormulaDetector.isHardMathSymbol(cp)) {
                    hardMathSymbols++;
                }
                i += Character.charCount(cp);
            }
            if (traits.monospace) {
                monospaceCount++;
            }
            if (traits.protectedFont) {
                protectedCount++;
            }

            boolean duplicate =
                    previous != null
                            && previous.text().equals(glyph.text())
                            && Math.abs(previous.originX() - glyph.originX())
                                    < 0.2f * Math.min(previous.fontSize(), glyph.fontSize())
                            && Math.abs(previous.originY() - glyph.originY())
                                    < 0.2f * Math.min(previous.fontSize(), glyph.fontSize());
            if (duplicate) {
                continue;
            }
            if (previous != null) {
                float gap = glyph.x0() - previous.x1();
                float fontSize = Math.max(previous.fontSize(), glyph.fontSize());
                float threshold = LINE_SPACE_GAP_FACTOR * fontSize;
                if (isCjk(lastCodePoint(previous.text())) || isCjk(glyph.text().codePointAt(0))) {
                    threshold = Math.max(threshold, 0.35f * fontSize);
                }
                if (gap > threshold
                        && !endsWithWhitespace(text)
                        && !startsWithWhitespace(glyph.text())) {
                    text.append(' ');
                }
            }
            text.append(glyph.text());
            previous = glyph;
        }
        String lineText = normalizeSpaces(text.toString());
        if (PdfTranslationService.hasRtl(lineText)) {
            List<stirling.software.officeconvert.extract.Glyph> officeGlyphs =
                    new ArrayList<>(glyphs.size());
            for (int i = 0; i < glyphs.size(); i++) {
                Glyph g = glyphs.get(i);
                officeGlyphs.add(
                        PdfTranslationService.officeGlyph(
                                g.text(),
                                g.x0(),
                                g.width(),
                                g.originY(),
                                g.fontSize(),
                                g.color(),
                                i,
                                g.bold(),
                                g.italic()));
            }
            String reordered = normalizeSpaces(PdfTranslationService.logicalLineText(officeGlyphs));
            if (!reordered.isBlank()) {
                lineText = reordered;
            }
        }
        if (lineText.isBlank()) {
            return null;
        }
        if (FormulaDetector.isNonLinguistic(lineText)) {
            return null;
        }
        if (monospaceCount * 2 > glyphs.size() || protectedCount > 0) {
            return null;
        }
        if (preserveFormulas
                && FormulaDetector.isFormulaLine(lineText, mathFontGlyphs, hardMathSymbols)) {
            return null;
        }

        float fontSize = median(glyphs.stream().mapToDouble(Glyph::fontSize).toArray());
        int color = modeColor(glyphs);
        String fontName = dominantFont(glyphs);
        boolean bold = glyphs.stream().filter(Glyph::bold).count() * 2 > glyphs.size();
        boolean italic = glyphs.stream().filter(Glyph::italic).count() * 2 > glyphs.size();
        int fontFlags = modeFlags(glyphs);
        List<ShowOp> showOps = PdfLayout.distinctOps(glyphs);
        return new TextLine(
                glyphs, lineText, x0, y0, x1, y1, fontSize, color, bold, italic, fontFlags,
                fontName, showOps);
    }

    private static List<MutableBlock> groupBlocks(
            List<TextLine> lines, List<float[]> blockedBoxes) {
        List<MutableBlock> blocks = new ArrayList<>();
        for (TextLine line : lines) {
            MutableBlock best = null;
            float bestGap = Float.MAX_VALUE;
            for (MutableBlock block : blocks) {
                TextLine last = block.lines.get(block.lines.size() - 1);
                float maxFont = Math.max(line.fontSize, last.fontSize);
                float minFont = Math.min(line.fontSize, last.fontSize);
                if (minFont <= 0 || maxFont / minFont > FONT_SIZE_RATIO) {
                    continue;
                }
                if (line.bold != last.bold || line.italic != last.italic) {
                    continue;
                }
                if (looksLikeSectionHeading(last.text)) {
                    continue;
                }
                float gap = last.y0 - line.y1;
                if (gap < -0.5f * maxFont) {
                    continue;
                }
                if (block.lines.size() == 1) {
                    if (gap > 2.0f * maxFont) {
                        continue;
                    }
                } else {
                    float prevPitch = block.lines.get(block.lines.size() - 2).y0 - last.y1;
                    float cap = Math.max(PARAGRAPH_MAX_GAP_FACTOR * maxFont, prevPitch * 1.35f);
                    if (gap > cap) {
                        continue;
                    }
                }
                float overlap = Math.min(line.x1, block.x1) - Math.max(line.x0, block.x0);
                float minWidth = Math.min(line.width(), block.x1 - block.x0);
                if (minWidth <= 0 || overlap < HORIZONTAL_OVERLAP * minWidth) {
                    continue;
                }
                if (startsListItem(line.text) && !block.lines.isEmpty()) {
                    continue;
                }
                if (hasBlockedLineBetween(last, line, blockedBoxes)) {
                    continue;
                }
                if (gap < bestGap) {
                    bestGap = gap;
                    best = block;
                }
            }
            if (best == null) {
                best = new MutableBlock();
                blocks.add(best);
            }
            best.add(line);
        }
        return blocks;
    }

    private static boolean hasBlockedLineBetween(
            TextLine upper, TextLine lower, List<float[]> blockedBoxes) {
        if (blockedBoxes.isEmpty()) {
            return false;
        }
        float left = Math.min(upper.x0, lower.x0);
        float right = Math.max(upper.x1, lower.x1);
        for (float[] box : blockedBoxes) {
            if (box[2] > left + 0.5f
                    && box[0] < right - 0.5f
                    && box[3] > lower.y1 + 0.5f
                    && box[1] < upper.y0 - 0.5f) {
                return true;
            }
        }
        return false;
    }

    static boolean looksLikeSectionHeading(String text) {
        if (text == null) {
            return false;
        }
        String value = text.trim();
        if (value.isEmpty() || value.length() > 64) {
            return false;
        }
        if (value.matches("^\\d+(?:\\.\\d+)*\\.?\\s+\\p{L}.*")
                || value.matches("^\\d+(?:[.,．]\\d+)*[、．]\\s*\\p{L}.*")
                || value.matches("^[一二三四五六七八九十百]+[、.．]\\s*\\p{L}.*")
                || value.matches("^[IVXLC]{1,5}\\.\\s+\\p{L}.*")) {
            return true;
        }
        if (value.length() <= 28 && value.matches("^[A-Z][A-Z\\s-]{3,}$")) {
            return true;
        }
        return false;
    }

    private static boolean crossesSkippedOp(MutableBlock block, List<ShowOp> skippedOps) {
        for (TextLine line : block.lines) {
            for (ShowOp op : skippedOps) {
                if (op.boundX1 <= line.x0 || op.boundX0 >= line.x1) {
                    continue;
                }
                if (op.boundY1 <= line.y0 || op.boundY0 >= line.y1) {
                    continue;
                }
                // Preserve blocks whose interior line overlaps a skipped math/unmapped operator so
                // surrounding prose does not silently splice across missing glyphs or equations.
                return true;
            }
        }
        return false;
    }

    private static boolean startsListItem(String text) {
        return LIST_ITEM.matcher(text).find();
    }

    private static TextBlock toTextBlock(int pageIndex, int rotationDegrees, MutableBlock block) {
        List<TextLine> lineList = block.lines;
        if (lineList.isEmpty()) {
            return null;
        }
        float fontSize = median(lineList.stream().mapToDouble(l -> l.fontSize).toArray());
        List<Glyph> allGlyphs = new ArrayList<>();
        for (TextLine line : lineList) {
            allGlyphs.addAll(line.glyphs);
        }
        int color = modeColor(allGlyphs);
        String fontName = dominantFont(allGlyphs);
        boolean bold = allGlyphs.stream().filter(Glyph::bold).count() * 2 > allGlyphs.size();
        boolean italic = allGlyphs.stream().filter(Glyph::italic).count() * 2 > allGlyphs.size();
        int fontFlags = modeFlags(allGlyphs);

        Set<ShowOp> ownedOps = new LinkedHashSet<>();
        Map<ShowOp, Integer> glyphCounts = new LinkedHashMap<>();
        for (TextLine line : lineList) {
            for (Glyph glyph : line.glyphs) {
                ownedOps.add(glyph.showOp());
                glyphCounts.merge(glyph.showOp(), 1, Integer::sum);
            }
        }
        for (ShowOp op : ownedOps) {
            if (op.hasSkippedGlyph || glyphCounts.getOrDefault(op, 0) != op.glyphs.size()) {
                return null;
            }
        }
        String text = joinLines(lineList);
        if (text.isBlank()) {
            return null;
        }
        Alignment alignment = alignmentOf(lineList, block);
        return new TextBlock(
                pageIndex,
                block.x0,
                block.y0,
                block.x1,
                block.y1,
                fontSize,
                color,
                bold,
                italic,
                fontFlags,
                fontName,
                rotationDegrees,
                alignment,
                text,
                List.copyOf(ownedOps),
                lineList);
    }

    private static String joinLines(List<TextLine> lines) {
        StringBuilder builder = new StringBuilder();
        for (TextLine line : lines) {
            String next = line.text;
            if (builder.isEmpty()) {
                builder.append(next);
                continue;
            }
            String current = builder.toString();
            if (current.endsWith("-") && current.length() > 1) {
                char beforeHyphen = current.charAt(current.length() - 2);
                char nextFirst = next.charAt(0);
                if (Character.isLetter(beforeHyphen) && Character.isLowerCase(nextFirst)) {
                    builder.setLength(builder.length() - 1);
                    builder.append(next);
                    continue;
                }
            }
            int last = current.codePointBefore(current.length());
            int first = next.codePointAt(0);
            if (isCjk(last) && isCjk(first)) {
                builder.append(next);
            } else {
                builder.append(' ').append(next);
            }
        }
        return normalizeSpaces(builder.toString());
    }

    private static Alignment alignmentOf(List<TextLine> lines, MutableBlock block) {
        if (lines.size() == 1) {
            return Alignment.LEFT;
        }
        float width = block.x1 - block.x0;
        if (width <= 0) {
            return Alignment.LEFT;
        }
        float center = (block.x0 + block.x1) / 2f;
        int left = 0;
        int right = 0;
        int centered = 0;
        for (TextLine line : lines) {
            if (Math.abs(line.x0 - block.x0) <= 2f) {
                left++;
            }
            if (Math.abs(line.x1 - block.x1) <= 2f) {
                right++;
            }
            if (Math.abs(line.centerX() - center) <= 2f && line.width() < 0.9f * width) {
                centered++;
            }
        }
        int total = lines.size();
        if (centered > left && centered > right && centered * 2 > total) {
            return Alignment.CENTER;
        }
        if (right > left && right * 2 > total) {
            return Alignment.RIGHT;
        }
        return Alignment.LEFT;
    }

    private static int modeFlags(List<Glyph> glyphs) {
        Map<Integer, Integer> counts = new HashMap<>();
        int best = 0;
        int bestCount = 0;
        for (Glyph glyph : glyphs) {
            int flags = glyph.fontFlags() & 3;
            int count = counts.merge(flags, 1, Integer::sum);
            if (count > bestCount) {
                bestCount = count;
                best = flags;
            }
        }
        return best;
    }

    private static int modeColor(List<Glyph> glyphs) {
        Map<Integer, Integer> counts = new HashMap<>();
        int best = 0;
        int bestCount = 0;
        for (Glyph glyph : glyphs) {
            int count = counts.merge(glyph.color(), 1, Integer::sum);
            if (count > bestCount) {
                bestCount = count;
                best = glyph.color();
            }
        }
        return best;
    }

    private static String dominantFont(List<Glyph> glyphs) {
        Map<String, Integer> counts = new HashMap<>();
        String best = "";
        int bestCount = 0;
        for (Glyph glyph : glyphs) {
            String name = glyph.fontName().isEmpty() ? "unknown" : glyph.fontName();
            int count = counts.merge(name, 1, Integer::sum);
            if (count > bestCount) {
                bestCount = count;
                best = name;
            }
        }
        return best;
    }

    private static float median(double[] values) {
        if (values.length == 0) {
            return 0f;
        }
        double[] copy = values.clone();
        java.util.Arrays.sort(copy);
        return (float) copy[copy.length / 2];
    }

    private static String normalizeSpaces(String value) {
        StringBuilder builder = new StringBuilder(value.length());
        boolean lastSpace = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean space = Character.isWhitespace(c) || c == '\u00A0' || c == '\u2007';
            if (space) {
                if (!lastSpace && !builder.isEmpty()) {
                    builder.append(' ');
                }
                lastSpace = true;
            } else {
                builder.append(c);
                lastSpace = false;
            }
        }
        while (!builder.isEmpty() && builder.charAt(builder.length() - 1) == ' ') {
            builder.setLength(builder.length() - 1);
        }
        return builder.toString();
    }

    private static boolean endsWithWhitespace(CharSequence value) {
        return !value.isEmpty() && Character.isWhitespace(value.charAt(value.length() - 1));
    }

    private static boolean startsWithWhitespace(String value) {
        return !value.isEmpty() && Character.isWhitespace(value.charAt(0));
    }

    private static int lastCodePoint(String value) {
        return value.codePointBefore(value.length());
    }

    private static final class FontTraits {
        final boolean math;
        final boolean monospace;
        final boolean protectedFont;

        FontTraits(String fontName) {
            this.math = FormulaDetector.isMathFont(fontName);
            this.monospace = FormulaDetector.isMonospaceFont(fontName);
            this.protectedFont = FormulaDetector.isProtectedFont(fontName);
        }
    }

    private static final class MutableLine {
        final List<Glyph> glyphs = new ArrayList<>();
        double baselineSum;
        float x0 = Float.MAX_VALUE;
        float y0 = Float.MAX_VALUE;
        float x1 = -Float.MAX_VALUE;
        float y1 = -Float.MAX_VALUE;
        float fontSizeSum;

        MutableLine(Glyph first) {
            add(first);
        }

        void add(Glyph glyph) {
            glyphs.add(glyph);
            baselineSum += glyph.originY();
            fontSizeSum += glyph.fontSize();
            x0 = Math.min(x0, glyph.x0());
            y0 = Math.min(y0, glyph.y0());
            x1 = Math.max(x1, glyph.x1());
            y1 = Math.max(y1, glyph.y1());
        }

        float baselineY() {
            return glyphs.isEmpty() ? 0f : (float) (baselineSum / glyphs.size());
        }

        float fontSize() {
            return glyphs.isEmpty() ? 0f : fontSizeSum / glyphs.size();
        }
    }

    private static final class MutableBlock {
        final List<TextLine> lines = new ArrayList<>();
        float x0 = Float.MAX_VALUE;
        float y0 = Float.MAX_VALUE;
        float x1 = -Float.MAX_VALUE;
        float y1 = -Float.MAX_VALUE;

        void add(TextLine line) {
            lines.add(line);
            x0 = Math.min(x0, line.x0);
            y0 = Math.min(y0, line.y0);
            x1 = Math.max(x1, line.x1);
            y1 = Math.max(y1, line.y1);
        }
    }
}
