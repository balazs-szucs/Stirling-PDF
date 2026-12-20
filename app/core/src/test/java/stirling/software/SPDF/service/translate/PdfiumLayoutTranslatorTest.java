package stirling.software.SPDF.service.translate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.service.translate.TranslationClient.Segment;
import stirling.software.common.model.ApplicationProperties;

class PdfiumLayoutTranslatorTest {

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

    private static byte[] singlePagePdf(String... lines) throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.setNonStrokingColor(Color.BLACK);
                stream.beginText();
                stream.setFont(font, 12);
                stream.newLineAtOffset(72, 700);
                for (int i = 0; i < lines.length; i++) {
                    if (i > 0) {
                        stream.newLineAtOffset(0, -16);
                    }
                    stream.showText(lines[i]);
                }
                stream.endText();
                stream.setNonStrokingColor(0.2f, 0.4f, 0.8f);
                stream.addRect(400, 500, 80, 60);
                stream.fill();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void translatesTextPreservesGraphicsAndFormulas() throws IOException {
        byte[] input =
                singlePagePdf(
                        "Hello world this is a small paragraph for translation.",
                        "The second line follows the paragraph first line.",
                        "E = mc^2");
        PdfTranslationService service = new PdfTranslationService(fakeClient(), properties());
        TranslationOutcome outcome =
                service.translate(input, new TranslateOptions("auto", "de", Set.of(0), true));
        assertNotNull(outcome.pdf());
        assertTrue(outcome.report().blocksTranslated() >= 1);
        try (PDDocument result = Loader.loadPDF(outcome.pdf())) {
            String text = new PDFTextStripper().getText(result);
            assertTrue(text.contains("HELLO WORLD"), text);
            assertTrue(text.contains("THE SECOND LINE"), text);
            assertTrue(text.contains("E = mc^2"), "formula must be preserved: " + text);
            BufferedImage image = new PDFRenderer(result).renderImageWithDPI(0, 72);
            Color pixel = new Color(image.getRGB(440, (int) (792 - 530)));
            assertTrue(
                    pixel.getBlue() > pixel.getRed() + 40, "blue rectangle must survive: " + pixel);
        }
    }

    @Test
    void translatesOnlySelectedPages() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            for (int pageIndex = 0; pageIndex < 2; pageIndex++) {
                PDPage page = new PDPage(PDRectangle.LETTER);
                document.addPage(page);
                try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                    stream.beginText();
                    stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    stream.newLineAtOffset(72, 700);
                    stream.showText("Page " + (pageIndex + 1) + " content");
                    stream.endText();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.save(out);
            input = out.toByteArray();
        }
        PdfTranslationService service = new PdfTranslationService(fakeClient(), properties());
        TranslationOutcome outcome =
                service.translate(input, new TranslateOptions("auto", "de", Set.of(1), true));
        assertEquals(1, outcome.report().pagesTranslated());
        try (PDDocument result = Loader.loadPDF(outcome.pdf())) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(1);
            stripper.setEndPage(1);
            String firstPage = stripper.getText(result);
            assertTrue(firstPage.contains("Page 1 content"), firstPage);
            stripper.setStartPage(2);
            stripper.setEndPage(2);
            String secondPage = stripper.getText(result);
            assertTrue(secondPage.contains("PAGE 2 CONTENT"), secondPage);
        }
    }

    @Test
    void keepsParagraphTogetherWhenCjkStyleLinesShiftIndent() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.setFont(font, 12);
                float[] offsets = {72, 90, 72};
                for (int i = 0; i < offsets.length; i++) {
                    stream.beginText();
                    stream.newLineAtOffset(offsets[i], 700 - i * 22);
                    stream.showText("indented paragraph line " + (i + 1));
                    stream.endText();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.save(out);
            input = out.toByteArray();
        }
        List<String> seen = new ArrayList<>();
        TranslationClient recording =
                (segments, source, target) -> {
                    List<Segment> result = new ArrayList<>();
                    for (Segment segment : segments) {
                        seen.add(segment.text());
                        result.add(
                                new Segment(segment.id(), segment.text().toUpperCase(Locale.ROOT)));
                    }
                    return result;
                };
        PdfTranslationService service = new PdfTranslationService(recording, properties());
        service.translate(input, new TranslateOptions("auto", "de", Set.of(0), true));
        assertEquals(
                1,
                seen.size(),
                "lines with alternating indentation must stay one paragraph: " + seen);
        assertTrue(seen.get(0).contains("line 1") && seen.get(0).contains("line 3"), seen.get(0));
    }

    @Test
    void translatesToChineseWithSmallSubsetFont() throws IOException {
        byte[] input = singlePagePdf("Hello world");
        PdfTranslationService service = new PdfTranslationService(fakeClient(), properties());
        TranslationOutcome outcome =
                service.translate(input, new TranslateOptions("en", "zh-CN", Set.of(0), true));
        assertFalse(outcome.pdf().length > input.length + 200_000);
        try (PDDocument result = Loader.loadPDF(outcome.pdf())) {
            String text = new PDFTextStripper().getText(result);
            assertTrue(text.contains("译文"), "Chinese translation missing: " + text);
        }
    }

    @Test
    void enforcesMaxPagesOnByteEntryPoint() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            for (int i = 0; i < 2; i++) {
                PDPage page = new PDPage(PDRectangle.LETTER);
                document.addPage(page);
                try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                    stream.beginText();
                    stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    stream.newLineAtOffset(72, 700);
                    stream.showText("Page " + (i + 1) + " content here.");
                    stream.endText();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.save(out);
            input = out.toByteArray();
        }
        ApplicationProperties limited = properties();
        limited.getTranslation().setMaxPages(1);
        PdfTranslationService service = new PdfTranslationService(fakeClient(), limited);
        assertThrows(
                TranslationException.class,
                () ->
                        service.translate(
                                input, new TranslateOptions("auto", "de", Set.of(0, 1), true)));
    }

    @Test
    void doesNotMergeTwoColumnsBeneathFullWidthTitle() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.setFont(font, 12);
                stream.beginText();
                stream.newLineAtOffset(72, 720);
                stream.showText(
                        "Full width paper title spanning across both columns from left margin to right");
                stream.endText();
                for (int i = 0; i < 3; i++) {
                    stream.beginText();
                    stream.newLineAtOffset(72, 660 - i * 16);
                    stream.showText("Left column sentence line " + (i + 1));
                    stream.endText();
                    stream.beginText();
                    stream.newLineAtOffset(320, 660 - i * 16);
                    stream.showText("Right column sentence line " + (i + 1));
                    stream.endText();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.save(out);
            input = out.toByteArray();
        }
        List<String> seen = new ArrayList<>();
        TranslationClient recording =
                (segments, source, target) -> {
                    List<Segment> out = new ArrayList<>();
                    for (Segment segment : segments) {
                        seen.add(segment.text());
                        out.add(new Segment(segment.id(), segment.text().toUpperCase(Locale.ROOT)));
                    }
                    return out;
                };
        new PdfiumLayoutTranslator(
                        new TranslateOptions("en", "de", Set.of(0), true),
                        recording,
                        properties().getTranslation())
                .translate(input);
        assertTrue(
                seen.stream()
                        .noneMatch(s -> s.contains("Left column") && s.contains("Right column")),
                "left and right columns merged beneath full-width title: " + seen);
        assertTrue(
                seen.stream().anyMatch(s -> s.contains("Left column sentence line 1")),
                seen.toString());
        assertTrue(
                seen.stream().anyMatch(s -> s.contains("Right column sentence line 1")),
                seen.toString());
    }

    @Test
    void keepsFirstPassTranslationsWhenRetryBatchFails() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.setFont(font, 12);
                for (int i = 0; i < 2; i++) {
                    stream.beginText();
                    stream.newLineAtOffset(72, 700 - i * 60);
                    stream.showText("Paragraph number " + (i + 1) + " for partial retry test.");
                    stream.endText();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.save(out);
            input = out.toByteArray();
        }
        ApplicationProperties props = properties();
        props.getTranslation().setMaxBlocksPerRequest(2);
        AtomicInteger calls = new AtomicInteger();
        TranslationClient flaky =
                (segments, source, target) -> {
                    if (calls.incrementAndGet() == 1) {
                        Segment first = segments.get(0);
                        return List.of(
                                new Segment(first.id(), first.text().toUpperCase(Locale.ROOT)));
                    }
                    throw new TranslationException("retry unavailable");
                };
        TranslationOutcome outcome =
                new PdfTranslationService(flaky, props)
                        .translate(input, new TranslateOptions("en", "de", Set.of(0), true));
        assertTrue(outcome.report().blocksTranslated() >= 1);
        try (PDDocument result = Loader.loadPDF(outcome.pdf())) {
            String text = new PDFTextStripper().getText(result);
            assertTrue(text.contains("PARAGRAPH NUMBER 1"), text);
            assertTrue(text.contains("Paragraph number 2"), text);
        }
    }

    @Test
    void detectsNimbusAndComputerModernStyles() {
        DocumentFonts.Style nimbus = DocumentFonts.styleFor("NimbusRomNo9L-Regu", false, 4);
        assertEquals(DocumentFonts.Family.SERIF, nimbus.family());
        DocumentFonts.Style cmbx = DocumentFonts.styleFor("CMBX12", false, 0);
        assertEquals(DocumentFonts.Family.SERIF, cmbx.family());
        assertTrue(cmbx.bold());
        DocumentFonts.Style cmti = DocumentFonts.styleFor("CMTI10", false, 0);
        assertEquals(DocumentFonts.Family.SERIF, cmti.family());
        assertTrue(cmti.italic());
    }

    @Test
    void translatesLongProseWithInlineAssignmentWhilePreservingDisplayEquation() {
        assertTrue(FormulaDetector.isFormulaLine("E = mc^2", 0, 0));
        assertTrue(FormulaDetector.isFormulaLine("x = 1, y = 2 in the plane", 0, 0));
        assertFalse(
                FormulaDetector.isFormulaLine(
                        "We present a comprehensive analysis of a bright burst at redshift z = 2.22"
                                + " detected by multiple telescopes.",
                        0,
                        0));
        assertTrue(
                FormulaDetector.isFormulaLine(
                        "We present a comprehensive analysis of a bright burst at redshift z = 2.22"
                                + " with ∑ terms.",
                        0,
                        1));
    }

    @Test
    void keepsSingleLineCenteredTitleCenteredAndSplitsCjkHeadings() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            org.apache.pdfbox.pdmodel.font.PDType0Font cjkFont =
                    org.apache.pdfbox.pdmodel.font.PDType0Font.load(
                            document,
                            new java.io.ByteArrayInputStream(
                                    DocumentFonts.bundledFont("NotoSansSC-Regular.ttf")),
                            true);
            float pageW = PDRectangle.LETTER.getWidth();
            String title = "Long Centered Demonstration Title";
            float titleW = font.getStringWidth(title) / 1000f * 18f;
            float titleX = (pageW - titleW) / 2f;
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(font, 18);
                stream.newLineAtOffset(titleX, 720);
                stream.showText(title);
                stream.endText();
                stream.beginText();
                stream.setFont(cjkFont, 12);
                stream.newLineAtOffset(72, 640);
                stream.showText("1.5、Settings overview");
                stream.newLineAtOffset(0, -16);
                stream.showText("1.6、Network options");
                stream.endText();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.save(out);
            input = out.toByteArray();
        }
        List<String> seen = new ArrayList<>();
        TranslationClient client =
                (segments, src, tgt) -> {
                    List<Segment> out = new ArrayList<>();
                    for (Segment s : segments) {
                        seen.add(s.text());
                        String mapped =
                                s.text().contains("Centered")
                                        ? "Short Title"
                                        : s.text().toUpperCase(Locale.ROOT);
                        out.add(new Segment(s.id(), mapped));
                    }
                    return out;
                };
        TranslationOutcome outcome =
                new PdfTranslationService(client, properties())
                        .translate(input, new TranslateOptions("auto", "en", Set.of(0), true));
        assertTrue(
                seen.stream().anyMatch(s -> s.equals("1.5、Settings overview"))
                        && seen.stream().anyMatch(s -> s.equals("1.6、Network options")),
                "CJK full-width enumeration headings must split: " + seen);
        try (PDDocument result = Loader.loadPDF(outcome.pdf())) {
            List<Float> titleXs = new ArrayList<>();
            new org.apache.pdfbox.text.PDFTextStripper() {
                @Override
                protected void processTextPosition(org.apache.pdfbox.text.TextPosition text) {
                    if (text.getYDirAdj() < 100 && !text.getUnicode().isBlank()) {
                        titleXs.add(text.getXDirAdj());
                    }
                }
            }.getText(result);
            assertFalse(titleXs.isEmpty(), "translated title missing");
            float minX = titleXs.stream().min(Float::compare).orElse(0f);
            float maxX = titleXs.stream().max(Float::compare).orElse(0f);
            float center = (minX + maxX) / 2f;
            assertTrue(
                    Math.abs(center - PDRectangle.LETTER.getWidth() / 2f) < 12f,
                    "centered title drifted to center=" + center);
        }
    }

    @Test
    void keepsConsecutiveWideLinesGroupedWhenPageHasTableColumns() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (PDPageContentStream stream =
                    new PDPageContentStream(
                            document, page, PDPageContentStream.AppendMode.OVERWRITE, true, true)) {
                stream.beginText();
                stream.setFont(font, 11);
                stream.newLineAtOffset(72, 700);
                stream.showText("First line of a full-width paragraph that wraps across the page.");
                stream.newLineAtOffset(0, -15);
                stream.showText("Second line of the same full-width paragraph continues cleanly.");
                stream.newLineAtOffset(0, -15);
                stream.showText("Third line finishes the single body paragraph above the table.");
                stream.endText();
                stream.beginText();
                stream.setFont(font, 11);
                stream.newLineAtOffset(72, 560);
                stream.showText("Column A");
                stream.newLineAtOffset(240, 0);
                stream.showText("Column B");
                stream.newLineAtOffset(-240, -18);
                stream.showText("Value One");
                stream.newLineAtOffset(240, 0);
                stream.showText("Value Two");
                stream.endText();
            }
            input = save(document);
        }
        List<String> seen = new ArrayList<>();
        TranslationClient client =
                (segments, source, target) -> {
                    List<Segment> out = new ArrayList<>();
                    for (Segment s : segments) {
                        seen.add(s.text());
                        out.add(new Segment(s.id(), s.text().toUpperCase(Locale.ROOT)));
                    }
                    return out;
                };
        TranslationOutcome outcome =
                new PdfTranslationService(client, properties())
                        .translate(input, new TranslateOptions("en", "de", Set.of(0), true));
        assertTrue(outcome.report().blocksTranslated() >= 1);
        assertTrue(
                seen.stream()
                        .anyMatch(
                                s ->
                                        s.contains("First line")
                                                && s.contains("Second line")
                                                && s.contains("Third line")),
                "consecutive wide lines must stay in one paragraph: " + seen);
    }

    @Test
    void doesNotExpandSingleLineLabelOverAdjacentImageObstacle() throws IOException {
        byte[] input;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            BufferedImage icon = new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB);
            org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject pdIcon =
                    org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(
                            document, icon);
            try (PDPageContentStream stream =
                    new PDPageContentStream(
                            document, page, PDPageContentStream.AppendMode.OVERWRITE, true, true)) {
                stream.beginText();
                stream.setFont(font, 11);
                stream.newLineAtOffset(120, 700);
                stream.showText("Portal");
                stream.endText();
                stream.drawImage(pdIcon, 175, 692, 24, 24);
            }
            input = save(document);
        }
        TranslationClient client =
                (segments, source, target) ->
                        segments.stream()
                                .map(s -> new Segment(s.id(), "Very Long Portal Label Text"))
                                .toList();
        TranslationOutcome outcome =
                new PdfTranslationService(client, properties())
                        .translate(input, new TranslateOptions("en", "de", Set.of(0), true));
        try (PDDocument result = Loader.loadPDF(outcome.pdf())) {
            List<Float> xs = new ArrayList<>();
            new org.apache.pdfbox.text.PDFTextStripper() {
                @Override
                protected void processTextPosition(org.apache.pdfbox.text.TextPosition text) {
                    if (!text.getUnicode().isBlank()) {
                        xs.add(text.getXDirAdj() + text.getWidthDirAdj());
                    }
                }
            }.getText(result);
            float maxX = xs.stream().max(Float::compare).orElse(0f);
            assertTrue(
                    maxX <= 176f,
                    "translated label overlapped adjacent icon at x=175: maxX=" + maxX);
        }
    }

    private static byte[] save(PDDocument document) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        document.save(out);
        return out.toByteArray();
    }
}
