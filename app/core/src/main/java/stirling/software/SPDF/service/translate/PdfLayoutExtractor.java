package stirling.software.SPDF.service.translate;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageTree;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDFontDescriptor;
import org.apache.pdfbox.pdmodel.font.PDSimpleFont;
import org.apache.pdfbox.pdmodel.font.PDType3Font;
import org.apache.pdfbox.pdmodel.graphics.color.PDColor;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDTransparencyGroup;
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.util.Matrix;
import org.apache.pdfbox.util.Vector;

import stirling.software.SPDF.service.translate.PdfLayout.Glyph;
import stirling.software.SPDF.service.translate.PdfLayout.PageGlyphs;
import stirling.software.SPDF.service.translate.PdfLayout.ShowOp;
import stirling.software.SPDF.service.translate.PdfLayout.StreamScope;

/**
 * Collects every show-text operator and its glyph geometry for the selected pages, including text
 * inside nested Form XObjects and transparency groups (up to {@code MAX_FORM_DEPTH}). Operators are
 * recorded per stream scope in content-stream order so {@link PdfContentRewriter} can clone and
 * rewrite only the scopes whose operators belong to translated blocks.
 */
final class PdfLayoutExtractor {

    private static final String SHOW_TEXT = "Tj";
    private static final String SHOW_TEXT_ADJUSTED = "TJ";
    private static final String SHOW_TEXT_LINE = "'";
    private static final String SHOW_TEXT_LINE_AND_SPACE = "\"";
    private static final int MAX_FORM_DEPTH = 6;

    private PdfLayoutExtractor() {}

    static Map<Integer, PageGlyphs> extract(PDDocument document, Set<Integer> pages)
            throws IOException {
        if (pages.isEmpty()) {
            return Map.of();
        }
        Set<Integer> textPages = new java.util.HashSet<>();
        int pageIndex = 0;
        for (PDPage page : document.getPages()) {
            if (pages.contains(pageIndex) && page.hasContents() && mayContainTextOperator(page)) {
                textPages.add(pageIndex);
            }
            pageIndex++;
        }
        if (textPages.isEmpty()) {
            return Map.of();
        }
        PageGlyphStripper stripper = new PageGlyphStripper(textPages);
        stripper.setStartPage(1);
        stripper.setEndPage(Integer.MAX_VALUE);
        stripper.getText(document);
        return stripper.collected();
    }

    private static boolean mayContainTextOperator(PDPage page) {
        try {
            var streams = page.getContentStreams();
            byte[] buffer = new byte[8192];
            while (streams.hasNext()) {
                try (InputStream in = streams.next().createInputStream()) {
                    if (in == null) {
                        continue;
                    }
                    int previous = -1;
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        for (int i = 0; i < read; i++) {
                            int b = buffer[i] & 0xFF;
                            if (b == '\'' || b == '"') {
                                return true;
                            }
                            if ((b == 'j' || b == 'J') && previous == 'T') {
                                return true;
                            }
                            if (b == 'o' && previous == 'D') {
                                return true;
                            }
                            previous = b;
                        }
                    }
                }
            }
            return false;
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    private static final class PageGlyphStripper extends PDFTextStripper {

        private final Set<Integer> selectedPages;
        private final Map<Integer, PageGlyphs> collected = new HashMap<>();
        private final Map<PDFont, FontMeta> fontMeta = new IdentityHashMap<>();
        private final Deque<ScopeState> scopeStack = new ArrayDeque<>();
        private final IdentityHashMap<COSStream, Boolean> activeForms = new IdentityHashMap<>();
        private PageGlyphs currentPage;
        private ShowOp currentOp;
        private int currentPageIndex = -1;
        private float rotationCos = 1f;
        private float rotationSin = 0f;

        private static final class ScopeState {
            final StreamScope scope;
            int operatorDepth;
            int doOrdinal;
            int pendingDoIndex = -1;

            ScopeState(StreamScope scope) {
                this.scope = scope;
            }
        }

        @FunctionalInterface
        private interface FormAction {
            void run() throws IOException;
        }

        PageGlyphStripper(Set<Integer> selectedPages) {
            this.selectedPages = selectedPages;
        }

        Map<Integer, PageGlyphs> collected() {
            return collected;
        }

        @Override
        protected void processPages(PDPageTree pages) throws IOException {
            int index = 0;
            for (PDPage page : pages) {
                if (selectedPages.contains(index) && page.hasContents()) {
                    currentPageIndex = index;
                    super.processPage(page);
                }
                index++;
            }
        }

        @Override
        protected void startPage(PDPage page) {
            int rotation = page.getRotation() % 360;
            if (rotation < 0) {
                rotation += 360;
            }
            int snapped = Math.round(rotation / 90f) * 90 % 360;
            double theta = Math.toRadians(snapped);
            rotationCos = (float) Math.cos(theta);
            rotationSin = (float) Math.sin(theta);
            fontMeta.clear();
            scopeStack.clear();
            activeForms.clear();
            currentPage = new PageGlyphs(currentPageIndex, snapped);
            scopeStack.push(new ScopeState(currentPage.rootScope));
        }

        @Override
        protected void endPage(PDPage page) {
            if (currentPage != null && currentPage.pageIndex >= 0) {
                collected.put(currentPage.pageIndex, currentPage);
            }
            scopeStack.clear();
            activeForms.clear();
            currentPage = null;
        }

        @Override
        public void showForm(PDFormXObject form) throws IOException {
            enterForm(form, () -> super.showForm(form));
        }

        @Override
        public void showTransparencyGroup(PDTransparencyGroup form) throws IOException {
            enterForm(form, () -> super.showTransparencyGroup(form));
        }

        private void enterForm(PDFormXObject form, FormAction action) throws IOException {
            if (form == null || currentPage == null || scopeStack.isEmpty()) {
                return;
            }
            if (scopeStack.size() - 1 >= MAX_FORM_DEPTH) {
                return;
            }
            COSStream stream = form.getCOSObject();
            if (activeForms.containsKey(stream)) {
                return;
            }
            ScopeState parent = scopeStack.peek();
            int doIndex = parent.pendingDoIndex;
            if (doIndex < 0) {
                return;
            }
            StreamScope child = new StreamScope(form);
            parent.scope.childrenByDoIndex.put(doIndex, child);
            activeForms.put(stream, Boolean.TRUE);
            scopeStack.push(new ScopeState(child));
            ShowOp savedOp = currentOp;
            currentOp = null;
            try {
                action.run();
            } finally {
                currentOp = savedOp;
                scopeStack.pop();
                activeForms.remove(stream);
            }
        }

        @Override
        protected void processOperator(Operator operator, List<COSBase> operands)
                throws IOException {
            ScopeState state = scopeStack.peek();
            boolean topLevel = state != null && state.operatorDepth == 0;
            if (state != null) {
                state.operatorDepth++;
            }
            try {
                if (topLevel && currentPage != null) {
                    String name = operator.getName();
                    if ("Do".equals(name)) {
                        int previousPending = state.pendingDoIndex;
                        state.pendingDoIndex = state.doOrdinal++;
                        try {
                            super.processOperator(operator, operands);
                        } finally {
                            state.pendingDoIndex = previousPending;
                        }
                        return;
                    }
                    if (isShowTextOperator(name)) {
                        ShowOp op = new ShowOp(state.scope.showOps.size(), name);
                        var textState = getGraphicsState().getTextState();
                        if (textState != null) {
                            op.fontSize = textState.getFontSize();
                            op.horizontalScaling = textState.getHorizontalScaling() / 100f;
                            PDFont currentFont = textState.getFont();
                            op.vertical = currentFont != null && currentFont.isVertical();
                            op.color = colorOf(textState.getRenderingMode());
                        }
                        state.scope.showOps.add(op);
                        currentPage.showOps.add(op);
                        currentOp = op;
                        try {
                            super.processOperator(operator, operands);
                        } finally {
                            currentOp = null;
                        }
                        return;
                    }
                }
                super.processOperator(operator, operands);
            } finally {
                if (state != null) {
                    state.operatorDepth--;
                }
            }
        }

        private static boolean isShowTextOperator(String name) {
            return SHOW_TEXT.equals(name)
                    || SHOW_TEXT_ADJUSTED.equals(name)
                    || SHOW_TEXT_LINE.equals(name)
                    || SHOW_TEXT_LINE_AND_SPACE.equals(name);
        }

        @Override
        protected void applyTextAdjustment(float tx, float ty) {
            if (currentOp != null) {
                currentOp.advanceX += tx;
                currentOp.advanceY += ty;
            }
            super.applyTextAdjustment(tx, ty);
        }

        @Override
        protected void showGlyph(
                Matrix textRenderingMatrix, PDFont font, int code, Vector displacement)
                throws IOException {
            if (currentOp == null || currentPage == null) {
                return;
            }
            ShowOp op = currentOp;
            if (font != null) {
                var textState = getGraphicsState().getTextState();
                float fontSize = textState.getFontSize();
                float horizontalScaling = textState.getHorizontalScaling() / 100f;
                recordGlyphBounds(
                        op, textRenderingMatrix, displacement, fontSize, horizontalScaling);
                float wordSpacing =
                        font instanceof PDSimpleFont && code == 32
                                ? textState.getWordSpacing()
                                : 0f;
                if (font.isVertical()) {
                    op.advanceX += 0f;
                    op.advanceY +=
                            displacement.getY() * fontSize
                                    + textState.getCharacterSpacing()
                                    + wordSpacing;
                } else {
                    op.advanceX +=
                            (displacement.getX() * fontSize
                                            + textState.getCharacterSpacing()
                                            + wordSpacing)
                                    * horizontalScaling;
                    op.advanceY += 0f;
                }
            }
            if (font == null || font.isVertical() || font instanceof PDType3Font) {
                op.hasSkippedGlyph = true;
                return;
            }
            FontMeta meta = fontMeta.get(font);
            if (meta == null) {
                meta = new FontMeta(font);
                fontMeta.put(font, meta);
            }
            if (meta.customEncodedSymbol) {
                // Pi/symbol/dingbat fonts without ToUnicode map raw byte codes (e.g. '#' -> © in
                // AdvPi3) onto arbitrary glyphs; leave them untouched rather than emitting ASCII.
                op.hasSkippedGlyph = true;
                return;
            }
            String text;
            try {
                text = font.toUnicode(code);
            } catch (RuntimeException e) {
                text = null;
            }
            if (text == null || text.isEmpty()) {
                // Many legacy simple fonts omit ToUnicode; ASCII bytes have the same meaning in
                // WinAnsi/MacRoman/Standard encodings, while other codes are left untouched.
                if (font instanceof PDSimpleFont && code >= 32 && code <= 126) {
                    text = String.valueOf((char) code);
                } else {
                    op.hasSkippedGlyph = true;
                    return;
                }
            }
            if (isBlank(text)) {
                return;
            }
            if (hasUnsupportedCodePoint(text)) {
                op.hasSkippedGlyph = true;
                return;
            }

            RenderingMode mode = getGraphicsState().getTextState().getRenderingMode();
            if (mode.isClip()
                    || mode == RenderingMode.NEITHER
                    || (!mode.isFill() && !mode.isStroke())) {
                op.hasSkippedGlyph = true;
                return;
            }

            float a = textRenderingMatrix.getValue(0, 0);
            float b = textRenderingMatrix.getValue(0, 1);
            float c = textRenderingMatrix.getValue(1, 0);
            float d = textRenderingMatrix.getValue(1, 1);
            float originX0 = textRenderingMatrix.getValue(2, 0);
            float originY0 = textRenderingMatrix.getValue(2, 1);
            float dirX = a;
            float dirY = b;
            float upX = c;
            float upY = d;
            float fontSize = (float) Math.hypot(dirX, dirY);
            if (!(fontSize > 0.5f)
                    || fontSize > 500f
                    || Float.isNaN(fontSize)
                    || Float.isInfinite(fontSize)) {
                op.hasSkippedGlyph = true;
                return;
            }
            // Text must be upright in the displayed (page-rotation) orientation; normalize each
            // axis independently so condensed/expanded text (Tz != 100%) and subscripts pass.
            float upSize = (float) Math.hypot(upX, upY);
            if (!(upSize > 0.5f)
                    || upSize > 500f
                    || Float.isNaN(upSize)
                    || Float.isInfinite(upSize)) {
                op.hasSkippedGlyph = true;
                return;
            }
            float dirDot = (dirX * rotationCos + dirY * rotationSin) / fontSize;
            float upDot = (upX * -rotationSin + upY * rotationCos) / upSize;
            if (dirDot < 0.995f || upDot < 0.995f) {
                op.hasSkippedGlyph = true;
                return;
            }

            float displacementX = displacement.getX();
            float displacementY = displacement.getY();
            float advanceX = a * displacementX + c * displacementY;
            float advanceY = b * displacementX + d * displacementY;
            float width = advanceX * rotationCos + advanceY * rotationSin;
            if (Float.isNaN(width) || Float.isNaN(advanceY) || width < -0.5f) {
                op.hasSkippedGlyph = true;
                return;
            }
            width = Math.max(0f, width);

            float originX = originX0 * rotationCos + originY0 * rotationSin;
            float originY = originX0 * -rotationSin + originY0 * rotationCos;
            float x0 = originX;
            float x1 = originX + width;
            float y0 = originY + DESCENT_EM * fontSize;
            float y1 = originY + ASCENT_EM * fontSize;
            if (y0 > y1) {
                float swap = y0;
                y0 = y1;
                y1 = swap;
            }

            Glyph glyph =
                    new Glyph(
                            text,
                            x0,
                            y0,
                            x1,
                            y1,
                            originX,
                            originY,
                            width,
                            fontSize,
                            meta.name,
                            op.color,
                            meta.bold,
                            meta.italic,
                            meta.flags,
                            true,
                            op);
            op.glyphs.add(glyph);
            currentPage.glyphs.add(glyph);
        }

        private void recordGlyphBounds(
                ShowOp op,
                Matrix textRenderingMatrix,
                Vector displacement,
                float textStateFontSize,
                float horizontalScaling) {
            float a = textRenderingMatrix.getValue(0, 0);
            float b = textRenderingMatrix.getValue(0, 1);
            float c = textRenderingMatrix.getValue(1, 0);
            float d = textRenderingMatrix.getValue(1, 1);
            float originX0 = textRenderingMatrix.getValue(2, 0);
            float originY0 = textRenderingMatrix.getValue(2, 1);
            float fontSize = (float) Math.hypot(a, b);
            if (!(fontSize > 0.5f)
                    || fontSize > 500f
                    || Float.isNaN(fontSize)
                    || Float.isInfinite(fontSize)) {
                return;
            }
            float dispX = displacement.getX();
            float dispY = displacement.getY();
            // applyTextAdjustment already recorded the advance; displacement covers the glyph box.
            float advanceX = a * dispX + c * dispY;
            float advanceY = b * dispX + d * dispY;
            float width = advanceX * rotationCos + advanceY * rotationSin;
            if (Float.isNaN(width) || width < 0f) {
                width = Math.abs(width);
                if (Float.isNaN(width)) {
                    return;
                }
            }
            float originX = originX0 * rotationCos + originY0 * rotationSin;
            float originY = originX0 * -rotationSin + originY0 * rotationCos;
            float x0 = originX;
            float x1 = originX + Math.max(width, 0.5f);
            float y0 = originY + DESCENT_EM * fontSize;
            float y1 = originY + ASCENT_EM * fontSize;
            if (y0 > y1) {
                float swap = y0;
                y0 = y1;
                y1 = swap;
            }
            op.includeBounds(Math.min(x0, x1), y0, Math.max(x0, x1), y1);
        }

        private int colorOf(RenderingMode mode) {
            try {
                PDColor color =
                        mode.isFill()
                                ? getGraphicsState().getNonStrokingColor()
                                : getGraphicsState().getStrokingColor();
                if (color == null || color.isPattern()) {
                    return 0;
                }
                return color.toRGB() & 0xFFFFFF;
            } catch (IOException | RuntimeException e) {
                return 0;
            }
        }
    }

    private static final class FontMeta {
        final String name;
        final boolean bold;
        final boolean italic;
        final int flags;
        final boolean customEncodedSymbol;

        FontMeta(PDFont font) {
            this.name = font.getName() == null ? "" : font.getName();
            PDFontDescriptor descriptor = font.getFontDescriptor();
            this.flags = descriptor == null ? 0 : descriptor.getFlags();
            this.bold = isBold(font, name);
            this.italic = isItalic(font, name);
            boolean hasToUnicode = font.getCOSObject().containsKey(COSName.TO_UNICODE);
            boolean symbolicSimple =
                    font instanceof PDSimpleFont
                            && descriptor != null
                            && descriptor.isSymbolic()
                            && !hasToUnicode;
            this.customEncodedSymbol =
                    FormulaDetector.isProtectedFont(name)
                            || (FormulaDetector.isMathFont(name) && !hasToUnicode)
                            || symbolicSimple;
        }
    }

    // Canonical text metrics in em units for layout boxes. Font descriptors in the wild are
    // frequently wrong (some TeX fonts declare ascent 0.44 em), so layout uses one consistent
    // box height and the same metrics drive fitting when translated text is typeset.
    private static final float ASCENT_EM = 0.8f;
    private static final float DESCENT_EM = -0.2f;

    private static boolean isBold(PDFont font, String fontName) {
        PDFontDescriptor descriptor = font.getFontDescriptor();
        if (descriptor != null
                && (descriptor.isForceBold() || descriptor.getFontWeight() >= 600f)) {
            return true;
        }
        String lower = fontName.toLowerCase(Locale.ROOT);
        return lower.contains("bold")
                || lower.contains("black")
                || lower.contains("heavy")
                || lower.contains("semibold")
                || lower.contains("demi")
                || lower.contains("cmbx")
                || lower.contains("lmbx")
                || lower.matches(".*(?:^|[+\\-_ ,])(?:b|bd|bk|sb)$");
    }

    private static boolean isItalic(PDFont font, String fontName) {
        PDFontDescriptor descriptor = font.getFontDescriptor();
        if (descriptor != null
                && (descriptor.isItalic()
                        || (descriptor.getFlags() & 64) != 0
                        || Math.abs(descriptor.getItalicAngle()) > 0.01f)) {
            return true;
        }
        String lower = fontName.toLowerCase(Locale.ROOT);
        return lower.contains("italic")
                || lower.contains("oblique")
                || lower.contains("slanted")
                || lower.contains("cmti")
                || lower.contains("cmsl")
                || lower.contains("lmti")
                || lower.contains("lmsl")
                || lower.matches(".*(?:^|[+\\-_ ,])(?:i|it|ital|ob|obl|obi|sl)$");
    }

    private static boolean isBlank(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (!Character.isWhitespace(cp)) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    private static boolean hasUnsupportedCodePoint(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (cp == 0
                    || (cp < 0x20 && cp != '\t')
                    || (cp >= 0xE000 && cp <= 0xF8FF)
                    || (cp >= 0xF0000 && cp <= 0xFFFFD)
                    || (cp >= 0x100000 && cp <= 0x10FFFD)) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }
}
