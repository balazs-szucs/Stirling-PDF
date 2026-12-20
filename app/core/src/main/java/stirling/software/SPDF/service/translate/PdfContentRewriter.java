package stirling.software.SPDF.service.translate;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSFloat;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdfparser.PDFStreamParser;
import org.apache.pdfbox.pdfwriter.ContentStreamWriter;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDStream;

import stirling.software.SPDF.service.translate.PdfLayout.ShowOp;

/**
 * Rewrites a page content stream, removing the show-text operators marked removable and keeping
 * every other drawing operation intact. Tokens are streamed from the parser into the replacement
 * stream so large pages do not need a full token list in memory. Returns {@code false} without
 * touching the page if the stream does not line up with the recorded operators.
 */
final class PdfContentRewriter {

    private static final Operator NEXT_LINE = Operator.getOperator("T*");
    private static final Operator SHOW_TEXT_ADJUSTED = Operator.getOperator("TJ");
    private static final Operator SET_WORD_SPACING = Operator.getOperator("Tw");
    private static final Operator SET_CHAR_SPACING = Operator.getOperator("Tc");

    @FunctionalInterface
    private interface TokenSource {
        Object next() throws IOException;
    }

    private PdfContentRewriter() {}

    static boolean removeTranslatedText(PDDocument document, PDPage page, List<ShowOp> showOps)
            throws IOException {
        boolean anyRemovable = showOps.stream().anyMatch(op -> op.removable);
        if (!anyRemovable) {
            return true;
        }
        PDStream stream = new PDStream(document);
        PDFStreamParser parser = new PDFStreamParser(page);
        try (OutputStream output = stream.createOutputStream(COSName.FLATE_DECODE)) {
            ContentStreamWriter writer = new ContentStreamWriter(output);
            if (!rewrite(parser::parseNextToken, writer, showOps)) {
                return false;
            }
        } finally {
            parser.close();
        }
        page.setContents(stream);
        return true;
    }

    private static boolean rewrite(
            TokenSource source, ContentStreamWriter writer, List<ShowOp> showOps)
            throws IOException {
        List<COSBase> operands = new ArrayList<>();
        int opIndex = 0;
        Object token;
        while ((token = source.next()) != null) {
            if (token instanceof Operator operator) {
                String name = operator.getName();
                if (isShowText(name)) {
                    if (opIndex >= showOps.size()) {
                        return false;
                    }
                    ShowOp showOp = showOps.get(opIndex++);
                    if (!showOp.operator.equals(name)) {
                        return false;
                    }
                    if (!showOp.removable) {
                        writeOperands(writer, operands);
                        writer.writeToken(operator);
                    } else if (!dropShowOperator(name, operands, writer, showOp)) {
                        return false;
                    }
                } else {
                    writeOperands(writer, operands);
                    writer.writeToken(operator);
                }
                operands.clear();
            } else if (token instanceof COSBase base) {
                operands.add(base);
            } else {
                return false;
            }
        }
        return opIndex == showOps.size() && operands.isEmpty();
    }

    private static void writeOperands(ContentStreamWriter writer, List<COSBase> operands)
            throws IOException {
        for (COSBase operand : operands) {
            writer.writeToken(operand);
        }
    }

    private static boolean isShowText(String name) {
        return "Tj".equals(name) || "TJ".equals(name) || "'".equals(name) || "\"".equals(name);
    }

    private static boolean dropShowOperator(
            String name, List<COSBase> operands, ContentStreamWriter writer, ShowOp showOp)
            throws IOException {
        boolean handled =
                switch (name) {
                    case "Tj", "TJ" -> true;
                    case "'" -> {
                        if (operands.size() != 1) {
                            yield false;
                        }
                        writer.writeToken(NEXT_LINE);
                        yield true;
                    }
                    case "\"" -> {
                        if (operands.size() != 3) {
                            yield false;
                        }
                        writer.writeToken(operands.get(0));
                        writer.writeToken(SET_WORD_SPACING);
                        writer.writeToken(operands.get(1));
                        writer.writeToken(SET_CHAR_SPACING);
                        writer.writeToken(NEXT_LINE);
                        yield true;
                    }
                    default -> false;
                };
        if (!handled) {
            return false;
        }
        // A show operator still advances the text matrix. Later operators in the same BT block may
        // position text relative to where it ended (page numbers, superscripts), so replace the
        // advance with an equivalent numeric TJ adjustment and draw nothing.
        if (!showOp.vertical
                && showOp.fontSize != 0f
                && showOp.horizontalScaling != 0f
                && showOp.advanceX != 0f) {
            float adjustment =
                    -showOp.advanceX * 1000f / (showOp.fontSize * showOp.horizontalScaling);
            if (adjustment != 0f && Float.isFinite(adjustment)) {
                COSArray array = new COSArray();
                array.add(new COSFloat(adjustment));
                writer.writeToken(array);
                writer.writeToken(SHOW_TEXT_ADJUSTED);
            }
        }
        return true;
    }
}
