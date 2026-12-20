package stirling.software.SPDF.service.translate;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.service.translate.TranslationClient.Segment;
import stirling.software.common.model.ApplicationProperties;

class PdfTranslationServiceTest {

    private static TranslationClient fakeClient() {
        return (segments, source, target) -> {
            List<Segment> translated = new ArrayList<>();
            for (Segment segment : segments) {
                String value = segment.text();
                if (target.toLowerCase(Locale.ROOT).startsWith("zh")) {
                    value = "译文：" + value;
                } else {
                    value = value.toUpperCase(Locale.ROOT);
                }
                translated.add(new Segment(segment.id(), value));
            }
            return translated;
        };
    }

    private static ApplicationProperties properties() {
        ApplicationProperties properties = new ApplicationProperties();
        properties.getTranslation().setMaxBlocksPerRequest(4);
        properties.getTranslation().setMaxCharactersPerRequest(1000);
        properties.getTranslation().setConcurrency(2);
        return properties;
    }

    @Test
    void translatesParagraphsAndKeepsFormulaAndGraphics() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (PDPageContentStream stream =
                    new PDPageContentStream(
                            document, page, PDPageContentStream.AppendMode.OVERWRITE, true, true)) {
                stream.setNonStrokingColor(Color.BLACK);
                stream.beginText();
                stream.setFont(font, 12);
                stream.newLineAtOffset(72, 700);
                stream.showText("Hello world this is a small paragraph for translation.");
                stream.newLineAtOffset(0, -16);
                stream.showText("The second line follows the paragraph's first line.");
                stream.newLineAtOffset(0, -30);
                stream.showText("E = mc^2");
                stream.endText();
                stream.setNonStrokingColor(0.2f, 0.4f, 0.8f);
                stream.addRect(400, 500, 80, 60);
                stream.fill();
            }
            input = save(document);
        }

        try (PDDocument document = Loader.loadPDF(input)) {
            PdfTranslationService service = new PdfTranslationService(fakeClient(), properties());
            TranslationReport report =
                    service.translate(
                            document, new TranslateOptions("auto", "de", Set.of(0), true));
            assertTrue(report.pagesTranslated() >= 1);
            assertTrue(report.blocksTranslated() >= 1);
            byte[] translated = save(document);
            assertTrue(translated.length > 0);

            try (PDDocument result = Loader.loadPDF(translated)) {
                String text = new PDFTextStripper().getText(result);
                assertTrue(text.contains("HELLO WORLD"), text);
                assertTrue(text.contains("THE SECOND LINE"), text);
                assertTrue(text.contains("E = mc^2"), "formula must be preserved: " + text);
                BufferedImage image = new PDFRenderer(result).renderImageWithDPI(0, 72);
                Color pixel = new Color(image.getRGB(440, (int) (792 - 530)));
                assertTrue(
                        pixel.getBlue() > pixel.getRed() + 40,
                        "blue rectangle must survive: " + pixel);
            }
        }
    }

    @Test
    void translatesToChineseWithEmbeddedSubsetFont() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (PDPageContentStream stream =
                    new PDPageContentStream(
                            document, page, PDPageContentStream.AppendMode.OVERWRITE, true, true)) {
                stream.beginText();
                stream.setFont(font, 12);
                stream.newLineAtOffset(72, 700);
                stream.showText("Hello world");
                stream.endText();
            }
            input = save(document);
        }
        try (PDDocument document = Loader.loadPDF(input)) {
            PdfTranslationService service = new PdfTranslationService(fakeClient(), properties());
            service.translate(document, new TranslateOptions("en", "zh-CN", Set.of(0), true));
            byte[] output = save(document);
            try (PDDocument result = Loader.loadPDF(output)) {
                String text = new PDFTextStripper().getText(result);
                assertTrue(text.contains("译文"), "Chinese translation missing: " + text);
            }
            assertTrue(output.length < input.length + 300_000, "subset font must stay small");
        }
    }

    @Test
    void rejectsOversizedPageSelection() throws IOException {
        ApplicationProperties properties = properties();
        properties.getTranslation().setMaxPages(2);
        try (PDDocument document = new PDDocument()) {
            for (int i = 0; i < 3; i++) {
                document.addPage(new PDPage());
            }
            PdfTranslationService service = new PdfTranslationService(fakeClient(), properties);
            TranslationException error =
                    assertThrows(
                            TranslationException.class,
                            () ->
                                    service.translate(
                                            document,
                                            new TranslateOptions(
                                                    "auto", "de", Set.of(0, 1, 2), true)));
            assertTrue(error.getMessage().contains("limit"));
        }
    }

    private static byte[] rawContentPdf(String content) throws IOException {
        try (PDDocument document = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            PDResources resources = new PDResources();
            resources.put(
                    COSName.getPDFName("F1"), new PDType1Font(Standard14Fonts.FontName.HELVETICA));
            page.setResources(resources);
            document.addPage(page);
            PDStream stream = new PDStream(document);
            try (OutputStream streamOut = stream.createOutputStream()) {
                streamOut.write(content.getBytes(StandardCharsets.ISO_8859_1));
            }
            page.setContents(stream);
            document.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void preservesTextMatrixAdvanceForFollowingRelativeShowOperator() throws IOException {
        // A Tj followed by a relative TJ in the same BT block: removing the Tj must still
        // advance the text matrix by its width, otherwise the following text shifts left.
        byte[] input =
                rawContentPdf("BT /F1 12 Tf 1 0 0 1 72 700 Tm (Hello world) Tj [-23000(42)] TJ ET");
        try (PDDocument document = Loader.loadPDF(input)) {
            byte[] translated = translateAndSave(document, "de");
            try (PDDocument original = Loader.loadPDF(input);
                    PDDocument result = Loader.loadPDF(translated)) {
                float before = xOf42(original);
                float after = xOf42(result);
                assertTrue(Float.isFinite(before), "original 42 missing");
                assertTrue(Float.isFinite(after), "translated 42 missing");
                assertTrue(
                        Math.abs(before - after) < 0.5f,
                        "relative text shifted from " + before + " to " + after);
            }
        }
    }

    private static float xOf42(PDDocument document) throws IOException {
        List<Float> xs = new ArrayList<>();
        PDFTextStripper stripper =
                new PDFTextStripper() {
                    @Override
                    protected void processTextPosition(TextPosition text) {
                        if ("4".equals(text.getUnicode())) {
                            xs.add(text.getXDirAdj());
                        }
                    }
                };
        stripper.getText(document);
        return xs.isEmpty() ? Float.NaN : xs.get(0);
    }

    @Test
    void rewritesQuoteOperatorsWithoutLosingFollowingText() throws IOException {
        byte[] input =
                rawContentPdf(
                        "BT /F1 12 Tf 14 TL 1 0 0 1 72 700 Tm (Hello world) Tj (Second line) '"
                                + " 1 0 (Third line) \" ET");
        try (PDDocument document = Loader.loadPDF(input)) {
            byte[] translated = translateAndSave(document, "de");
            try (PDDocument result = Loader.loadPDF(translated)) {
                String text = new PDFTextStripper().getText(result).replaceAll("\\s+", " ");
                assertTrue(text.contains("HELLO WORLD"), text);
                assertTrue(text.contains("SECOND LINE"), text);
                assertTrue(text.contains("THIRD LINE"), text);
            }
        }
    }

    private static byte[] translateAndSave(PDDocument document, String language)
            throws IOException {
        PdfTranslationService service = new PdfTranslationService(fakeClient(), properties());
        TranslationReport report =
                service.translate(
                        document, new TranslateOptions("auto", language, Set.of(0), true));
        assertTrue(report.pagesTranslated() >= 1, report.toString());
        return save(document);
    }

    @Test
    void leavesTextUsedAsClipPathUntouched() throws IOException {
        byte[] input =
                rawContentPdf(
                        "q BT /F1 12 Tf 4 Tr 1 0 0 1 72 700 Tm (Clipped text) Tj ET"
                                + " 0 0 1 rg 50 650 200 200 re f Q");
        try (PDDocument document = Loader.loadPDF(input)) {
            PdfTranslationService service = new PdfTranslationService(fakeClient(), properties());
            TranslationReport report =
                    service.translate(
                            document, new TranslateOptions("auto", "de", Set.of(0), true));
            assertTrue(
                    report.pagesTranslated() == 0 && report.blocksTranslated() == 0,
                    "clip-path text must not be translated: " + report);
        }
    }

    @Test
    void doesNotMergeItalicAndUprightLinesInPdfBoxFallback() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDType1Font regular = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            PDType1Font italic = new PDType1Font(Standard14Fonts.FontName.HELVETICA_OBLIQUE);
            try (PDPageContentStream stream =
                    new PDPageContentStream(
                            document, page, PDPageContentStream.AppendMode.OVERWRITE, true, true)) {
                stream.beginText();
                stream.setFont(italic, 12);
                stream.newLineAtOffset(72, 700);
                stream.showText("Italic heading line here");
                stream.endText();
                stream.beginText();
                stream.setFont(regular, 12);
                stream.newLineAtOffset(72, 684);
                stream.showText("Regular body sentence continues");
                stream.endText();
            }
            input = save(document);
        }
        List<String> seen = new ArrayList<>();
        TranslationClient recording =
                (segments, source, target) -> {
                    List<Segment> out = new ArrayList<>();
                    for (Segment s : segments) {
                        seen.add(s.text());
                        out.add(new Segment(s.id(), s.text().toUpperCase(Locale.ROOT)));
                    }
                    return out;
                };
        try (PDDocument document = Loader.loadPDF(input)) {
            new PdfTranslationService(recording, properties())
                    .translate(document, new TranslateOptions("en", "de", Set.of(0), true));
        }
        assertTrue(seen.size() == 2, "italic and upright lines must stay separate: " + seen);
    }

    @Test
    void shapesComplexScriptsWithHarfBuzzAndBidiAndActualText() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (PDPageContentStream stream =
                    new PDPageContentStream(
                            document, page, PDPageContentStream.AppendMode.OVERWRITE, true, true)) {
                stream.beginText();
                stream.setFont(font, 14);
                stream.newLineAtOffset(72, 700);
                stream.showText("Hello world from PDF translation.");
                stream.endText();
            }
            input = save(document);
        }
        String[][] cases = {
            {"ar", "مرحبا بالعالم! هذا اختبار PDF رقم 2026."},
            {"he", "שלום עולם! זהו מבחן PDF מספר 2026."},
            {"hi", "नमस्ते दुनिया! यह PDF परीक्षण 2026 है।"},
            {"th", "สวัสดีชาวโลก นี่คือการทดสอบภาษาไทย 2026"},
            {"ml", "ഹലോ ലോകം! ഇത് മലയാളം പരീക്ഷണം 2026 ആണ്."},
            {"bo", "བཀྲ་ཤིས་བདེ་ལེགས། PDF 2026"},
        };
        for (String[] item : cases) {
            String lang = item[0];
            String translatedText = item[1];
            TranslationClient client =
                    (segments, source, target) ->
                            segments.stream()
                                    .map(s -> new Segment(s.id(), translatedText))
                                    .toList();
            TranslationOutcome outcome =
                    new PdfTranslationService(client, properties())
                            .translate(input, new TranslateOptions("en", lang, Set.of(0), true));
            assertTrue(
                    outcome.report().blocksTranslated() == 1,
                    lang + " block must be translated: " + outcome.report());
            try (PDDocument result = Loader.loadPDF(outcome.pdf())) {
                ByteArrayOutputStream contentBytes = new ByteArrayOutputStream();
                var streams = result.getPage(0).getContentStreams();
                while (streams.hasNext()) {
                    contentBytes.write(streams.next().toByteArray());
                }
                String content = contentBytes.toString(StandardCharsets.ISO_8859_1);
                assertTrue(
                        content.contains("/ActualText"),
                        lang + " output must emit /ActualText for copy/paste");
                assertTrue(content.contains("Tj"), lang + " output must emit shaped glyph IDs");
                String expectedHex = ComplexScriptShaper.utf16BeHexWithBom(translatedText);
                assertTrue(
                        content.contains(expectedHex.substring(0, 12)),
                        lang + " /ActualText prefix mismatch");
            }
        }
    }

    @Test
    void preservesCustomEncodedPiAndSymbolFontsSuchAsCopyright() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDType1Font piFont = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            // Clone descriptor semantics with base font name mimicking APGFFP+AdvPi3 (maps '#' ->
            // ©)
            org.apache.pdfbox.cos.COSDictionary piDict = piFont.getCOSObject();
            piDict.setItem(COSName.BASE_FONT, COSName.getPDFName("APGFFP+AdvPi3"));
            PDType1Font body = new PDType1Font(Standard14Fonts.FontName.TIMES_ROMAN);
            try (PDPageContentStream stream =
                    new PDPageContentStream(
                            document, page, PDPageContentStream.AppendMode.OVERWRITE, true, true)) {
                stream.beginText();
                stream.setFont(piFont, 9);
                stream.newLineAtOffset(72, 600);
                stream.showText("#");
                stream.setFont(body, 9);
                stream.showText(" 2014 International Union of Crystallography");
                stream.endText();
                stream.beginText();
                stream.setFont(body, 11);
                stream.newLineAtOffset(72, 540);
                stream.showText("Normal body paragraph with copyright notice.");
                stream.endText();
            }
            input = save(document);
        }
        List<String> sent = new ArrayList<>();
        TranslationClient recording =
                (segments, source, target) -> {
                    List<Segment> out = new ArrayList<>();
                    for (Segment s : segments) {
                        sent.add(s.text());
                        out.add(new Segment(s.id(), s.text().toUpperCase(Locale.ROOT)));
                    }
                    return out;
                };
        try (PDDocument document = Loader.loadPDF(input)) {
            new PdfTranslationService(recording, properties())
                    .translate(document, new TranslateOptions("en", "de", Set.of(0), true));
            String outText = new PDFTextStripper().getText(document);
            assertFalse(
                    sent.stream().anyMatch(s -> s.contains("#")),
                    "custom-encoded AdvPi3 copyright glyph must never be sent as '#': " + sent);
            assertTrue(
                    outText.contains("NORMAL BODY PARAGRAPH"),
                    "ordinary paragraph must still translate: " + outText);
            assertTrue(
                    outText.contains("#"),
                    "original AdvPi3 glyph operator must stay untouched in place: " + outText);
        }
    }

    @Test
    void doesNotSkipParagraphContainingAnisotropicallyScaledSubscript() throws IOException {
        // Mirrors TeX subscripts such as `7.1734 0 0 6.3751 Tm (hkl) Tj`: uneven x/y scaling must
        // not fail the upright check and drop the surrounding prose block.
        byte[] input =
                rawContentPdf(
                        "BT /F1 10 Tf 1 0 0 1 72 700 Tm (Measured intensities I) Tj"
                                + " 7.17 0 0 6.38 175 698 Tm (hkl) Tj"
                                + " 10 0 0 10 190 700 Tm ( remain readable.) Tj ET");
        try (PDDocument document = Loader.loadPDF(input)) {
            PdfTranslationService service = new PdfTranslationService(fakeClient(), properties());
            TranslationReport report =
                    service.translate(document, new TranslateOptions("en", "de", Set.of(0), true));
            assertTrue(report.blocksTranslated() >= 1, "block must translate: " + report);
            String out = new PDFTextStripper().getText(document);
            assertTrue(out.contains("MEASURED INTENSITIES"), out);
        }
    }

    @Test
    void translatesTextInsideSharedFormXObjectWithoutMutatingOtherPages() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDFormXObject sharedForm = new PDFormXObject(document);
            sharedForm.setBBox(new PDRectangle(0, 0, 400, 100));
            PDResources formResources = new PDResources();
            formResources.put(
                    COSName.getPDFName("F1"), new PDType1Font(Standard14Fonts.FontName.HELVETICA));
            sharedForm.setResources(formResources);
            try (OutputStream out = sharedForm.getStream().createOutputStream()) {
                out.write(
                        "BT /F1 12 Tf 20 50 Td (Hello from shared form) Tj ET"
                                .getBytes(StandardCharsets.US_ASCII));
            }
            for (int i = 0; i < 2; i++) {
                PDPage page = new PDPage(PDRectangle.LETTER);
                PDResources pageResources = new PDResources();
                pageResources.put(COSName.getPDFName("Fm0"), sharedForm);
                page.setResources(pageResources);
                document.addPage(page);
                try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                    stream.saveGraphicsState();
                    stream.transform(org.apache.pdfbox.util.Matrix.getTranslateInstance(72, 600));
                    stream.drawForm(sharedForm);
                    stream.restoreGraphicsState();
                }
            }
            input = save(document);
        }
        try (PDDocument document = Loader.loadPDF(input)) {
            PdfTranslationService service = new PdfTranslationService(fakeClient(), properties());
            TranslationReport report =
                    service.translate(document, new TranslateOptions("en", "de", Set.of(0), true));
            assertTrue(report.blocksTranslated() >= 1, "form block must translate: " + report);
            PDFTextStripper p1 = new PDFTextStripper();
            p1.setStartPage(1);
            p1.setEndPage(1);
            String page1Text = p1.getText(document);
            assertTrue(page1Text.contains("HELLO FROM SHARED FORM"), page1Text);
            assertFalse(page1Text.contains("Hello from shared form"), page1Text);

            PDFTextStripper p2 = new PDFTextStripper();
            p2.setStartPage(2);
            p2.setEndPage(2);
            String page2Text = p2.getText(document);
            assertTrue(page2Text.contains("Hello from shared form"), page2Text);
            assertFalse(page2Text.contains("HELLO FROM SHARED FORM"), page2Text);
        }
    }

    @Test
    void translatesTinySub25PtTextWithoutDropping() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 1.5f);
                stream.newLineAtOffset(72, 600);
                stream.showText("Universal Declaration of Human Rights");
                stream.endText();
            }
            input = save(document);
        }
        TranslationClient expanding =
                (segments, source, target) ->
                        segments.stream()
                                .map(
                                        s ->
                                                new Segment(
                                                        s.id(),
                                                        "Allgemeine Erklaerung der Menschenrechte"))
                                .toList();
        try (PDDocument document = Loader.loadPDF(input)) {
            TranslationReport report =
                    new PdfTranslationService(expanding, properties())
                            .translate(document, new TranslateOptions("en", "de", Set.of(0), true));
            assertTrue(report.blocksTranslated() == 1, "tiny text must translate: " + report);
            String out = new PDFTextStripper().getText(document);
            assertTrue(out.contains("Allgemeine Erklaerung der Menschenrechte"), out);
        }
    }

    @Test
    void retriesDroppedBatchSegmentsIndividually() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
                stream.beginText();
                stream.setFont(font, 12);
                stream.newLineAtOffset(72, 700);
                stream.showText("First paragraph survives batch.");
                stream.endText();
                stream.beginText();
                stream.setFont(font, 12);
                stream.newLineAtOffset(72, 640);
                stream.showText("Second paragraph requires single retry.");
                stream.endText();
            }
            input = save(document);
        }
        TranslationClient flakyBatch =
                (segments, source, target) -> {
                    if (segments.size() > 1) {
                        Segment first = segments.get(0);
                        return List.of(
                                new Segment(first.id(), first.text().toUpperCase(Locale.ROOT)));
                    }
                    Segment only = segments.get(0);
                    return List.of(new Segment(only.id(), only.text().toUpperCase(Locale.ROOT)));
                };
        try (PDDocument document = Loader.loadPDF(input)) {
            TranslationReport report =
                    new PdfTranslationService(flakyBatch, properties())
                            .translate(document, new TranslateOptions("en", "de", Set.of(0), true));
            assertTrue(report.blocksTranslated() == 2, "both blocks must translate: " + report);
            String out = new PDFTextStripper().getText(document);
            assertTrue(out.contains("FIRST PARAGRAPH"), out);
            assertTrue(out.contains("SECOND PARAGRAPH"), out);
        }
    }

    @Test
    void reordersVisualRtlGlyphsIntoLogicalOrderBeforeTranslation() {
        List<stirling.software.officeconvert.extract.Glyph> glyphs =
                List.of(
                        PdfTranslationService.officeGlyph("ם", 10, 8, 100, 12, 0, 0, false, false),
                        PdfTranslationService.officeGlyph("ד", 18, 8, 100, 12, 0, 1, false, false),
                        PdfTranslationService.officeGlyph("א", 26, 8, 100, 12, 0, 2, false, false),
                        PdfTranslationService.officeGlyph("ה", 34, 8, 100, 12, 0, 3, false, false),
                        PdfTranslationService.officeGlyph("ת", 50, 8, 100, 12, 0, 4, false, false),
                        PdfTranslationService.officeGlyph("ו", 58, 8, 100, 12, 0, 5, false, false),
                        PdfTranslationService.officeGlyph("י", 66, 8, 100, 12, 0, 6, false, false),
                        PdfTranslationService.officeGlyph("ו", 74, 8, 100, 12, 0, 7, false, false),
                        PdfTranslationService.officeGlyph("כ", 82, 8, 100, 12, 0, 8, false, false),
                        PdfTranslationService.officeGlyph("ז", 90, 8, 100, 12, 0, 9, false, false));
        String logical = PdfTranslationService.logicalLineText(glyphs);
        assertTrue(logical.equals("זכויות האדם"), "expected logical Hebrew order, got: " + logical);
    }

    @Test
    void keepsProseLineWithInlineMathTranslatableWhileSkippingDisplayEquation() {
        assertFalse(
                FormulaDetector.isFormulaLine(
                        "We present a comprehensive analysis of GRB 110205A at redshift z = 2.22.",
                        2,
                        0),
                "long prose with inline variable must remain translatable");
        assertTrue(
                FormulaDetector.isFormulaLine("I = (1 + x) * (2 + y)", 4, 0),
                "short equation line must stay preserved");
        assertTrue(
                FormulaDetector.isFormulaLine("∑∏∫ f(x) dx", 4, 3),
                "display math operators must stay preserved");
    }

    @Test
    void groupsWideLeadingLinesInPdfBoxAnalyzer() {
        PdfLayout.PageGlyphs data = new PdfLayout.PageGlyphs(0, 0);
        PdfLayout.ShowOp op1 = new PdfLayout.ShowOp(0, "Tj");
        PdfLayout.ShowOp op2 = new PdfLayout.ShowOp(1, "Tj");
        String line1 = "First line of a wide-leading paragraph.";
        String line2 = "Second line of the same paragraph.";
        for (int i = 0; i < line1.length(); i++) {
            PdfLayout.Glyph g =
                    new PdfLayout.Glyph(
                            String.valueOf(line1.charAt(i)),
                            72 + i * 5f,
                            698f,
                            77 + i * 5f,
                            710f,
                            72 + i * 5f,
                            700f,
                            5f,
                            10f,
                            "Helvetica",
                            0,
                            false,
                            false,
                            0,
                            true,
                            op1);
            op1.glyphs.add(g);
            data.glyphs.add(g);
        }
        for (int i = 0; i < line2.length(); i++) {
            PdfLayout.Glyph g =
                    new PdfLayout.Glyph(
                            String.valueOf(line2.charAt(i)),
                            72 + i * 5f,
                            675f,
                            77 + i * 5f,
                            687f,
                            72 + i * 5f,
                            677f,
                            5f,
                            10f,
                            "Helvetica",
                            0,
                            false,
                            false,
                            0,
                            true,
                            op2);
            op2.glyphs.add(g);
            data.glyphs.add(g);
        }
        data.showOps.add(op1);
        data.showOps.add(op2);
        PdfLayout.PageLayout layout = PageLayoutAnalyzer.analyze(data, 612f, 792f, true);
        assertTrue(
                layout.blocks().size() == 1,
                "wide-leading lines should form 1 paragraph, got: " + layout.blocks().size());
    }

    @Test
    void doesNotMergeBlocksAcrossBlockedFormulaLine() {
        PdfLayout.PageGlyphs data = new PdfLayout.PageGlyphs(0, 0);
        PdfLayout.ShowOp topOp = new PdfLayout.ShowOp(0, "Tj");
        PdfLayout.ShowOp midSkip = new PdfLayout.ShowOp(1, "Tj");
        PdfLayout.ShowOp botOp = new PdfLayout.ShowOp(2, "Tj");
        String top = "First prose paragraph before equation.";
        String bot = "Second prose paragraph after equation.";
        for (int i = 0; i < top.length(); i++) {
            PdfLayout.Glyph g =
                    new PdfLayout.Glyph(
                            String.valueOf(top.charAt(i)),
                            72 + i * 5f,
                            698f,
                            77 + i * 5f,
                            710f,
                            72 + i * 5f,
                            700f,
                            5f,
                            10f,
                            "Helvetica",
                            0,
                            false,
                            false,
                            0,
                            true,
                            topOp);
            topOp.glyphs.add(g);
            data.glyphs.add(g);
        }
        midSkip.hasSkippedGlyph = true;
        midSkip.includeBounds(72f, 682f, 220f, 694f);
        for (int i = 0; i < bot.length(); i++) {
            PdfLayout.Glyph g =
                    new PdfLayout.Glyph(
                            String.valueOf(bot.charAt(i)),
                            72 + i * 5f,
                            666f,
                            77 + i * 5f,
                            678f,
                            72 + i * 5f,
                            668f,
                            5f,
                            10f,
                            "Helvetica",
                            0,
                            false,
                            false,
                            0,
                            true,
                            botOp);
            botOp.glyphs.add(g);
            data.glyphs.add(g);
        }
        data.showOps.add(topOp);
        data.showOps.add(midSkip);
        data.showOps.add(botOp);
        PdfLayout.PageLayout layout = PageLayoutAnalyzer.analyze(data, 612f, 792f, true);
        assertTrue(
                layout.blocks().size() == 2,
                "expected 2 blocks split across skipped equation, got: " + layout.blocks().size());
    }

    @Test
    void translatesAcroFormTextFieldValues() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm form =
                    new org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm(document);
            document.getDocumentCatalog().setAcroForm(form);
            PDResources resources = new PDResources();
            resources.put(
                    COSName.getPDFName("Helv"),
                    new PDType1Font(Standard14Fonts.FontName.HELVETICA));
            form.setDefaultResources(resources);
            org.apache.pdfbox.pdmodel.interactive.form.PDTextField field =
                    new org.apache.pdfbox.pdmodel.interactive.form.PDTextField(form);
            field.setPartialName("note1");
            field.setDefaultAppearance("/Helv 12 Tf 0 g");
            org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget widget =
                    field.getWidgets().get(0);
            widget.setRectangle(new PDRectangle(72, 650, 200, 24));
            widget.setPage(page);
            page.getAnnotations().add(widget);
            form.getFields().add(field);
            field.setValue("Sample form note");
            input = save(document);
        }
        TranslationOutcome outcome =
                new PdfTranslationService(fakeClient(), properties())
                        .translate(input, new TranslateOptions("en", "de", Set.of(0), true));
        try (PDDocument out = Loader.loadPDF(outcome.pdf())) {
            String value =
                    out.getDocumentCatalog().getAcroForm().getField("note1").getValueAsString();
            assertTrue(
                    value.equals("SAMPLE FORM NOTE"), "expected translated field value: " + value);
        }
    }

    @Test
    void translatesAcroFormListBoxOptions() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm form =
                    new org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm(document);
            document.getDocumentCatalog().setAcroForm(form);
            PDResources resources = new PDResources();
            resources.put(
                    COSName.getPDFName("Helv"),
                    new PDType1Font(Standard14Fonts.FontName.HELVETICA));
            form.setDefaultResources(resources);
            org.apache.pdfbox.pdmodel.interactive.form.PDListBox listBox =
                    new org.apache.pdfbox.pdmodel.interactive.form.PDListBox(form);
            listBox.setPartialName("cities");
            listBox.setDefaultAppearance("/Helv 12 Tf 0 g");
            listBox.setOptions(List.of("San Francisco", "Tokyo"));
            org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget widget =
                    listBox.getWidgets().get(0);
            widget.setRectangle(new PDRectangle(72, 600, 180, 60));
            widget.setPage(page);
            page.getAnnotations().add(widget);
            form.getFields().add(listBox);
            input = save(document);
        }
        TranslationOutcome outcome =
                new PdfTranslationService(fakeClient(), properties())
                        .translate(input, new TranslateOptions("en", "de", Set.of(0), true));
        try (PDDocument out = Loader.loadPDF(outcome.pdf())) {
            org.apache.pdfbox.pdmodel.interactive.form.PDListBox box =
                    (org.apache.pdfbox.pdmodel.interactive.form.PDListBox)
                            out.getDocumentCatalog().getAcroForm().getField("cities");
            assertTrue(box.getOptions().contains("SAN FRANCISCO"), box.getOptions().toString());
            assertTrue(box.getOptions().contains("TOKYO"), box.getOptions().toString());
            byte[] apBytes =
                    box.getWidgets()
                            .get(0)
                            .getAppearance()
                            .getNormalAppearance()
                            .getAppearanceStream()
                            .getContents()
                            .readAllBytes();
            String apText = new String(apBytes, java.nio.charset.StandardCharsets.ISO_8859_1);
            assertTrue(
                    apText.contains("SAN FRANCISCO"),
                    "expected regenerated listbox /AP stream: " + apText);
            assertTrue(
                    apText.contains("TOKYO"), "expected regenerated listbox /AP stream: " + apText);
        }
    }

    @Test
    void failsExplicitlyWhenNoTranslationBackendIsConfigured() throws IOException {
        byte[] input = rawContentPdf("BT /F1 12 Tf 72 700 Td (Hello world.) Tj ET");
        PdfTranslationService unconfigured =
                new PdfTranslationService((TranslationClient) null, properties());
        assertThrows(
                TranslationException.class,
                () ->
                        unconfigured.translate(
                                input, new TranslateOptions("en", "de", Set.of(0), true)));
    }

    @Test
    void parsesPageRanges() {
        assertNotNull(PageRanges.parse("1-2,4", 5));
        assertTrue(PageRanges.parse("1-2,4", 5).containsAll(Set.of(0, 1, 3)));
        assertThrows(TranslationException.class, () -> PageRanges.parse("0", 5));
        assertThrows(TranslationException.class, () -> PageRanges.parse("3-1", 5));
        assertFalse(PageRanges.parse("1", 5).contains(1));
    }

    private static byte[] save(PDDocument document) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        document.save(out);
        return out.toByteArray();
    }
}
