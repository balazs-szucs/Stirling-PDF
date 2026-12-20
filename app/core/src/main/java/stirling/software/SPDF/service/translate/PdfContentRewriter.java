package stirling.software.SPDF.service.translate;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSFloat;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdfparser.PDFStreamParser;
import org.apache.pdfbox.pdfwriter.ContentStreamWriter;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;

import stirling.software.SPDF.service.translate.PdfLayout.ShowOp;
import stirling.software.SPDF.service.translate.PdfLayout.StreamScope;

/**
 * Rewrites a page content stream (and copy-on-write clones of any nested Form XObjects whose text
 * is translated), removing the show-text operators marked removable and keeping every other drawing
 * operation intact. Returns {@code false} without touching the page if any stream fails to line up
 * with the recorded operators.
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

    static boolean removeTranslatedText(PDDocument document, PDPage page, StreamScope rootScope)
            throws IOException {
        if (!rootScope.hasRemovable()) {
            return true;
        }
        PDStream stream = new PDStream(document);
        PDResources originalResources = page.getResources();
        PDResources[] updatedResources = new PDResources[1];
        AtomicInteger nameCounter = new AtomicInteger();
        PDFStreamParser parser = new PDFStreamParser(page);
        try (OutputStream output = stream.createOutputStream(COSName.FLATE_DECODE)) {
            ContentStreamWriter writer = new ContentStreamWriter(output);
            if (!rewrite(
                    document,
                    originalResources,
                    updatedResources,
                    parser::parseNextToken,
                    writer,
                    rootScope,
                    nameCounter)) {
                return false;
            }
        } finally {
            parser.close();
        }
        page.setContents(stream);
        if (updatedResources[0] != null) {
            page.setResources(updatedResources[0]);
        }
        return true;
    }

    private static PDFormXObject rewriteForm(
            PDDocument document, StreamScope scope, AtomicInteger nameCounter) throws IOException {
        PDFormXObject original = scope.form;
        PDFormXObject clone = new PDFormXObject(document);
        COSDictionary targetDict = clone.getCOSObject();
        for (Map.Entry<COSName, COSBase> entry : original.getCOSObject().entrySet()) {
            COSName key = entry.getKey();
            if (COSName.LENGTH.equals(key)
                    || COSName.FILTER.equals(key)
                    || COSName.DECODE_PARMS.equals(key)) {
                continue;
            }
            targetDict.setItem(key, entry.getValue());
        }
        PDResources originalResources = original.getResources();
        PDResources[] updatedResources = new PDResources[1];
        PDFStreamParser parser = new PDFStreamParser(original);
        try (OutputStream output = clone.getStream().createOutputStream(COSName.FLATE_DECODE)) {
            ContentStreamWriter writer = new ContentStreamWriter(output);
            if (!rewrite(
                    document,
                    originalResources,
                    updatedResources,
                    parser::parseNextToken,
                    writer,
                    scope,
                    nameCounter)) {
                return null;
            }
        } finally {
            parser.close();
        }
        if (updatedResources[0] != null) {
            clone.setResources(updatedResources[0]);
        }
        return clone;
    }

    private static PDResources copyResources(PDResources source) {
        COSDictionary dict =
                source == null ? new COSDictionary() : new COSDictionary(source.getCOSObject());
        COSBase xobj = dict.getDictionaryObject(COSName.XOBJECT);
        if (xobj instanceof COSDictionary xobjDict) {
            dict.setItem(COSName.XOBJECT, new COSDictionary(xobjDict));
        }
        return new PDResources(dict);
    }

    private static COSName uniqueFormName(PDResources resources, AtomicInteger counter) {
        COSDictionary xobjs =
                resources.getCOSObject().getDictionaryObject(COSName.XOBJECT)
                                instanceof COSDictionary d
                        ? d
                        : null;
        while (true) {
            COSName candidate = COSName.getPDFName("TrFm" + counter.getAndIncrement());
            if (xobjs == null || !xobjs.containsKey(candidate)) {
                return candidate;
            }
        }
    }

    private static boolean rewrite(
            PDDocument document,
            PDResources originalResources,
            PDResources[] updatedResources,
            TokenSource source,
            ContentStreamWriter writer,
            StreamScope scope,
            AtomicInteger nameCounter)
            throws IOException {
        List<COSBase> operands = new ArrayList<>();
        int opIndex = 0;
        int doIndex = 0;
        Object token;
        while ((token = source.next()) != null) {
            if (token instanceof Operator operator) {
                String name = operator.getName();
                if ("Do".equals(name)) {
                    int currentDo = doIndex++;
                    StreamScope child = scope.childrenByDoIndex.get(currentDo);
                    if (child != null && child.hasRemovable()) {
                        if (operands.size() != 1 || !(operands.get(0) instanceof COSName)) {
                            return false;
                        }
                        PDFormXObject cloned = rewriteForm(document, child, nameCounter);
                        if (cloned == null) {
                            return false;
                        }
                        if (updatedResources[0] == null) {
                            updatedResources[0] = copyResources(originalResources);
                        }
                        COSName newName = uniqueFormName(updatedResources[0], nameCounter);
                        updatedResources[0].put(newName, cloned);
                        writer.writeToken(newName);
                        writer.writeToken(operator);
                    } else {
                        writeOperands(writer, operands);
                        writer.writeToken(operator);
                    }
                } else if (isShowText(name)) {
                    if (opIndex >= scope.showOps.size()) {
                        return false;
                    }
                    ShowOp showOp = scope.showOps.get(opIndex++);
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
        return opIndex == scope.showOps.size() && operands.isEmpty();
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
