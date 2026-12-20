package stirling.software.SPDF.service.translate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;

/** Layout data collected from one PDF page: glyphs, content-stream text operators, and blocks. */
final class PdfLayout {

    enum Alignment {
        LEFT,
        CENTER,
        RIGHT
    }

    /** A top-level text-showing operator in the page content stream. */
    static final class ShowOp {
        final int index;
        final String operator;
        final List<Glyph> glyphs = new ArrayList<>();

        /**
         * True when at least one visible (or unmappable) glyph of this operator was not captured as
         * drawable text. Such an operator can never be removed without losing content.
         */
        boolean hasSkippedGlyph;

        boolean removable;
        int color;
        float advanceX;
        float advanceY;
        float fontSize;
        float horizontalScaling = 1f;
        boolean vertical;
        float boundX0 = Float.MAX_VALUE;
        float boundY0 = Float.MAX_VALUE;
        float boundX1 = -Float.MAX_VALUE;
        float boundY1 = -Float.MAX_VALUE;

        void includeBounds(float x0, float y0, float x1, float y1) {
            boundX0 = Math.min(boundX0, x0);
            boundY0 = Math.min(boundY0, y0);
            boundX1 = Math.max(boundX1, x1);
            boundY1 = Math.max(boundY1, y1);
        }

        boolean hasBounds() {
            return boundX1 > boundX0 && boundY1 > boundY0;
        }

        ShowOp(int index, String operator) {
            this.index = index;
            this.operator = operator;
        }
    }

    /**
     * One glyph in PDF user space (origin bottom-left, before page rotation). {@code y1}/{@code y0}
     * include the font ascent/descent so adjacent lines have sensible bounding boxes.
     */
    record Glyph(
            String text,
            float x0,
            float y0,
            float x1,
            float y1,
            float originX,
            float originY,
            float width,
            float fontSize,
            String fontName,
            int color,
            boolean bold,
            boolean italic,
            int fontFlags,
            boolean upright,
            ShowOp showOp) {}

    static final class TextLine {
        final List<Glyph> glyphs;
        final String text;
        final float x0;
        final float y0;
        final float x1;
        final float y1;
        final float fontSize;
        final int color;
        final boolean bold;
        final boolean italic;
        final int fontFlags;
        final String fontName;
        final List<ShowOp> showOps;

        TextLine(
                List<Glyph> glyphs,
                String text,
                float x0,
                float y0,
                float x1,
                float y1,
                float fontSize,
                int color,
                boolean bold,
                boolean italic,
                int fontFlags,
                String fontName,
                List<ShowOp> showOps) {
            this.glyphs = List.copyOf(glyphs);
            this.text = text;
            this.x0 = x0;
            this.y0 = y0;
            this.x1 = x1;
            this.y1 = y1;
            this.fontSize = fontSize;
            this.color = color;
            this.bold = bold;
            this.italic = italic;
            this.fontFlags = fontFlags;
            this.fontName = fontName;
            this.showOps = List.copyOf(showOps);
        }

        float width() {
            return x1 - x0;
        }

        float height() {
            return y1 - y0;
        }

        float centerX() {
            return (x0 + x1) / 2f;
        }
    }

    static final class TextBlock {
        final int pageIndex;
        final float x0;
        final float y0;
        final float x1;
        final float y1;
        final float fontSize;
        final int color;
        final boolean bold;
        final boolean italic;
        final int fontFlags;
        final String fontName;
        final int rotationDegrees;
        final Alignment alignment;
        final String text;
        final List<ShowOp> ownedOps;
        final List<TextLine> lines;

        TextBlock(
                int pageIndex,
                float x0,
                float y0,
                float x1,
                float y1,
                float fontSize,
                int color,
                boolean bold,
                boolean italic,
                int fontFlags,
                String fontName,
                int rotationDegrees,
                Alignment alignment,
                String text,
                List<ShowOp> ownedOps,
                List<TextLine> lines) {
            this.pageIndex = pageIndex;
            this.x0 = x0;
            this.y0 = y0;
            this.x1 = x1;
            this.y1 = y1;
            this.fontSize = fontSize;
            this.color = color;
            this.bold = bold;
            this.fontName = fontName;
            this.italic = italic;
            this.fontFlags = fontFlags;
            this.rotationDegrees = rotationDegrees;
            this.alignment = alignment;
            this.text = text;
            this.ownedOps = List.copyOf(ownedOps);
            this.lines = List.copyOf(lines);
        }

        float width() {
            return x1 - x0;
        }

        float height() {
            return y1 - y0;
        }
    }

    /**
     * One content stream's direct text operators plus any nested Form XObject scopes entered from
     * its {@code Do} operators, keyed by the 0-based {@code Do} ordinal in this stream.
     */
    static final class StreamScope {
        final PDFormXObject form;
        final List<ShowOp> showOps = new ArrayList<>();
        final Map<Integer, StreamScope> childrenByDoIndex = new HashMap<>();

        StreamScope(PDFormXObject form) {
            this.form = form;
        }

        boolean hasRemovable() {
            for (ShowOp op : showOps) {
                if (op.removable) {
                    return true;
                }
            }
            for (StreamScope child : childrenByDoIndex.values()) {
                if (child.hasRemovable()) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Raw glyph data for one page. */
    static final class PageGlyphs {
        final int pageIndex;
        final int rotationDegrees;
        final StreamScope rootScope = new StreamScope(null);
        final List<ShowOp> showOps = new ArrayList<>();
        final List<Glyph> glyphs = new ArrayList<>();

        PageGlyphs(int pageIndex, int rotationDegrees) {
            this.pageIndex = pageIndex;
            this.rotationDegrees = rotationDegrees;
        }
    }

    record PageLayout(
            int pageIndex,
            float pageWidth,
            float pageHeight,
            List<TextBlock> blocks,
            List<ShowOp> showOps,
            StreamScope rootScope) {}

    private PdfLayout() {}

    static List<ShowOp> distinctOps(List<Glyph> glyphs) {
        List<ShowOp> ops = new ArrayList<>();
        for (Glyph glyph : glyphs) {
            if (!ops.contains(glyph.showOp())) {
                ops.add(glyph.showOp());
            }
        }
        return Collections.unmodifiableList(ops);
    }
}
