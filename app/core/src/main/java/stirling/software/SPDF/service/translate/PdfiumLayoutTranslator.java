package stirling.software.SPDF.service.translate;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import stirling.software.SPDF.service.translate.DocumentFonts.Style;
import stirling.software.SPDF.service.translate.TranslationClient.Segment;
import stirling.software.common.model.ApplicationProperties;
import stirling.software.jpdfium.PdfDocument;
import stirling.software.jpdfium.PdfPage;
import stirling.software.jpdfium.doc.PdfPageEditor;
import stirling.software.jpdfium.model.ShapedGlyph;
import stirling.software.jpdfium.panama.FontLib;
import stirling.software.jpdfium.panama.PageEditBindings;
import stirling.software.jpdfium.panama.Symbols;
import stirling.software.jpdfium.panama.TextPageBindings;

/**
 * Edits the PDF's existing text objects through PDFium instead of rewriting content streams: groups
 * text objects into lines and paragraphs, translates each paragraph, wraps the translation into the
 * original line slots, and emits replacement text with shared subset fonts. Anything it does not
 * understand raises {@link FallbackException} so the caller can use the PDFBox path unchanged.
 */
final class PdfiumLayoutTranslator {

    private static final int MAX_SEGMENT_CHARS = 1600;
    private static final int MIN_BATCH_CHARS = 400;
    private static final int MAX_OBJECT_SCAN = 200_000;
    private static final int MAX_IMAGE_OBJECTS = 400;
    private static final int MAX_FORM_DEPTH = 6;

    private static final MethodHandle GET_TEXT =
            Symbols.downcallOptional(
                    "FPDFTextObj_GetText",
                    java.lang.foreign.FunctionDescriptor.of(
                            JAVA_LONG, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG));
    private static final MethodHandle GET_FONT_SIZE =
            Symbols.downcallOptional(
                    "FPDFTextObj_GetFontSize",
                    java.lang.foreign.FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
    private static final MethodHandle GET_MATRIX =
            Symbols.downcallOptional(
                    "FPDFPageObj_GetMatrix",
                    java.lang.foreign.FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
    private static final MethodHandle SET_MATRIX =
            Symbols.downcallOptional(
                    "FPDFPageObj_SetMatrix",
                    java.lang.foreign.FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
    private static final MethodHandle GET_FILL =
            Symbols.downcallOptional(
                    "FPDFPageObj_GetFillColor",
                    java.lang.foreign.FunctionDescriptor.of(
                            JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
    private static final MethodHandle GET_RENDER_MODE =
            Symbols.downcallOptional(
                    "FPDFTextObj_GetTextRenderMode",
                    java.lang.foreign.FunctionDescriptor.of(JAVA_INT, ADDRESS));
    private static final MethodHandle SET_RENDER_MODE =
            Symbols.downcallOptional(
                    "FPDFTextObj_SetTextRenderMode",
                    java.lang.foreign.FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT));
    private static final MethodHandle CREATE_TEXT =
            Symbols.downcallOptional(
                    "FPDFPageObj_CreateTextObj",
                    java.lang.foreign.FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_FLOAT));
    private static final MethodHandle DESTROY_OBJECT =
            Symbols.downcallOptional(
                    "FPDFPageObj_Destroy", java.lang.foreign.FunctionDescriptor.ofVoid(ADDRESS));
    private static final MethodHandle GET_BOUNDS =
            Symbols.downcallOptional(
                    "FPDFPageObj_GetBounds",
                    java.lang.foreign.FunctionDescriptor.of(
                            JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
    private static final MethodHandle GET_FONT =
            Symbols.downcallOptional(
                    "FPDFTextObj_GetFont",
                    java.lang.foreign.FunctionDescriptor.of(ADDRESS, ADDRESS));
    private static final MethodHandle GET_FONT_NAME =
            Symbols.downcallOptional(
                    "FPDFFont_GetBaseFontName",
                    java.lang.foreign.FunctionDescriptor.of(
                            JAVA_LONG, ADDRESS, ADDRESS, JAVA_LONG));
    private static final MethodHandle GET_FONT_FLAGS =
            Symbols.downcallOptional(
                    "FPDFFont_GetFlags",
                    java.lang.foreign.FunctionDescriptor.of(JAVA_INT, ADDRESS));
    private static final MethodHandle GET_FONT_WEIGHT =
            Symbols.downcallOptional(
                    "FPDFFont_GetWeight",
                    java.lang.foreign.FunctionDescriptor.of(JAVA_INT, ADDRESS));
    private static final MethodHandle HAS_UNICODE_MAP_ERROR =
            Symbols.downcallOptional(
                    "FPDFText_HasUnicodeMapError",
                    java.lang.foreign.FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
    private static final MethodHandle GET_TEXT_OBJECT =
            Symbols.downcallOptional(
                    "FPDFText_GetTextObject",
                    java.lang.foreign.FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT));
    private static final MethodHandle GET_UNICODE =
            Symbols.downcallOptional(
                    "FPDFText_GetUnicode",
                    java.lang.foreign.FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
    private static final MethodHandle COUNT_TEXT_CHARS = TextPageBindings.FPDFText_CountChars;
    private static final MethodHandle GET_PAGE_MEDIABOX =
            Symbols.downcallOptional(
                    "FPDFPage_GetMediaBox",
                    java.lang.foreign.FunctionDescriptor.of(
                            JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
    private static final MethodHandle GET_CHAR_BOX = TextPageBindings.FPDFText_GetCharBox;
    private static final StructLayout MATRIX_LAYOUT =
            MemoryLayout.structLayout(
                    JAVA_FLOAT.withName("a"),
                    JAVA_FLOAT.withName("b"),
                    JAVA_FLOAT.withName("c"),
                    JAVA_FLOAT.withName("d"),
                    JAVA_FLOAT.withName("e"),
                    JAVA_FLOAT.withName("f"));

    static final class FallbackException extends RuntimeException {
        FallbackException(String message) {
            super(message);
        }

        FallbackException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private record Span(String font, String text) {}

    private record OutLine(List<Span> spans, float x, float baseline, float scaleX) {}

    private record Token(String text, boolean space) {}

    private record TextObj(
            int index,
            String text,
            String rawText,
            float fontSize,
            float[] matrix,
            float[] bounds,
            int r,
            int g,
            int b,
            int a,
            int renderMode,
            Style style,
            String fontName,
            boolean mathFont,
            boolean monoFont,
            boolean protectedFont) {}

    private record PageGeometry(
            List<TextObj> objects,
            List<float[]> rotatedBoxes,
            List<float[]> obstacleBoxes,
            List<float[]> verticalBarriers,
            List<float[]> horizontalBarriers) {}

    private static final class Line {
        List<TextObj> objs = new ArrayList<>();
        String text;
        float x0;
        float x1;
        float baseline;
        float fontSize;
        int r;
        int g;
        int b;
        int a;
        int renderMode;
        Style style;
    }

    private static final class Paragraph {
        int page;
        List<Line> lines = new ArrayList<>();
        String text;
        List<String> fonts;
        float fontSize;
        float fitWidth;
        int r;
        int g;
        int b;
        int a = 255;
        List<OutLine> outLines = new ArrayList<>();
    }

    private final TranslateOptions options;
    private final TranslationClient translationClient;
    private final ApplicationProperties.Translation config;
    private final Map<String, Map<String, Float>> widthCache = new HashMap<>();
    private final Map<String, Map<Integer, Boolean>> coverageCache = new HashMap<>();
    private final Map<String, MemorySegment> fontHandles = new LinkedHashMap<>();
    private int totalParagraphs;
    private int translatedParagraphs;
    private int skippedParagraphs;

    PdfiumLayoutTranslator(
            TranslateOptions options,
            TranslationClient translationClient,
            ApplicationProperties.Translation config) {
        this.options = options;
        this.translationClient = translationClient;
        this.config = config;
    }

    TranslationOutcome translate(byte[] inputBytes) {
        if (targetNeedsShaping(options.targetLanguage())) {
            throw new FallbackException("target script needs shaping");
        }
        int maxPages = Math.max(1, config.getMaxPages());
        if (options.pages().size() > maxPages) {
            throw new TranslationException(
                    "Page selection has "
                            + options.pages().size()
                            + " pages, above the configured limit of "
                            + maxPages
                            + " (translation.maxPages).");
        }
        long layoutStart = System.nanoTime();
        long scanMicros;
        try (PdfDocument document = PdfDocument.open(inputBytes)) {
            int pageCount = document.pageCount();
            List<Integer> selectedPages = new ArrayList<>(options.pages());
            Collections.sort(selectedPages);
            for (int page : selectedPages) {
                if (page < 0 || page >= pageCount) {
                    throw new FallbackException("page index outside document: " + page);
                }
            }
            Map<Integer, List<Paragraph>> paragraphsByPage = new LinkedHashMap<>();
            Map<Integer, List<Line>> linesByPage = new LinkedHashMap<>();
            Map<Integer, List<TextObj>> objectsByPage = new LinkedHashMap<>();
            Map<Integer, List<float[]>> rotatedBoxesByPage = new LinkedHashMap<>();
            Map<Integer, List<float[]>> obstacleBoxesByPage = new LinkedHashMap<>();
            Map<Integer, Float> pageWidths = new HashMap<>();
            List<Paragraph> allParagraphs = new ArrayList<>();
            for (int pageIndex : selectedPages) {
                try (PdfPage page = document.page(pageIndex)) {
                    float[] pageBox = readPageBox(page.rawHandle());
                    float pageArea =
                            pageBox == null
                                    ? 0f
                                    : Math.max(
                                            0f,
                                            (pageBox[2] - pageBox[0]) * (pageBox[3] - pageBox[1]));
                    if (pageBox != null) {
                        pageWidths.put(pageIndex, pageBox[2] - pageBox[0]);
                    }
                    PageGeometry geometry = readObjects(page, pageArea);
                    objectsByPage.put(pageIndex, geometry.objects());
                    rotatedBoxesByPage.put(pageIndex, geometry.rotatedBoxes());
                    obstacleBoxesByPage.put(pageIndex, geometry.obstacleBoxes());
                    List<Line> lines =
                            buildLines(
                                    geometry.objects(),
                                    geometry.verticalBarriers(),
                                    options.preserveFormulas());
                    linesByPage.put(pageIndex, lines);
                    List<Paragraph> paragraphs =
                            buildParagraphs(
                                    pageIndex,
                                    lines,
                                    geometry.obstacleBoxes(),
                                    geometry.verticalBarriers(),
                                    geometry.horizontalBarriers());
                    paragraphsByPage.put(pageIndex, paragraphs);
                    allParagraphs.addAll(paragraphs);
                } catch (FallbackException e) {
                    throw e;
                } catch (Throwable t) {
                    throw new FallbackException("page scan failed: " + t, t);
                }
            }
            scanMicros = Math.max(0, (System.nanoTime() - layoutStart) / 1_000);
            totalParagraphs = allParagraphs.size();

            long modelStart = System.nanoTime();
            Map<String, String> translations = translateParagraphs(allParagraphs);
            long modelMicros = Math.max(0, (System.nanoTime() - modelStart) / 1_000);

            long typesetStart = System.nanoTime();
            for (Paragraph paragraph : allParagraphs) {
                String translated = translations.get(paragraph.text);
                if (translated == null || translated.isBlank()) {
                    skippedParagraphs++;
                    continue;
                }
                if (!prepareParagraph(
                        paragraph, translated, pageWidths.getOrDefault(paragraph.page, 0f))) {
                    skippedParagraphs++;
                }
            }
            resolveOutputCollisions(
                    allParagraphs,
                    linesByPage,
                    objectsByPage,
                    rotatedBoxesByPage,
                    obstacleBoxesByPage,
                    translations,
                    pageWidths);
            revertPartiallyEditedSplitObjects(paragraphsByPage, objectsByPage);
            List<Paragraph> edited =
                    allParagraphs.stream().filter(p -> !p.outLines.isEmpty()).toList();
            if (edited.isEmpty()) {
                return outcome(
                        inputBytes,
                        selectedPages.size(),
                        0,
                        0,
                        totalParagraphs,
                        modelMicros,
                        0,
                        scanMicros);
            }

            MemorySegment rawDocument = document.rawHandle();
            loadSubsetFonts(rawDocument, edited);
            int pagesTranslated = 0;
            Map<Integer, Integer> expectedCharsByPage = new LinkedHashMap<>();
            try {
                for (int pageIndex : selectedPages) {
                    List<Paragraph> pageParagraphs =
                            paragraphsByPage.getOrDefault(pageIndex, List.of()).stream()
                                    .filter(p -> !p.outLines.isEmpty())
                                    .toList();
                    if (pageParagraphs.isEmpty()) {
                        continue;
                    }
                    expectedCharsByPage.put(
                            pageIndex,
                            expectedOnPageChars(
                                    objectsByPage.getOrDefault(pageIndex, List.of()),
                                    pageParagraphs));
                    applyPageEdits(document, pageIndex, pageParagraphs);
                    pagesTranslated++;
                }
                byte[] output = document.saveBytes();
                validateOutput(output, pageCount, expectedCharsByPage);
                long typesetMicros = Math.max(0, (System.nanoTime() - typesetStart) / 1_000);
                return new TranslationOutcome(
                        output,
                        new TranslationReport(
                                selectedPages.size(),
                                pagesTranslated,
                                translatedParagraphs,
                                totalParagraphs - translatedParagraphs,
                                lastRequests.get(),
                                lastFailures.get(),
                                scanMicros,
                                modelMicros,
                                typesetMicros));
            } finally {
                closeFonts();
            }
        } catch (TranslationException e) {
            throw e;
        } catch (FallbackException e) {
            throw e;
        } catch (Exception e) {
            throw new FallbackException("PDFium translation failed: " + e, e);
        }
    }

    private final AtomicInteger lastRequests = new AtomicInteger();
    private final AtomicInteger lastFailures = new AtomicInteger();

    private TranslationOutcome outcome(
            byte[] pdf,
            int pagesSelected,
            int pagesTranslated,
            int blocksTranslated,
            int blocksSkipped,
            long modelMicros,
            long typesetMicros,
            long layoutMicros) {
        return new TranslationOutcome(
                pdf,
                new TranslationReport(
                        pagesSelected,
                        pagesTranslated,
                        blocksTranslated,
                        blocksSkipped,
                        lastRequests.get(),
                        lastFailures.get(),
                        layoutMicros,
                        modelMicros,
                        typesetMicros));
    }

    private static int expectedOnPageChars(List<TextObj> allObjects, List<Paragraph> edited) {
        Set<TextObj> replaced =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        int emitted = 0;
        for (Paragraph paragraph : edited) {
            for (Line line : paragraph.lines) {
                replaced.addAll(line.objs);
            }
            for (OutLine line : paragraph.outLines) {
                for (Span span : line.spans()) {
                    emitted += countNonWhitespace(span.text());
                }
            }
        }
        int kept = 0;
        for (TextObj obj : allObjects) {
            if (!replaced.contains(obj)) {
                kept += countNonWhitespace(obj.text());
            }
        }
        return kept + emitted;
    }

    private static int countNonWhitespace(String text) {
        int count = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp)) {
                count++;
            }
            i += Character.charCount(cp);
        }
        return count;
    }

    private void validateOutput(
            byte[] output, int expectedPages, Map<Integer, Integer> expectedCharsByPage) {
        try (PdfDocument check = PdfDocument.open(output)) {
            if (check.pageCount() != expectedPages) {
                throw new FallbackException(
                        "PDFium output page count changed from "
                                + expectedPages
                                + " to "
                                + check.pageCount());
            }
            // Regenerating a page with inline images inside marked content can make PDFium leave a
            // scaled CTM active across newly inserted text objects, pushing them thousands of
            // points off-page while still reporting a valid page count.
            for (Map.Entry<Integer, Integer> entry : expectedCharsByPage.entrySet()) {
                int expected = entry.getValue();
                if (expected < 20) {
                    continue;
                }
                int pageIndex = entry.getKey();
                try (PdfPage page = check.page(pageIndex)) {
                    int onPage = countOnPageChars(page.rawHandle());
                    if (onPage >= 0 && onPage * 2 < expected) {
                        throw new FallbackException(
                                "PDFium output displaced or dropped text on page "
                                        + pageIndex
                                        + " ("
                                        + onPage
                                        + "/"
                                        + expected
                                        + " chars on page)");
                    }
                }
            }
        } catch (FallbackException e) {
            throw e;
        } catch (Throwable t) {
            throw new FallbackException("PDFium output could not be reopened", t);
        }
    }

    private static int countOnPageChars(MemorySegment rawPage) throws Throwable {
        if (COUNT_TEXT_CHARS == null) {
            return -1;
        }
        float[] box = readPageBox(rawPage);
        if (box == null) {
            return -1;
        }
        float minX = box[0] - 20f;
        float minY = box[1] - 20f;
        float maxX = box[2] + 20f;
        float maxY = box[3] + 20f;
        MemorySegment textPage =
                (MemorySegment) TextPageBindings.FPDFText_LoadPage.invokeExact(rawPage);
        if (textPage == null || textPage.equals(MemorySegment.NULL)) {
            return -1;
        }
        try {
            int total = (int) COUNT_TEXT_CHARS.invokeExact(textPage);
            if (GET_CHAR_BOX == null) {
                return total;
            }
            int inside = 0;
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment left = arena.allocate(java.lang.foreign.ValueLayout.JAVA_DOUBLE);
                MemorySegment right = arena.allocate(java.lang.foreign.ValueLayout.JAVA_DOUBLE);
                MemorySegment bottom = arena.allocate(java.lang.foreign.ValueLayout.JAVA_DOUBLE);
                MemorySegment top = arena.allocate(java.lang.foreign.ValueLayout.JAVA_DOUBLE);
                for (int i = 0; i < total; i++) {
                    int ok = (int) GET_CHAR_BOX.invokeExact(textPage, i, left, right, bottom, top);
                    if (ok == 0) {
                        continue;
                    }
                    double l = left.get(java.lang.foreign.ValueLayout.JAVA_DOUBLE, 0);
                    double r = right.get(java.lang.foreign.ValueLayout.JAVA_DOUBLE, 0);
                    double b = bottom.get(java.lang.foreign.ValueLayout.JAVA_DOUBLE, 0);
                    double t = top.get(java.lang.foreign.ValueLayout.JAVA_DOUBLE, 0);
                    if (r - l <= 0.0 || t - b <= 0.0) {
                        continue;
                    }
                    if (r >= minX && l <= maxX && t >= minY && b <= maxY) {
                        inside++;
                    }
                }
            }
            return inside;
        } finally {
            TextPageBindings.FPDFText_ClosePage.invokeExact(textPage);
        }
    }

    private static float[] readPageBox(MemorySegment rawPage) throws Throwable {
        if (GET_PAGE_MEDIABOX == null) {
            return null;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment l = arena.allocate(JAVA_FLOAT);
            MemorySegment b = arena.allocate(JAVA_FLOAT);
            MemorySegment r = arena.allocate(JAVA_FLOAT);
            MemorySegment t = arena.allocate(JAVA_FLOAT);
            int ok = (int) GET_PAGE_MEDIABOX.invokeExact(rawPage, l, b, r, t);
            if (ok == 0) {
                return null;
            }
            float x0 = l.get(JAVA_FLOAT, 0);
            float y0 = b.get(JAVA_FLOAT, 0);
            float x1 = r.get(JAVA_FLOAT, 0);
            float y1 = t.get(JAVA_FLOAT, 0);
            return new float[] {
                Math.min(x0, x1), Math.min(y0, y1), Math.max(x0, x1), Math.max(y0, y1)
            };
        }
    }

    private void closeFonts() {
        for (MemorySegment font : fontHandles.values()) {
            try {
                PdfPageEditor.closeFont(font);
            } catch (Throwable ignored) {
                // best effort; document teardown owns any remaining native references
            }
        }
        fontHandles.clear();
    }

    private Map<String, String> translateParagraphs(List<Paragraph> paragraphs) {
        Map<String, List<String>> chunkIdsByText = new LinkedHashMap<>();
        List<Segment> segments = new ArrayList<>();
        int nextId = 0;
        for (Paragraph paragraph : paragraphs) {
            String text = paragraph.text;
            if (text == null || text.isBlank()) {
                continue;
            }
            List<String> ids = chunkIdsByText.get(text);
            if (ids == null) {
                ids = new ArrayList<>();
                for (String chunk : chunkText(text)) {
                    String id = "s" + nextId++;
                    ids.add(id);
                    segments.add(new Segment(id, chunk));
                }
                chunkIdsByText.put(text, ids);
            }
        }
        if (segments.isEmpty()) {
            return Map.of();
        }
        int concurrency = Math.max(1, config.getConcurrency());
        int maxBatchBlocks = Math.max(1, config.getMaxBlocksPerRequest());
        int maxBatchChars = Math.max(MIN_BATCH_CHARS, config.getMaxCharactersPerRequest());
        lastRequests.set(0);
        lastFailures.set(0);
        Map<String, String> translations =
                runBatches(
                        batch(segments, maxBatchBlocks, maxBatchChars),
                        concurrency,
                        options.sourceLanguage(),
                        options.targetLanguage(),
                        true);
        List<Segment> missing = new ArrayList<>();
        for (Segment segment : segments) {
            if (!translations.containsKey(segment.id())) {
                missing.add(segment);
            }
        }
        if (!missing.isEmpty()) {
            Map<String, String> retried =
                    runBatches(
                            batch(missing, maxBatchBlocks, maxBatchChars),
                            concurrency,
                            options.sourceLanguage(),
                            options.targetLanguage(),
                            false);
            translations.putAll(retried);
        }
        Map<String, String> byText = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : chunkIdsByText.entrySet()) {
            List<String> parts = new ArrayList<>();
            boolean complete = true;
            for (String id : entry.getValue()) {
                String part = translations.get(id);
                if (part == null || part.isBlank()) {
                    complete = false;
                    break;
                }
                parts.add(part);
            }
            if (complete) {
                byText.put(entry.getKey(), joinChunks(parts));
            }
        }
        return byText;
    }

    private Map<String, String> runBatches(
            List<List<Segment>> batches,
            int concurrency,
            String source,
            String target,
            boolean throwIfEmpty) {
        if (batches.isEmpty()) {
            return new HashMap<>();
        }
        Map<String, String> translations = new HashMap<>();
        Throwable firstError = null;
        Semaphore semaphore = new Semaphore(concurrency);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<List<Segment>>> futures = new ArrayList<>(batches.size());
            for (List<Segment> batch : batches) {
                futures.add(
                        executor.submit(
                                () -> {
                                    semaphore.acquire();
                                    try {
                                        return translationClient.translate(batch, source, target);
                                    } finally {
                                        semaphore.release();
                                    }
                                }));
            }
            for (Future<List<Segment>> future : futures) {
                lastRequests.incrementAndGet();
                try {
                    for (Segment segment : future.get()) {
                        translations.put(segment.id(), segment.text());
                    }
                } catch (ExecutionException e) {
                    lastFailures.incrementAndGet();
                    if (firstError == null) {
                        firstError = e.getCause() == null ? e : e.getCause();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    lastFailures.incrementAndGet();
                    if (firstError == null) {
                        firstError = e;
                    }
                    break;
                }
            }
        } finally {
            executor.shutdownNow();
        }
        if (throwIfEmpty && translations.isEmpty()) {
            String detail =
                    firstError == null
                            ? "no translated segments were returned"
                            : firstError.getMessage();
            throw new TranslationException("Translation failed: " + detail, firstError);
        }
        return translations;
    }

    private void applyPageEdits(PdfDocument document, int pageIndex, List<Paragraph> paragraphs) {
        try (PdfPage page = document.page(pageIndex)) {
            MemorySegment rawPage = page.rawHandle();
            Map<Integer, MemorySegment> oldByIndex = new HashMap<>();
            MemorySegment textPage =
                    (MemorySegment) TextPageBindings.FPDFText_LoadPage.invokeExact(rawPage);
            try {
                for (Paragraph paragraph : paragraphs) {
                    for (Line line : paragraph.lines) {
                        for (TextObj object : line.objs) {
                            MemorySegment obj = PdfPageEditor.getObject(rawPage, object.index());
                            if (obj == null
                                    || obj.equals(MemorySegment.NULL)
                                    || PdfPageEditor.getObjectType(obj)
                                            != PdfPageEditor.PAGEOBJ_TEXT) {
                                throw new FallbackException("page object changed during scan");
                            }
                            String current = readText(obj, textPage);
                            if (current == null
                                    || !current.replace("\u0000", "").equals(object.rawText())) {
                                throw new FallbackException("page text changed during scan");
                            }
                            oldByIndex.put(object.index(), obj);
                        }
                    }
                }
            } finally {
                TextPageBindings.FPDFText_ClosePage.invokeExact(textPage);
            }
            List<MemorySegment> created = new ArrayList<>();
            MemorySegment rawDocument = document.rawHandle();
            boolean failed = false;
            for (Paragraph paragraph : paragraphs) {
                Line firstLine = paragraph.lines.get(0);
                for (OutLine line : paragraph.outLines) {
                    float offset = 0f;
                    for (Span span : line.spans()) {
                        MemorySegment font = fontHandles.get(span.font());
                        if (font == null) {
                            failed = true;
                            break;
                        }
                        float em = measure(span.font(), span.text());
                        float sx = line.scaleX();
                        float glyphWidth = em * paragraph.fontSize * sx;
                        MemorySegment newObject =
                                (MemorySegment)
                                        CREATE_TEXT.invokeExact(
                                                rawDocument, font, paragraph.fontSize);
                        if (newObject == null || newObject.equals(MemorySegment.NULL)) {
                            failed = true;
                            break;
                        }
                        int set;
                        try (Arena arena = Arena.ofConfined()) {
                            byte[] utf16 = span.text().getBytes(StandardCharsets.UTF_16LE);
                            MemorySegment buf = arena.allocate(utf16.length + 2L);
                            MemorySegment.copy(
                                    MemorySegment.ofArray(utf16), 0, buf, 0, utf16.length);
                            buf.set(JAVA_SHORT, utf16.length, (short) 0);
                            set =
                                    (int)
                                            PageEditBindings.FPDFText_SetText.invokeExact(
                                                    newObject, buf);
                        }
                        if (set == 0) {
                            DESTROY_OBJECT.invokeExact(newObject);
                            failed = true;
                            break;
                        }
                        PdfPageEditor.setFillColor(
                                newObject, paragraph.r, paragraph.g, paragraph.b, paragraph.a);
                        if (firstLine.renderMode != 0 && SET_RENDER_MODE != null) {
                            try {
                                SET_RENDER_MODE.invokeExact(newObject, firstLine.renderMode);
                            } catch (Throwable ignored) {
                                // non-fatal: fill-only rendering is still usable
                            }
                        }
                        int sm;
                        try (Arena arena = Arena.ofConfined()) {
                            MemorySegment matrix = arena.allocate(MATRIX_LAYOUT);
                            float[] values = {sx, 0f, 0f, 1f, line.x() + offset, line.baseline()};
                            for (int i = 0; i < values.length; i++) {
                                matrix.set(JAVA_FLOAT, i * 4L, values[i]);
                            }
                            sm = (int) SET_MATRIX.invokeExact(newObject, matrix);
                        }
                        if (sm == 0) {
                            DESTROY_OBJECT.invokeExact(newObject);
                            failed = true;
                            break;
                        }
                        created.add(newObject);
                        offset += glyphWidth;
                    }
                    if (failed) {
                        break;
                    }
                }
                if (failed) {
                    break;
                }
            }
            if (failed) {
                for (MemorySegment object : created) {
                    DESTROY_OBJECT.invokeExact(object);
                }
                throw new FallbackException(
                        "could not create replacement text on page " + pageIndex);
            }
            for (MemorySegment old : oldByIndex.values()) {
                PdfPageEditor.removeObject(rawPage, old);
                DESTROY_OBJECT.invokeExact(old);
            }
            for (MemorySegment object : created) {
                PdfPageEditor.insertObject(rawPage, object);
            }
            if (!created.isEmpty() && !PdfPageEditor.generateContent(rawPage)) {
                throw new FallbackException(
                        "PDFium content generation failed on page " + pageIndex);
            }
        } catch (FallbackException e) {
            throw e;
        } catch (Throwable t) {
            throw new FallbackException("PDFium edit failed on page " + pageIndex + ": " + t, t);
        }
    }

    // ---- scanning -------------------------------------------------------

    private PageGeometry readObjects(PdfPage page, float pageArea) throws Throwable {
        MemorySegment rawPage = page.rawHandle();
        // Cheap preflight: pages with hundreds of image objects are PDFium inline-image / scan
        // pages whose content regeneration explodes. PDFBox preserves those streams instead.
        int objectCount = PdfPageEditor.countObjects(rawPage);
        if (objectCount > MAX_OBJECT_SCAN) {
            throw new FallbackException("too many page objects: " + objectCount);
        }
        int images = 0;
        List<float[]> obstacleBoxes = new ArrayList<>();
        List<float[]> verticalBarriers = new ArrayList<>();
        List<float[]> horizontalBarriers = new ArrayList<>();
        for (int i = 0; i < objectCount; i++) {
            MemorySegment object = PdfPageEditor.getObject(rawPage, i);
            if (object == null || object.equals(MemorySegment.NULL)) {
                continue;
            }
            int type = PdfPageEditor.getObjectType(object);
            if (type == PdfPageEditor.PAGEOBJ_IMAGE && ++images > MAX_IMAGE_OBJECTS) {
                throw new FallbackException("inline-image heavy page");
            }
            if (type == PdfPageEditor.PAGEOBJ_FORM && formHasText(object, 0)) {
                throw new FallbackException("text inside form XObject");
            }
            if (type == PdfPageEditor.PAGEOBJ_IMAGE || type == PdfPageEditor.PAGEOBJ_FORM) {
                float[] bounds = readBounds(object);
                if (bounds != null && bounds[2] > bounds[0] && bounds[3] > bounds[1]) {
                    float area = (bounds[2] - bounds[0]) * (bounds[3] - bounds[1]);
                    if (pageArea <= 0f || area < 0.50f * pageArea) {
                        obstacleBoxes.add(bounds);
                    }
                }
            } else if (type == PdfPageEditor.PAGEOBJ_PATH) {
                float[] bounds = readBounds(object);
                if (bounds != null) {
                    float width = bounds[2] - bounds[0];
                    float height = bounds[3] - bounds[1];
                    if (width <= 4f && height >= 8f) {
                        verticalBarriers.add(bounds);
                    } else if (height <= 4f && width >= 20f) {
                        horizontalBarriers.add(bounds);
                    }
                }
            }
        }
        List<TextObj> result = new ArrayList<>();
        List<float[]> rotatedBoxes = new ArrayList<>();
        MemorySegment textPage =
                (MemorySegment) TextPageBindings.FPDFText_LoadPage.invokeExact(rawPage);
        try {
            if (HAS_UNICODE_MAP_ERROR != null && COUNT_TEXT_CHARS != null) {
                int chars = (int) COUNT_TEXT_CHARS.invokeExact(textPage);
                for (int i = 0; i < chars; i++) {
                    int error = (int) HAS_UNICODE_MAP_ERROR.invokeExact(textPage, i);
                    if (error != 0) {
                        throw new FallbackException("text has an unmapped character");
                    }
                }
            }
            Map<Long, List<CharSlice>> charsByObject = indexCharsByObject(textPage);
            for (int i = 0; i < objectCount; i++) {
                MemorySegment object = PdfPageEditor.getObject(rawPage, i);
                if (object == null
                        || object.equals(MemorySegment.NULL)
                        || PdfPageEditor.getObjectType(object) != PdfPageEditor.PAGEOBJ_TEXT) {
                    continue;
                }
                int rm = GET_RENDER_MODE != null ? (int) GET_RENDER_MODE.invokeExact(object) : 0;
                if (rm == 3 || rm == 7) {
                    continue;
                }
                String text = readText(object, textPage);
                if (text == null) {
                    continue;
                }
                text = text.replace("\u0000", "");
                if (text.trim().isEmpty()) {
                    continue;
                }
                float[] matrix = readMatrix(object);
                float[] bounds = readBounds(object);
                if (!upright(matrix)) {
                    if (bounds != null && bounds[2] > bounds[0] && bounds[3] > bounds[1]) {
                        rotatedBoxes.add(bounds);
                    }
                    continue;
                }
                if (bounds == null || bounds[2] - bounds[0] <= 0) {
                    continue;
                }
                float scale = Math.abs(matrix[3]);
                float fontSize = readFontSize(object) * scale;
                int[] fill = readFill(object);
                MemorySegment font = (MemorySegment) GET_FONT.invokeExact(object);
                String name = "";
                int flags = 0;
                int weight = 400;
                if (font != null && !font.equals(MemorySegment.NULL)) {
                    name = readFontName(font);
                    // PDFium returns -1 when flags or weight are absent; leaving -1 unguarded sets
                    // every descriptor bit (mono | serif | italic | bold).
                    if (GET_FONT_FLAGS != null) {
                        int rawFlags = (int) GET_FONT_FLAGS.invokeExact(font);
                        flags = rawFlags < 0 ? 0 : rawFlags;
                    }
                    if (GET_FONT_WEIGHT != null) {
                        int rawWeight = (int) GET_FONT_WEIGHT.invokeExact(font);
                        weight = rawWeight < 0 ? 400 : rawWeight;
                    }
                }
                Style style = DocumentFonts.styleFor(name, weight >= 600, flags);
                List<TextObj> split =
                        splitWideGapTextObj(
                                i,
                                text,
                                fontSize,
                                matrix,
                                bounds,
                                fill,
                                rm,
                                style,
                                name,
                                charsByObject.get(object.address()),
                                verticalBarriers);
                result.addAll(split);
            }
        } finally {
            TextPageBindings.FPDFText_ClosePage.invokeExact(textPage);
        }
        return new PageGeometry(
                result, rotatedBoxes, obstacleBoxes, verticalBarriers, horizontalBarriers);
    }

    private record CharSlice(int codePoint, float x0, float y0, float x1, float y1) {}

    private static Map<Long, List<CharSlice>> indexCharsByObject(MemorySegment textPage)
            throws Throwable {
        if (GET_TEXT_OBJECT == null
                || GET_UNICODE == null
                || GET_CHAR_BOX == null
                || COUNT_TEXT_CHARS == null) {
            return Map.of();
        }
        int total = (int) COUNT_TEXT_CHARS.invokeExact(textPage);
        if (total <= 0) {
            return Map.of();
        }
        Map<Long, List<CharSlice>> byObject = new HashMap<>();
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment left = arena.allocate(java.lang.foreign.ValueLayout.JAVA_DOUBLE);
            MemorySegment right = arena.allocate(java.lang.foreign.ValueLayout.JAVA_DOUBLE);
            MemorySegment bottom = arena.allocate(java.lang.foreign.ValueLayout.JAVA_DOUBLE);
            MemorySegment top = arena.allocate(java.lang.foreign.ValueLayout.JAVA_DOUBLE);
            for (int i = 0; i < total; i++) {
                MemorySegment obj = (MemorySegment) GET_TEXT_OBJECT.invokeExact(textPage, i);
                if (obj == null || obj.equals(MemorySegment.NULL)) {
                    continue;
                }
                int cp = (int) GET_UNICODE.invokeExact(textPage, i);
                if (cp <= 0) {
                    continue;
                }
                int ok = (int) GET_CHAR_BOX.invokeExact(textPage, i, left, right, bottom, top);
                if (ok == 0) {
                    continue;
                }
                float x0 = (float) left.get(java.lang.foreign.ValueLayout.JAVA_DOUBLE, 0);
                float x1 = (float) right.get(java.lang.foreign.ValueLayout.JAVA_DOUBLE, 0);
                float y0 = (float) bottom.get(java.lang.foreign.ValueLayout.JAVA_DOUBLE, 0);
                float y1 = (float) top.get(java.lang.foreign.ValueLayout.JAVA_DOUBLE, 0);
                byObject.computeIfAbsent(obj.address(), k -> new ArrayList<>())
                        .add(
                                new CharSlice(
                                        cp,
                                        Math.min(x0, x1),
                                        Math.min(y0, y1),
                                        Math.max(x0, x1),
                                        Math.max(y0, y1)));
            }
        }
        return byObject;
    }

    private static List<TextObj> splitWideGapTextObj(
            int index,
            String rawText,
            float fontSize,
            float[] matrix,
            float[] bounds,
            int[] fill,
            int rm,
            Style style,
            String fontName,
            List<CharSlice> chars,
            List<float[]> verticalBarriers) {
        TextObj whole =
                new TextObj(
                        index,
                        rawText,
                        rawText,
                        fontSize,
                        matrix,
                        bounds,
                        fill[0],
                        fill[1],
                        fill[2],
                        fill[3],
                        rm,
                        style,
                        fontName,
                        FormulaDetector.isMathFont(fontName),
                        FormulaDetector.isMonospaceFont(fontName),
                        FormulaDetector.isProtectedFont(fontName));
        if (chars == null || chars.size() < 2) {
            return List.of(whole);
        }
        float splitThreshold = Math.max(16f, 2.2f * Math.max(1f, fontSize));
        List<List<CharSlice>> groups = new ArrayList<>();
        List<CharSlice> current = new ArrayList<>();
        float prevRight = Float.NaN;
        float prevMinY = Float.MAX_VALUE;
        float prevMaxY = -Float.MAX_VALUE;
        for (CharSlice ch : chars) {
            boolean isWs =
                    Character.isWhitespace(ch.codePoint()) || Character.isSpaceChar(ch.codePoint());
            if (!isWs && ch.x1() > ch.x0() && !Float.isNaN(prevRight)) {
                float gap = ch.x0() - prevRight;
                boolean wideGap = gap >= splitThreshold;
                boolean barrier =
                        gap > 0.5f
                                && crossesVerticalBarrier(
                                        prevRight,
                                        ch.x0(),
                                        Math.min(prevMinY, ch.y0()),
                                        Math.max(prevMaxY, ch.y1()),
                                        verticalBarriers);
                if ((wideGap || barrier) && !current.isEmpty()) {
                    groups.add(current);
                    current = new ArrayList<>();
                    prevMinY = Float.MAX_VALUE;
                    prevMaxY = -Float.MAX_VALUE;
                }
            }
            current.add(ch);
            if (!isWs && ch.x1() > ch.x0()) {
                prevRight = ch.x1();
                prevMinY = Math.min(prevMinY, ch.y0());
                prevMaxY = Math.max(prevMaxY, ch.y1());
            }
        }
        if (!current.isEmpty()) {
            groups.add(current);
        }
        if (groups.size() <= 1) {
            return List.of(whole);
        }
        List<TextObj> slices = new ArrayList<>(groups.size());
        for (List<CharSlice> group : groups) {
            StringBuilder text = new StringBuilder();
            float gx0 = Float.MAX_VALUE;
            float gy0 = Float.MAX_VALUE;
            float gx1 = -Float.MAX_VALUE;
            float gy1 = -Float.MAX_VALUE;
            for (CharSlice ch : group) {
                text.appendCodePoint(ch.codePoint());
                boolean isWs =
                        Character.isWhitespace(ch.codePoint())
                                || Character.isSpaceChar(ch.codePoint());
                if (!isWs && ch.x1() > ch.x0()) {
                    gx0 = Math.min(gx0, ch.x0());
                    gy0 = Math.min(gy0, ch.y0());
                    gx1 = Math.max(gx1, ch.x1());
                    gy1 = Math.max(gy1, ch.y1());
                }
            }
            String trimmed = text.toString().trim();
            if (trimmed.isEmpty() || gx1 <= gx0) {
                continue;
            }
            float[] sliceMatrix = {matrix[0], matrix[1], matrix[2], matrix[3], gx0, matrix[5]};
            float[] sliceBounds = {gx0, gy0, gx1, gy1};
            slices.add(
                    new TextObj(
                            index,
                            trimmed,
                            rawText,
                            fontSize,
                            sliceMatrix,
                            sliceBounds,
                            fill[0],
                            fill[1],
                            fill[2],
                            fill[3],
                            rm,
                            style,
                            fontName,
                            whole.mathFont(),
                            whole.monoFont(),
                            whole.protectedFont()));
        }
        return slices.size() > 1 ? slices : List.of(whole);
    }

    private static boolean crossesVerticalBarrier(
            float left, float right, float y0, float y1, List<float[]> verticalBarriers) {
        if (verticalBarriers.isEmpty() || right <= left) {
            return false;
        }
        for (float[] bar : verticalBarriers) {
            float bx = (bar[0] + bar[2]) / 2f;
            if (bx > left - 1f && bx < right + 1f && bar[3] > y0 && bar[1] < y1) {
                return true;
            }
        }
        return false;
    }

    private boolean formHasText(MemorySegment form, int depth) {
        if (depth > MAX_FORM_DEPTH || !PageEditBindings.formTraversalAvailable()) {
            return true;
        }
        try {
            int count = (int) PageEditBindings.FPDFFormObj_CountObjects.invokeExact(form);
            for (int i = 0; i < count; i++) {
                MemorySegment child = PageEditBindings.formObject(form, i);
                if (child == null || child.equals(MemorySegment.NULL)) {
                    continue;
                }
                int type = PdfPageEditor.getObjectType(child);
                if (type == PdfPageEditor.PAGEOBJ_TEXT) {
                    return true;
                }
                if (type == PdfPageEditor.PAGEOBJ_FORM && formHasText(child, depth + 1)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            return true;
        }
        return false;
    }

    private List<Line> buildLines(
            List<TextObj> objects, List<float[]> verticalBarriers, boolean preserveFormulas) {
        List<TextObj> sorted = new ArrayList<>(objects);
        sorted.sort(
                (a, b) -> {
                    int byBaseline = Float.compare(b.matrix()[5], a.matrix()[5]);
                    if (byBaseline != 0) {
                        return byBaseline;
                    }
                    return Float.compare(a.bounds()[0], b.bounds()[0]);
                });
        List<Line> lines = new ArrayList<>();
        for (TextObj object : sorted) {
            Line best = null;
            float bestScore = Float.MAX_VALUE;
            float baseline = object.matrix()[5];
            float size = object.fontSize();
            float x0 = object.bounds()[0];
            float x1 = object.bounds()[2];
            for (int i = lines.size() - 1; i >= 0 && i >= lines.size() - 24; i--) {
                Line line = lines.get(i);
                float maxFont = Math.max(size, line.fontSize);
                float baselineDiff = Math.abs(baseline - line.baseline);
                if (baselineDiff > 0.35f * maxFont) {
                    continue;
                }
                float minFont = Math.min(size, line.fontSize);
                if (minFont <= 0 || maxFont / minFont > 1.8f) {
                    continue;
                }
                float gap;
                if (x0 >= line.x1) {
                    gap = x0 - line.x1;
                } else if (x1 <= line.x0) {
                    gap = line.x0 - x1;
                } else {
                    gap = 0f;
                }
                if (gap > Math.max(12f, 1.5f * maxFont)) {
                    continue;
                }
                if (gap > 0.5f) {
                    float left = x0 >= line.x1 ? line.x1 : x1;
                    float right = x0 >= line.x1 ? x0 : line.x0;
                    if (crossesVerticalBarrier(
                            left,
                            right,
                            baseline - 0.25f * maxFont,
                            baseline + 0.85f * maxFont,
                            verticalBarriers)) {
                        continue;
                    }
                }
                float score = baselineDiff + Math.max(0f, gap) * 0.05f;
                if (score < bestScore) {
                    bestScore = score;
                    best = line;
                }
            }
            if (best == null) {
                best = new Line();
                lines.add(best);
                best.x0 = x0;
                best.x1 = x1;
                best.baseline = baseline;
                best.fontSize = size;
            }
            best.objs.add(object);
            best.x0 = Math.min(best.x0, x0);
            best.x1 = Math.max(best.x1, x1);
            int count = best.objs.size();
            best.baseline = (best.baseline * (count - 1) + baseline) / count;
            best.fontSize = (best.fontSize * (count - 1) + size) / count;
        }
        List<Line> usable = new ArrayList<>();
        for (Line line : lines) {
            line.objs.sort(Comparator.comparingDouble(o -> o.bounds()[0]));
            StringBuilder text = new StringBuilder();
            float previousRight = Float.NaN;
            float previousFont = 0f;
            List<Integer> colors = new ArrayList<>();
            Map<Style, Integer> styleWeights = new LinkedHashMap<>();
            Map<String, Integer> renderModeCounts = new LinkedHashMap<>();
            int mathFontGlyphs = 0;
            int monoCount = 0;
            int protectedCount = 0;
            int hardMathSymbols = 0;
            for (TextObj object : line.objs) {
                String value = object.text();
                if (value.isEmpty()) {
                    continue;
                }
                if (!text.isEmpty() && !Float.isNaN(previousRight)) {
                    float gap = object.bounds()[0] - previousRight;
                    float maxFont = Math.max(previousFont, object.fontSize());
                    boolean cjk = isCjk(lastCodePoint(text)) || isCjk(firstCodePoint(value));
                    float threshold = (cjk ? 0.6f : 0.2f) * maxFont;
                    if (gap > threshold
                            && !endsWithWhitespace(text)
                            && !startsWithWhitespace(value)) {
                        text.append(' ');
                    }
                }
                text.append(value);
                previousRight = object.bounds()[2];
                previousFont = object.fontSize();
                colors.add((object.r() << 16) | (object.g() << 8) | object.b());
                styleWeights.merge(object.style(), value.length(), Integer::sum);
                renderModeCounts.merge(String.valueOf(object.renderMode()), 1, Integer::sum);
                if (object.mathFont() && !FormulaDetector.isBulletGlyph(value)) {
                    mathFontGlyphs++;
                }
                if (object.monoFont()) {
                    monoCount++;
                }
                if (object.protectedFont()) {
                    protectedCount++;
                }
                for (int i = 0; i < value.length(); ) {
                    int cp = value.codePointAt(i);
                    if (FormulaDetector.isHardMathSymbol(cp)) {
                        hardMathSymbols++;
                    }
                    i += Character.charCount(cp);
                }
            }
            line.text = normalize(text.toString());
            boolean singleCjk = line.text.length() == 1 && isCjk(firstCodePoint(line.text));
            if ((line.text.length() < 2 && !singleCjk)
                    || FormulaDetector.isNonLinguistic(line.text)
                    || protectedCount > 0
                    || monoCount * 2 > line.objs.size()) {
                continue;
            }
            if (preserveFormulas
                    && FormulaDetector.isFormulaLine(line.text, mathFontGlyphs, hardMathSymbols)) {
                continue;
            }
            int rgb = modeColor(colors);
            line.r = (rgb >> 16) & 0xFF;
            line.g = (rgb >> 8) & 0xFF;
            line.b = rgb & 0xFF;
            line.a = 255;
            line.style =
                    styleWeights.entrySet().stream()
                            .max(Map.Entry.comparingByValue())
                            .map(Map.Entry::getKey)
                            .orElse(new Style(DocumentFonts.Family.SANS, false, false));
            line.renderMode =
                    Integer.parseInt(
                            renderModeCounts.entrySet().stream()
                                    .max(Map.Entry.comparingByValue())
                                    .map(Map.Entry::getKey)
                                    .orElse("0"));
            List<Float> baselines = new ArrayList<>();
            for (TextObj object : line.objs) {
                baselines.add(object.matrix()[5]);
            }
            line.baseline = median(baselines);
            usable.add(line);
        }
        usable.sort(
                (a, b) -> {
                    int byBaseline = Float.compare(b.baseline, a.baseline);
                    if (byBaseline != 0) {
                        return byBaseline;
                    }
                    return Float.compare(a.x0, b.x0);
                });
        return usable;
    }

    private List<Paragraph> buildParagraphs(
            int pageIndex,
            List<Line> lines,
            List<float[]> obstacleBoxes,
            List<float[]> verticalBarriers,
            List<float[]> horizontalBarriers) {
        List<Paragraph> result = new ArrayList<>();
        for (List<Line> column : segmentColumns(lines)) {
            column.sort(
                    (a, b) -> {
                        if (Math.abs(b.baseline - a.baseline) > 0.5f) {
                            return Float.compare(b.baseline, a.baseline);
                        }
                        return Float.compare(a.x0, b.x0);
                    });
            Paragraph current = null;
            List<Float> deltas = new ArrayList<>();
            for (Line line : column) {
                boolean join = false;
                if (current != null) {
                    Line prev = current.lines.get(current.lines.size() - 1);
                    float maxFont = Math.max(prev.fontSize, line.fontSize);
                    float minFont = Math.min(prev.fontSize, line.fontSize);
                    boolean sameStyle =
                            prev.style.family() == line.style.family()
                                    && prev.style.bold() == line.style.bold()
                                    && prev.style.italic() == line.style.italic()
                                    && minFont > 0
                                    && maxFont / minFont <= 1.04f
                                    && prev.renderMode == line.renderMode;
                    float delta = prev.baseline - line.baseline;
                    boolean heightOk;
                    if (deltas.isEmpty()) {
                        // CJK layouts commonly use 2x-2.5x font-size line spacing.
                        heightOk = delta >= 0.5f * maxFont && delta <= 2.8f * maxFont;
                    } else {
                        float med = median(deltas);
                        heightOk = delta >= med * 0.65f && delta <= med * 1.35f;
                    }
                    // Sources produced from CJK/Cyrillic layout tools often shift line starts by a
                    // leading space or a small first-line indent.  Keep those lines in one
                    // paragraph
                    // so the paragraph gets one fitted font size instead of one per visual line.
                    float edgeTolerance = Math.max(12f, 2.4f * maxFont);
                    boolean leftOk =
                            Math.abs(line.x0 - prev.x0) <= edgeTolerance
                                    || Math.abs(line.x1 - prev.x1) <= edgeTolerance;
                    boolean cellLike =
                            wordCount(prev.text) <= 3
                                    && prev.text.length() <= 24
                                    && wordCount(line.text) <= 3
                                    && line.text.length() <= 24;
                    boolean headingBreak = looksLikeSectionHeading(prev.text);
                    boolean rowBorder =
                            crossesHorizontalBarrier(
                                    Math.min(prev.x0, line.x0),
                                    Math.max(prev.x1, line.x1),
                                    line.baseline,
                                    prev.baseline,
                                    maxFont,
                                    horizontalBarriers);
                    boolean formRowPair =
                            hasShortLeftLabel(prev, lines) && hasShortLeftLabel(line, lines);
                    join =
                            sameStyle
                                    && heightOk
                                    && leftOk
                                    && !cellLike
                                    && !headingBreak
                                    && !rowBorder
                                    && !formRowPair;
                    if (join) {
                        current.lines.add(line);
                        deltas.add(delta);
                    }
                }
                if (!join) {
                    current = new Paragraph();
                    current.page = pageIndex;
                    current.lines.add(line);
                    result.add(current);
                    deltas.clear();
                }
            }
        }
        float pageRight = 0f;
        for (Line line : lines) {
            pageRight = Math.max(pageRight, line.x1);
        }
        for (Paragraph paragraph : result) {
            paragraph.text = joinLineText(paragraph.lines);
            paragraph.fitWidth =
                    paragraphFitWidth(paragraph, lines, pageRight, obstacleBoxes, verticalBarriers);
            Map<Integer, Integer> colorWeights = new LinkedHashMap<>();
            for (Line line : paragraph.lines) {
                int rgb = (line.r << 16) | (line.g << 8) | line.b;
                colorWeights.merge(rgb, Math.max(1, line.text.length()), Integer::sum);
            }
            int modeRgb =
                    colorWeights.entrySet().stream()
                            .max(Map.Entry.comparingByValue())
                            .map(Map.Entry::getKey)
                            .orElse(0);
            paragraph.r = (modeRgb >> 16) & 0xFF;
            paragraph.g = (modeRgb >> 8) & 0xFF;
            paragraph.b = modeRgb & 0xFF;
            paragraph.a = 255;
        }
        return result;
    }

    private static boolean crossesHorizontalBarrier(
            float left,
            float right,
            float bottomY,
            float topY,
            float maxFont,
            List<float[]> horizontalBarriers) {
        if (horizontalBarriers.isEmpty() || topY <= bottomY) {
            return false;
        }
        float minSpan = Math.max(40f, 0.5f * (right - left));
        float clearance = Math.max(2f, 0.25f * maxFont);
        for (float[] bar : horizontalBarriers) {
            float barWidth = bar[2] - bar[0];
            float by = (bar[1] + bar[3]) / 2f;
            if (barWidth >= minSpan
                    && by > bottomY + clearance
                    && by < topY - clearance
                    && bar[2] > left
                    && bar[0] < right) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasShortLeftLabel(Line line, List<Line> pageLines) {
        for (Line other : pageLines) {
            if (other == line || other.x1 >= line.x0 - 12f) {
                continue;
            }
            float minFont = Math.min(line.fontSize, other.fontSize);
            float maxFont = Math.max(line.fontSize, other.fontSize);
            if (minFont <= 0f || maxFont / minFont > 1.5f) {
                continue;
            }
            if (Math.abs(other.baseline - line.baseline) <= 0.55f * maxFont) {
                if (other.text.length() <= 22 && wordCount(other.text) <= 3) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Single-line blocks (form labels, headings, table cells) should use available horizontal
     * whitespace before shrinking the glyphs. BabelDOC does the same by expanding the paragraph box
     * into free space; here the next same-row text line or a 2.5x width cap provides the bound.
     */
    private static float paragraphFitWidth(
            Paragraph paragraph,
            List<Line> pageLines,
            float pageRight,
            List<float[]> obstacleBoxes,
            List<float[]> verticalBarriers) {
        float x0 = Float.MAX_VALUE;
        float x1 = -Float.MAX_VALUE;
        for (Line line : paragraph.lines) {
            x0 = Math.min(x0, line.x0);
            x1 = Math.max(x1, line.x1);
        }
        float width = x1 - x0;
        if (paragraph.lines.size() != 1 || width <= 1f) {
            return width;
        }
        Line line = paragraph.lines.get(0);
        float maxFont = Math.max(1f, line.fontSize);
        float bandLow = line.baseline - 0.35f * maxFont;
        float bandHigh = line.baseline + 0.9f * maxFont;
        float limit = x1 + 1.5f * width;
        if (pageRight > x0) {
            limit = Math.min(limit, pageRight);
        }
        for (Line other : pageLines) {
            if (other == line || other.x0 < x1 - 1f) {
                continue;
            }
            if (Math.abs(other.baseline - line.baseline) <= Math.max(maxFont, other.fontSize)) {
                limit = Math.min(limit, other.x0 - Math.max(2f, 0.25f * maxFont));
            }
        }
        for (float[] obs : obstacleBoxes) {
            if (obs[3] <= bandLow || obs[1] >= bandHigh || obs[0] < x1 - 1f) {
                continue;
            }
            if (obs[0] < x1 && obs[2] > x0) {
                continue;
            }
            limit = Math.min(limit, obs[0] - Math.max(4f, 0.45f * maxFont));
        }
        for (float[] bar : verticalBarriers) {
            if (bar[3] <= bandLow || bar[1] >= bandHigh || bar[0] < x1 - 1f) {
                continue;
            }
            limit = Math.min(limit, bar[0] - 2f);
        }
        return Math.max(width, limit - x0);
    }

    private static List<List<Line>> segmentColumns(List<Line> lines) {
        if (lines.size() < 4) {
            return List.of(lines);
        }
        int sideBySide = 0;
        for (int i = 0; i < lines.size() && sideBySide < 2; i++) {
            for (int j = i + 1; j < lines.size(); j++) {
                Line a = lines.get(i);
                Line b = lines.get(j);
                float tolerance = 0.6f * Math.min(a.fontSize, b.fontSize);
                if (Math.abs(a.baseline - b.baseline) > tolerance) {
                    continue;
                }
                float gap = a.x0 > b.x0 ? a.x0 - b.x1 : b.x0 - a.x1;
                if (gap >= 24f) {
                    sideBySide++;
                    break;
                }
            }
        }
        if (sideBySide < 2) {
            return List.of(lines);
        }
        // Assign lines to columns by interval overlap, widest lines first. Short right-aligned
        // fragments (RTL paragraph tails, list tails) then inherit the range of the wide lines in
        // their column instead of becoming their own one-line "column".
        float minX = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE;
        for (Line line : lines) {
            minX = Math.min(minX, line.x0);
            maxX = Math.max(maxX, line.x1);
        }
        float contentWidth = maxX - minX;
        List<Line> byWidth = new ArrayList<>(lines);
        byWidth.sort((a, b) -> Float.compare(b.x1 - b.x0, a.x1 - a.x0));
        List<List<Line>> columns = new ArrayList<>();
        List<float[]> ranges = new ArrayList<>();
        List<Line> wideLines = new ArrayList<>();
        for (Line line : byWidth) {
            float width = line.x1 - line.x0;
            if (contentWidth > 1f && width > 0.58f * contentWidth) {
                // Keep full-width headers/abstracts/body lines out of narrow column ranges so
                // left/right columns do not collapse together, while preserving consecutive wide
                // body lines as one paragraphable band.
                wideLines.add(line);
                continue;
            }
            int best = -1;
            float bestRatio = -1f;
            for (int i = 0; i < ranges.size(); i++) {
                float[] range = ranges.get(i);
                float overlap = Math.min(line.x1, range[1]) - Math.max(line.x0, range[0]);
                if (overlap <= 0f) {
                    continue;
                }
                float minWidth = Math.min(width, range[1] - range[0]);
                float ratio = overlap / Math.max(1f, minWidth);
                if (ratio >= 0.5f && ratio > bestRatio) {
                    bestRatio = ratio;
                    best = i;
                }
            }
            if (best < 0) {
                List<Line> column = new ArrayList<>();
                column.add(line);
                columns.add(column);
                ranges.add(new float[] {line.x0, line.x1});
            } else {
                columns.get(best).add(line);
                float[] range = ranges.get(best);
                range[0] = Math.min(range[0], line.x0);
                range[1] = Math.max(range[1], line.x1);
            }
        }
        if (!wideLines.isEmpty()) {
            wideLines.sort((a, b) -> Float.compare(b.baseline, a.baseline));
            List<Float> narrowBaselines = new ArrayList<>();
            for (List<Line> col : columns) {
                for (Line l : col) {
                    narrowBaselines.add(l.baseline);
                }
            }
            List<Line> band = new ArrayList<>();
            for (Line line : wideLines) {
                if (!band.isEmpty()) {
                    float prevBase = band.get(band.size() - 1).baseline;
                    boolean interruptedByColumns = false;
                    for (float nb : narrowBaselines) {
                        if (nb < prevBase - 1f && nb > line.baseline + 1f) {
                            interruptedByColumns = true;
                            break;
                        }
                    }
                    if (interruptedByColumns) {
                        columns.add(band);
                        band = new ArrayList<>();
                    }
                }
                band.add(line);
            }
            if (!band.isEmpty()) {
                columns.add(band);
            }
        }
        columns.removeIf(List::isEmpty);
        return columns;
    }

    private static boolean looksLikeSectionHeading(String text) {
        if (text == null) {
            return false;
        }
        String value = text.trim();
        if (value.isEmpty() || value.length() > 64) {
            return false;
        }
        return value.matches("^\\d+(?:\\.\\d+)*\\.?\\s+\\p{L}.*")
                || value.matches("^\\d+(?:[.,．]\\d+)*[、．]\\s*\\p{L}.*")
                || value.matches("^[一二三四五六七八九十百]+[、.．]\\s*\\p{L}.*")
                || value.matches("^[IVXLC]{1,5}\\.\\s+\\p{L}.*");
    }

    private static String joinLineText(List<Line> lines) {
        StringBuilder builder = new StringBuilder();
        for (Line line : lines) {
            if (builder.isEmpty()) {
                builder.append(line.text);
                continue;
            }
            String current = builder.toString();
            String next = line.text;
            if (current.endsWith("-")
                    && current.length() > 1
                    && Character.isLetter(current.charAt(current.length() - 2))
                    && Character.isLowerCase(next.codePointAt(0))) {
                builder.setLength(builder.length() - 1);
                builder.append(next);
            } else if (isCjk(lastCodePoint(builder)) && isCjk(firstCodePoint(next))) {
                builder.append(next);
            } else {
                builder.append(' ').append(next);
            }
        }
        return normalize(builder.toString());
    }

    // ---- layout and fonts ----------------------------------------------

    /**
     * Drop translated paragraphs whose placed lines would collide with preserved source text or an
     * earlier placed paragraph. The original text objects then remain untouched, so columns, tables
     * and inline formulas never get two lines drawn over each other.
     */
    private void resolveOutputCollisions(
            List<Paragraph> allParagraphs,
            Map<Integer, List<Line>> linesByPage,
            Map<Integer, List<TextObj>> objectsByPage,
            Map<Integer, List<float[]>> rotatedBoxesByPage,
            Map<Integer, List<float[]>> obstacleBoxesByPage,
            Map<String, String> translations,
            Map<Integer, Float> pageWidths) {
        Map<Integer, List<Paragraph>> byPage = new LinkedHashMap<>();
        for (Paragraph paragraph : allParagraphs) {
            byPage.computeIfAbsent(paragraph.page, k -> new ArrayList<>()).add(paragraph);
        }
        int dropped = 0;
        for (List<Paragraph> paragraphs : byPage.values()) {
            List<float[]> occupied = new ArrayList<>();
            Set<Line> paragraphLines = new java.util.HashSet<>();
            for (Paragraph paragraph : paragraphs) {
                paragraphLines.addAll(paragraph.lines);
            }
            int pageNumber = paragraphs.get(0).page;
            occupied.addAll(rotatedBoxesByPage.getOrDefault(pageNumber, List.of()));
            for (Line line : linesByPage.getOrDefault(pageNumber, List.of())) {
                if (!paragraphLines.contains(line)) {
                    float size = Math.max(1f, line.fontSize);
                    occupied.add(
                            new float[] {
                                line.x0,
                                line.baseline - size * 0.25f,
                                line.x1,
                                line.baseline + size * 0.85f
                            });
                }
            }
            Set<Integer> paragraphObjectIds = new java.util.HashSet<>();
            for (Paragraph paragraph : paragraphs) {
                for (Line line : paragraph.lines) {
                    for (TextObj object : line.objs) {
                        paragraphObjectIds.add(object.index());
                    }
                }
            }
            for (TextObj object : objectsByPage.getOrDefault(pageNumber, List.of())) {
                if (paragraphObjectIds.contains(object.index())) {
                    continue;
                }
                float size = Math.max(1f, object.fontSize());
                float baseline = object.matrix()[5];
                float[] bounds = object.bounds();
                if (bounds == null || bounds.length < 4) {
                    continue;
                }
                occupied.add(
                        new float[] {
                            bounds[0], baseline - size * 0.25f, bounds[2], baseline + size * 0.85f
                        });
            }
            List<Paragraph> candidates = new ArrayList<>();
            for (Paragraph paragraph : paragraphs) {
                if (paragraph.outLines.isEmpty()) {
                    for (Line line : paragraph.lines) {
                        float size = Math.max(1f, line.fontSize);
                        occupied.add(
                                new float[] {
                                    line.x0,
                                    line.baseline - size * 0.25f,
                                    line.x1,
                                    line.baseline + size * 0.85f
                                });
                    }
                } else {
                    candidates.add(paragraph);
                }
            }
            candidates.sort(
                    (a, b) -> {
                        int byLines = Integer.compare(b.lines.size(), a.lines.size());
                        if (byLines != 0) {
                            return byLines;
                        }
                        float ay = a.lines.get(0).baseline;
                        float by = b.lines.get(0).baseline;
                        if (Math.abs(ay - by) > 0.5f) {
                            return Float.compare(by, ay);
                        }
                        return Float.compare(a.lines.get(0).x0, b.lines.get(0).x0);
                    });
            List<float[]> preservedBoxes = new ArrayList<>(occupied);
            List<float[]> obstacleBoxes = obstacleBoxesByPage.getOrDefault(pageNumber, List.of());
            List<Paragraph> accepted = new ArrayList<>();
            for (Paragraph paragraph : candidates) {
                List<float[]> boxes = outputLineBoxes(paragraph);
                float[] sourceBox = paragraphSourceBox(paragraph);
                float[] blocker = firstCollision(boxes, sourceBox, occupied, obstacleBoxes);
                if (blocker != null && paragraph.lines.size() == 1) {
                    Line only = paragraph.lines.get(0);
                    float maxRight = blocker[0] - Math.max(4f, 0.35f * paragraph.fontSize);
                    float originalWidth = only.x1 - only.x0;
                    if (maxRight >= only.x0 + Math.max(18f, originalWidth * 0.7f)
                            && maxRight - only.x0 < paragraph.fitWidth) {
                        float savedFit = paragraph.fitWidth;
                        paragraph.fitWidth = maxRight - only.x0;
                        paragraph.outLines.clear();
                        translatedParagraphs--;
                        String tr = translations.get(paragraph.text);
                        if (tr != null
                                && prepareParagraph(
                                        paragraph,
                                        tr,
                                        pageWidths.getOrDefault(paragraph.page, 0f))) {
                            boxes = outputLineBoxes(paragraph);
                            blocker = firstCollision(boxes, sourceBox, occupied, obstacleBoxes);
                        } else {
                            paragraph.fitWidth = savedFit;
                            translatedParagraphs++;
                            paragraph.outLines.clear();
                            blocker = sourceBox;
                        }
                    }
                }
                if (blocker != null) {
                    paragraph.outLines.clear();
                    dropped++;
                    addSourceLineBoxes(paragraph, preservedBoxes);
                } else {
                    occupied.addAll(boxes);
                    accepted.add(paragraph);
                }
            }
            // A rejected plan keeps its original line in place; if that original line now overlaps
            // an earlier accepted plan, drop the accepted one too until the page is collision-free.
            boolean changed = true;
            while (changed) {
                changed = false;
                for (Paragraph paragraph : new ArrayList<>(accepted)) {
                    boolean conflict = false;
                    for (float[] box : outputLineBoxes(paragraph)) {
                        for (float[] other : preservedBoxes) {
                            if (overlapsSignificantly(box, other)) {
                                conflict = true;
                                break;
                            }
                        }
                        if (conflict) {
                            break;
                        }
                    }
                    if (conflict) {
                        paragraph.outLines.clear();
                        dropped++;
                        accepted.remove(paragraph);
                        addSourceLineBoxes(paragraph, preservedBoxes);
                        changed = true;
                    }
                }
            }
        }
        translatedParagraphs -= dropped;
        skippedParagraphs += dropped;
    }

    private static float[] paragraphSourceBox(Paragraph paragraph) {
        float x0 = Float.MAX_VALUE;
        float y0 = Float.MAX_VALUE;
        float x1 = -Float.MAX_VALUE;
        float y1 = -Float.MAX_VALUE;
        for (Line line : paragraph.lines) {
            float size = Math.max(1f, line.fontSize);
            x0 = Math.min(x0, line.x0);
            x1 = Math.max(x1, line.x1);
            y0 = Math.min(y0, line.baseline - size * 0.25f);
            y1 = Math.max(y1, line.baseline + size * 0.85f);
        }
        return new float[] {x0, y0, x1, y1};
    }

    /**
     * If a single PDFium text object was split across wide table gaps and only some of its slices
     * ended up translated, revert the edited slices for that object so removing the underlying
     * PDFium object cannot delete the untranslated sibling column.
     */
    private void revertPartiallyEditedSplitObjects(
            Map<Integer, List<Paragraph>> paragraphsByPage,
            Map<Integer, List<TextObj>> objectsByPage) {
        int dropped = 0;
        for (Map.Entry<Integer, List<Paragraph>> entry : paragraphsByPage.entrySet()) {
            int pageIndex = entry.getKey();
            List<TextObj> pageObjects = objectsByPage.getOrDefault(pageIndex, List.of());
            Map<Integer, List<TextObj>> slicesByIndex = new HashMap<>();
            for (TextObj obj : pageObjects) {
                slicesByIndex.computeIfAbsent(obj.index(), k -> new ArrayList<>()).add(obj);
            }
            Set<Integer> splitIndices = new java.util.HashSet<>();
            for (Map.Entry<Integer, List<TextObj>> se : slicesByIndex.entrySet()) {
                if (se.getValue().size() > 1) {
                    splitIndices.add(se.getKey());
                }
            }
            if (splitIndices.isEmpty()) {
                continue;
            }
            Set<TextObj> editedObjects =
                    java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Paragraph paragraph : entry.getValue()) {
                if (!paragraph.outLines.isEmpty()) {
                    for (Line line : paragraph.lines) {
                        editedObjects.addAll(line.objs);
                    }
                }
            }
            boolean changed = true;
            while (changed) {
                changed = false;
                Set<Integer> incompleteIndices = new java.util.HashSet<>();
                for (int idx : splitIndices) {
                    boolean anyEdited = false;
                    boolean anyUnedited = false;
                    for (TextObj slice : slicesByIndex.get(idx)) {
                        if (editedObjects.contains(slice)) {
                            anyEdited = true;
                        } else {
                            anyUnedited = true;
                        }
                    }
                    if (anyEdited && anyUnedited) {
                        incompleteIndices.add(idx);
                    }
                }
                if (incompleteIndices.isEmpty()) {
                    break;
                }
                for (Paragraph paragraph : entry.getValue()) {
                    if (paragraph.outLines.isEmpty()) {
                        continue;
                    }
                    boolean touches = false;
                    for (Line line : paragraph.lines) {
                        for (TextObj obj : line.objs) {
                            if (incompleteIndices.contains(obj.index())) {
                                touches = true;
                                break;
                            }
                        }
                        if (touches) {
                            break;
                        }
                    }
                    if (touches) {
                        for (Line line : paragraph.lines) {
                            editedObjects.removeAll(line.objs);
                        }
                        paragraph.outLines.clear();
                        dropped++;
                        changed = true;
                    }
                }
            }
        }
        translatedParagraphs -= dropped;
        skippedParagraphs += dropped;
    }

    private static void addSourceLineBoxes(Paragraph paragraph, List<float[]> target) {
        for (Line line : paragraph.lines) {
            float size = Math.max(1f, line.fontSize);
            target.add(
                    new float[] {
                        line.x0, line.baseline - size * 0.25f, line.x1, line.baseline + size * 0.85f
                    });
        }
    }

    private List<float[]> outputLineBoxes(Paragraph paragraph) {
        List<float[]> boxes = new ArrayList<>();
        for (OutLine line : paragraph.outLines) {
            float width = 0f;
            for (Span span : line.spans()) {
                width += measure(span.font(), span.text()) * paragraph.fontSize * line.scaleX();
            }
            float x0 = line.x();
            float x1 = x0 + width;
            float baseline = line.baseline();
            boxes.add(
                    new float[] {
                        Math.min(x0, x1),
                        baseline - paragraph.fontSize * 0.25f,
                        Math.max(x0, x1),
                        baseline + paragraph.fontSize * 0.85f
                    });
        }
        return boxes;
    }

    private static float[] firstCollision(
            List<float[]> boxes,
            float[] sourceBox,
            List<float[]> occupied,
            List<float[]> obstacleBoxes) {
        for (float[] box : boxes) {
            if (box[2] - box[0] < 0.5f || box[3] - box[1] < 0.5f) {
                continue;
            }
            for (float[] other : occupied) {
                if (overlapsSignificantly(box, other)) {
                    return other;
                }
            }
            for (float[] obs : obstacleBoxes) {
                if (overlapsSignificantly(box, obs) && !overlapsSignificantly(sourceBox, obs)) {
                    return obs;
                }
            }
        }
        return null;
    }

    private static boolean overlapsSignificantly(float[] a, float[] b) {
        float x0 = Math.max(a[0], b[0]);
        float y0 = Math.max(a[1], b[1]);
        float x1 = Math.min(a[2], b[2]);
        float y1 = Math.min(a[3], b[3]);
        if (x1 <= x0 + 0.5f || y1 <= y0 + 0.5f) {
            return false;
        }
        float overlapW = x1 - x0;
        float overlapH = y1 - y0;
        if (overlapW >= 2.5f && overlapH >= 2.5f) {
            return true;
        }
        float overlap = overlapW * overlapH;
        float minArea = Math.min((a[2] - a[0]) * (a[3] - a[1]), (b[2] - b[0]) * (b[3] - b[1]));
        return minArea > 0.5f && overlap / minArea > 0.05f;
    }

    private boolean prepareParagraph(Paragraph paragraph, String translation, float pageWidth) {
        String translated = normalize(translation);
        if (translated.isEmpty() || translated.equals(paragraph.text)) {
            return false;
        }
        if (needsComplexShaping(translated)) {
            return false;
        }
        List<String> fonts =
                candidateFonts(translated, paragraph.lines.get(0).style, options.targetLanguage());
        if (fonts == null) {
            return false;
        }
        int lineCount = paragraph.lines.size();
        float originalSize = median(paragraph.lines.stream().map(l -> l.fontSize).toList());
        if (originalSize <= 0) {
            originalSize = 12f;
        }
        float x0 = Float.MAX_VALUE;
        float x1 = -Float.MAX_VALUE;
        for (Line line : paragraph.lines) {
            x0 = Math.min(x0, line.x0);
            x1 = Math.max(x1, line.x1);
        }
        float width = x1 - x0;
        if (width <= 1f) {
            return false;
        }
        float lineHeight;
        if (lineCount >= 2) {
            List<Float> deltas = new ArrayList<>();
            for (int i = 1; i < lineCount; i++) {
                deltas.add(paragraph.lines.get(i - 1).baseline - paragraph.lines.get(i).baseline);
            }
            lineHeight = median(deltas);
            if (lineHeight <= 1f) {
                lineHeight = originalSize * 1.2f;
            }
        } else {
            lineHeight = originalSize * 1.2f;
        }
        List<Token> tokens = tokenize(translated);
        float chosenSize = originalSize;
        boolean singleScale = false;
        float scaleX = 1f;
        List<String> wrapped;
        if (lineCount == 1) {
            float fitWidth = paragraph.fitWidth > width ? paragraph.fitWidth : width;
            wrapped = wrap(fonts, tokens, fitWidth, originalSize);
            if (wrapped.size() == 1
                    && textWidthEm(fonts, wrapped.get(0)) * originalSize <= fitWidth + 0.75f) {
                chosenSize = originalSize;
            } else if (wrapped.size() == 1) {
                float naturalWidth = textWidthEm(fonts, wrapped.get(0)) * originalSize;
                float ratio = fitWidth / naturalWidth;
                if (ratio >= 0.78f) {
                    scaleX = ratio;
                    singleScale = true;
                } else {
                    chosenSize = fitSingleLine(fonts, tokens, fitWidth, originalSize);
                    if (chosenSize <= 0) {
                        return false;
                    }
                    wrapped = wrap(fonts, tokens, fitWidth, chosenSize);
                    if (wrapped.size() > 1) {
                        return false;
                    }
                }
            } else {
                chosenSize = fitSingleLine(fonts, tokens, fitWidth, originalSize);
                if (chosenSize <= 0) {
                    return false;
                }
                wrapped = wrap(fonts, tokens, fitWidth, chosenSize);
                if (wrapped.size() > 1) {
                    return false;
                }
            }
        } else {
            wrapped = wrap(fonts, tokens, width, originalSize);
            if (wrapped.size() > lineCount) {
                float low = Math.max(2.5f, originalSize * 0.35f);
                float high = originalSize;
                if (wrap(fonts, tokens, width, low).size() > lineCount) {
                    return false;
                }
                for (int i = 0; i < 12; i++) {
                    float mid = (low + high) / 2f;
                    if (wrap(fonts, tokens, width, mid).size() <= lineCount) {
                        low = mid;
                    } else {
                        high = mid;
                    }
                }
                chosenSize = low;
                wrapped = wrap(fonts, tokens, width, chosenSize);
                if (wrapped.size() > lineCount) {
                    return false;
                }
            }
        }
        int left = 0;
        int right = 0;
        int center = 0;
        float blockCenter = (x0 + x1) / 2f;
        for (Line line : paragraph.lines) {
            float lineWidth = line.x1 - line.x0;
            if (Math.abs(line.x0 - x0) <= 2f) {
                left++;
            }
            if (Math.abs(line.x1 - x1) <= 2f) {
                right++;
            }
            if (Math.abs((line.x0 + line.x1) / 2f - blockCenter) <= 2f
                    && lineWidth < 0.9f * width) {
                center++;
            }
        }
        String alignment = "left";
        if (lineCount > 1) {
            if (center > left && center > right && center * 2 > lineCount) {
                alignment = "center";
            } else if (right > left && right * 2 > lineCount) {
                alignment = "right";
            }
        } else if (pageWidth > 1f
                && x0 > pageWidth * 0.12f
                && width < pageWidth * 0.85f
                && Math.abs((x0 + x1) / 2f - pageWidth / 2f) <= 6f) {
            alignment = "center";
        }
        paragraph.fonts = fonts;
        paragraph.fontSize = chosenSize;
        paragraph.outLines.clear();
        for (int i = 0; i < wrapped.size(); i++) {
            String text = wrapped.get(i);
            float baseline =
                    i < lineCount
                            ? paragraph.lines.get(i).baseline
                            : paragraph.lines.get(lineCount - 1).baseline
                                    - (i - lineCount + 1) * lineHeight;
            List<Span> spans = spansFor(fonts, text);
            float em = 0f;
            for (Span span : spans) {
                em += measure(span.font(), span.text());
            }
            float visualWidth = em * chosenSize * (singleScale ? scaleX : 1f);
            float x = x0;
            if ("center".equals(alignment)) {
                x = x0 + (width - visualWidth) / 2f;
            } else if ("right".equals(alignment)) {
                x = x1 - visualWidth;
            }
            paragraph.outLines.add(new OutLine(spans, x, baseline, singleScale ? scaleX : 1f));
        }
        translatedParagraphs++;
        return true;
    }

    private float fitSingleLine(
            List<String> fonts, List<Token> tokens, float width, float originalSize) {
        float low = Math.max(2.5f, originalSize * 0.35f);
        if (wrap(fonts, tokens, width, low).size() > 1) {
            return -1f;
        }
        float high = originalSize;
        for (int i = 0; i < 12; i++) {
            float mid = (low + high) / 2f;
            List<String> lines = wrap(fonts, tokens, width, mid);
            if (lines.size() == 1 && textWidthEm(fonts, lines.get(0)) * mid <= width + 0.75f) {
                low = mid;
            } else {
                high = mid;
            }
        }
        return low;
    }

    private List<String> candidateFonts(String text, Style style, String language) {
        List<String> ordered = new ArrayList<>();
        String lang = language == null ? "" : language.toLowerCase(Locale.ROOT);
        if (hasKana(text) || lang.startsWith("ja")) {
            ordered.add("NotoSansJP-Regular.ttf");
        } else if (hasHangul(text) || lang.startsWith("ko")) {
            ordered.add("NotoSansKR-Regular.ttf");
        } else if (hasCjk(text) || lang.startsWith("zh")) {
            boolean traditional =
                    lang.startsWith("zh-tw")
                            || lang.startsWith("zh-hk")
                            || lang.startsWith("zh-mo")
                            || lang.equals("zh-hant");
            ordered.add(traditional ? "NotoSansTC-Regular.ttf" : "NotoSansSC-Regular.ttf");
        } else if (hasScript(text, Character.UnicodeScript.ARABIC)
                || lang.startsWith("ar")
                || lang.startsWith("fa")
                || lang.startsWith("ur")) {
            ordered.add("NotoSansArabic-Regular.ttf");
        } else if (hasScript(text, Character.UnicodeScript.HEBREW)
                || lang.startsWith("he")
                || lang.startsWith("iw")) {
            ordered.add("NotoSansHebrew-Regular.ttf");
        } else if (hasScript(text, Character.UnicodeScript.DEVANAGARI) || lang.startsWith("hi")) {
            ordered.add("NotoSansDevanagari-Regular.ttf");
        } else if (hasScript(text, Character.UnicodeScript.THAI) || lang.startsWith("th")) {
            ordered.add("NotoSansThai-Regular.ttf");
        } else if (hasScript(text, Character.UnicodeScript.MALAYALAM) || lang.startsWith("ml")) {
            ordered.add("NotoSansMalayalam-Regular.ttf");
        } else if (hasScript(text, Character.UnicodeScript.TIBETAN) || lang.startsWith("bo")) {
            ordered.add("NotoSerifTibetan-Regular.ttf");
        }
        ordered.add(DocumentFonts.latinFaceName(style));
        ordered.add("LiberationSans-Regular.ttf");
        ordered.add("NotoSans-Regular.ttf");
        ordered.add("DejaVuSans.ttf");
        if (hasCjkPunctuation(text)) {
            ordered.add("NotoSansJP-Regular.ttf");
            ordered.add("NotoSansSC-Regular.ttf");
        }
        LinkedHashSet<String> available = new LinkedHashSet<>();
        for (String name : ordered) {
            try {
                DocumentFonts.bundledFont(name);
                available.add(name);
            } catch (IOException ignored) {
                // missing optional face
            }
        }
        if (available.isEmpty()) {
            return null;
        }
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                continue;
            }
            boolean covered = false;
            for (String font : available) {
                if (covers(font, cp)) {
                    covered = true;
                    break;
                }
            }
            if (!covered) {
                return null;
            }
        }
        return new ArrayList<>(available);
    }

    private boolean covers(String fontKey, int codePoint) {
        Map<Integer, Boolean> cache = coverageCache.computeIfAbsent(fontKey, k -> new HashMap<>());
        Boolean known = cache.get(codePoint);
        if (known != null) {
            return known;
        }
        boolean result;
        try {
            boolean[] covered =
                    FontLib.coversText(DocumentFonts.bundledFont(fontKey), new int[] {codePoint});
            result = covered.length > 0 && covered[0];
        } catch (Throwable t) {
            result = false;
        }
        cache.put(codePoint, result);
        return result;
    }

    private String fontFor(List<String> fonts, int codePoint) {
        for (String font : fonts) {
            if (covers(font, codePoint)) {
                return font;
            }
        }
        return fonts.get(0);
    }

    private List<Span> spansFor(List<String> fonts, String text) {
        List<Span> spans = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        String currentFont = null;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            String font = fontFor(fonts, cp);
            if (currentFont == null) {
                currentFont = font;
            }
            if (!font.equals(currentFont)) {
                spans.add(new Span(currentFont, current.toString()));
                current.setLength(0);
                currentFont = font;
            }
            current.appendCodePoint(cp);
        }
        if (!current.isEmpty()) {
            spans.add(new Span(currentFont, current.toString()));
        }
        return spans;
    }

    private float textWidthEm(List<String> fonts, String text) {
        if (text.isEmpty()) {
            return 0f;
        }
        float total = 0f;
        for (Span span : spansFor(fonts, text)) {
            total += measure(span.font(), span.text());
        }
        return total;
    }

    private float measure(String fontKey, String text) {
        if (text.isEmpty()) {
            return 0f;
        }
        Map<String, Float> cache = widthCache.computeIfAbsent(fontKey, k -> new HashMap<>());
        Float cached = cache.get(text);
        if (cached != null) {
            return cached;
        }
        float width;
        try {
            List<ShapedGlyph> glyphs =
                    FontLib.shapeText(DocumentFonts.bundledFont(fontKey), text, 1f);
            float sum = 0f;
            for (ShapedGlyph glyph : glyphs) {
                sum += glyph.advanceX();
            }
            width = sum;
        } catch (Throwable t) {
            width = text.codePointCount(0, text.length()) * 0.5f;
        }
        if (cache.size() < 20_000) {
            cache.put(text, width);
        }
        return width;
    }

    private List<Token> tokenize(String text) {
        List<Token> tokens = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        boolean pendingSpace = false;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                if (!word.isEmpty()) {
                    tokens.add(new Token(word.toString(), false));
                    word.setLength(0);
                }
                pendingSpace = true;
                continue;
            }
            if (pendingSpace) {
                if (!tokens.isEmpty()) {
                    tokens.add(new Token(" ", true));
                }
                pendingSpace = false;
            }
            if (isCjk(cp)) {
                if (!word.isEmpty()) {
                    tokens.add(new Token(word.toString(), false));
                    word.setLength(0);
                }
                tokens.add(new Token(new String(Character.toChars(cp)), false));
            } else {
                word.appendCodePoint(cp);
            }
        }
        if (!word.isEmpty()) {
            tokens.add(new Token(word.toString(), false));
        }
        return tokens;
    }

    private List<String> wrap(
            List<String> fonts, List<Token> tokens, float maxWidth, float fontSize) {
        List<String> lines = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        float currentWidth = 0f;
        float spaceWidth = textWidthEm(fonts, " ") * fontSize;
        boolean pendingSpace = false;
        for (Token token : tokens) {
            if (token.space()) {
                if (!current.isEmpty()) {
                    pendingSpace = true;
                }
                continue;
            }
            float width = textWidthEm(fonts, token.text()) * fontSize;
            if (!current.isEmpty()
                    && currentWidth + (pendingSpace ? spaceWidth : 0f) + width
                            <= maxWidth + 0.75f) {
                if (pendingSpace) {
                    current.append(' ');
                    currentWidth += spaceWidth;
                }
                current.append(token.text());
                currentWidth += width;
                pendingSpace = false;
                continue;
            }
            if (!current.isEmpty()) {
                lines.add(current.toString());
                current.setLength(0);
                currentWidth = 0f;
                pendingSpace = false;
            }
            if (width <= maxWidth + 0.75f) {
                current.append(token.text());
                currentWidth = width;
                continue;
            }
            StringBuilder piece = new StringBuilder();
            float pieceWidth = 0f;
            for (int i = 0; i < token.text().length(); ) {
                int cp = token.text().codePointAt(i);
                i += Character.charCount(cp);
                String character = new String(Character.toChars(cp));
                float charWidth = textWidthEm(fonts, character) * fontSize;
                if (!piece.isEmpty() && pieceWidth + charWidth > maxWidth + 0.75f) {
                    lines.add(piece.toString());
                    piece.setLength(0);
                    pieceWidth = 0f;
                }
                piece.append(character);
                pieceWidth += charWidth;
            }
            if (!piece.isEmpty()) {
                current.append(piece);
                currentWidth = pieceWidth;
            }
        }
        if (!current.isEmpty()) {
            lines.add(current.toString());
        }
        return lines;
    }

    private void loadSubsetFonts(MemorySegment rawDocument, List<Paragraph> paragraphs) {
        Map<String, Set<Integer>> codepoints = new LinkedHashMap<>();
        for (Paragraph paragraph : paragraphs) {
            for (OutLine line : paragraph.outLines) {
                for (Span span : line.spans()) {
                    Set<Integer> set =
                            codepoints.computeIfAbsent(span.font(), k -> new LinkedHashSet<>());
                    span.text()
                            .codePoints()
                            .filter(cp -> !Character.isWhitespace(cp) && !Character.isSpaceChar(cp))
                            .forEach(set::add);
                    set.add(0x20);
                }
            }
        }
        for (Map.Entry<String, Set<Integer>> entry : codepoints.entrySet()) {
            byte[] full;
            try {
                full = DocumentFonts.bundledFont(entry.getKey());
            } catch (IOException e) {
                throw new FallbackException("bundled font missing: " + entry.getKey(), e);
            }
            byte[] toLoad = full;
            try {
                int[] values = entry.getValue().stream().mapToInt(Integer::intValue).toArray();
                byte[] subset = FontLib.subset(full, values, false);
                if (subset != null && subset.length > 0 && subset.length < full.length) {
                    toLoad = subset;
                }
            } catch (Throwable ignored) {
                // load the full face rather than fail the document on a subsetter edge
            }
            MemorySegment handle = PdfPageEditor.loadFont(rawDocument, toLoad, 2, true);
            if (handle == null || handle.equals(MemorySegment.NULL)) {
                throw new FallbackException("FPDFText_LoadFont failed for " + entry.getKey());
            }
            fontHandles.put(entry.getKey(), handle);
        }
    }

    // ---- primitive helpers ---------------------------------------------

    private static String readText(MemorySegment object, MemorySegment textPage) throws Throwable {
        if (GET_TEXT == null) {
            throw new FallbackException("FPDFTextObj_GetText missing");
        }
        try (Arena arena = Arena.ofConfined()) {
            long length = (long) GET_TEXT.invokeExact(object, textPage, MemorySegment.NULL, 0L);
            if (length <= 0) {
                return null;
            }
            MemorySegment buffer = arena.allocate(length);
            long read = (long) GET_TEXT.invokeExact(object, textPage, buffer, length);
            byte[] bytes = new byte[(int) length];
            MemorySegment.copy(buffer, 0, MemorySegment.ofArray(bytes), 0, length);
            return new String(bytes, StandardCharsets.UTF_16LE);
        }
    }

    private static float readFontSize(MemorySegment object) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment pointer = arena.allocate(JAVA_FLOAT);
            int ok = (int) GET_FONT_SIZE.invokeExact(object, pointer);
            return ok == 0 ? 12f : pointer.get(JAVA_FLOAT, 0);
        }
    }

    private static float[] readMatrix(MemorySegment object) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment pointer = arena.allocate(MATRIX_LAYOUT);
            int ok = (int) GET_MATRIX.invokeExact(object, pointer);
            if (ok == 0) {
                return null;
            }
            return new float[] {
                pointer.get(JAVA_FLOAT, 0),
                pointer.get(JAVA_FLOAT, 4),
                pointer.get(JAVA_FLOAT, 8),
                pointer.get(JAVA_FLOAT, 12),
                pointer.get(JAVA_FLOAT, 16),
                pointer.get(JAVA_FLOAT, 20)
            };
        }
    }

    private static int[] readFill(MemorySegment object) throws Throwable {
        if (GET_FILL == null) {
            return new int[] {0, 0, 0, 255};
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment r = arena.allocate(JAVA_INT);
            MemorySegment g = arena.allocate(JAVA_INT);
            MemorySegment b = arena.allocate(JAVA_INT);
            MemorySegment a = arena.allocate(JAVA_INT);
            int ok = (int) GET_FILL.invokeExact(object, r, g, b, a);
            if (ok == 0) {
                return new int[] {0, 0, 0, 255};
            }
            return new int[] {
                r.get(JAVA_INT, 0), g.get(JAVA_INT, 0), b.get(JAVA_INT, 0), a.get(JAVA_INT, 0)
            };
        }
    }

    private static float[] readBounds(MemorySegment object) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment left = arena.allocate(JAVA_FLOAT);
            MemorySegment bottom = arena.allocate(JAVA_FLOAT);
            MemorySegment right = arena.allocate(JAVA_FLOAT);
            MemorySegment top = arena.allocate(JAVA_FLOAT);
            int ok = (int) GET_BOUNDS.invokeExact(object, left, bottom, right, top);
            if (ok == 0) {
                return null;
            }
            return new float[] {
                left.get(JAVA_FLOAT, 0),
                bottom.get(JAVA_FLOAT, 0),
                right.get(JAVA_FLOAT, 0),
                top.get(JAVA_FLOAT, 0)
            };
        }
    }

    private static String readFontName(MemorySegment font) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            long length = (long) GET_FONT_NAME.invokeExact(font, MemorySegment.NULL, 0L);
            if (length <= 0) {
                return "";
            }
            MemorySegment buffer = arena.allocate(length);
            long read = (long) GET_FONT_NAME.invokeExact(font, buffer, length);
            byte[] bytes = new byte[(int) read];
            MemorySegment.copy(buffer, 0, MemorySegment.ofArray(bytes), 0, read);
            int end = bytes.length;
            while (end > 0 && bytes[end - 1] == 0) {
                end--;
            }
            return new String(bytes, 0, end, StandardCharsets.ISO_8859_1);
        }
    }

    private static boolean upright(float[] matrix) {
        if (matrix == null) {
            return false;
        }
        return matrix[0] > 0.01f
                && matrix[3] > 0.01f
                && Math.abs(matrix[1]) <= 0.05f * matrix[0]
                && Math.abs(matrix[2]) <= 0.05f * matrix[3];
    }

    private static boolean isCjk(int codePoint) {
        Character.UnicodeScript script = Character.UnicodeScript.of(codePoint);
        return script == Character.UnicodeScript.HAN
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.HANGUL;
    }

    private static boolean hasCjk(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (isCjk(cp)) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    private static boolean hasCjkPunctuation(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if ((cp >= 0x3000 && cp <= 0x303F) || (cp >= 0xFF00 && cp <= 0xFFEF)) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    private static boolean hasKana(String text) {
        return text.codePoints()
                .anyMatch(cp -> (cp >= 0x3040 && cp <= 0x30FF) || (cp >= 0x31F0 && cp <= 0x31FF));
    }

    private static boolean hasHangul(String text) {
        return text.codePoints().anyMatch(cp -> cp >= 0xAC00 && cp <= 0xD7AF);
    }

    private static boolean hasScript(String text, Character.UnicodeScript script) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (Character.UnicodeScript.of(cp) == script) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    static boolean targetNeedsShaping(String language) {
        if (language == null) {
            return false;
        }
        String lang = language.toLowerCase(Locale.ROOT);
        return lang.startsWith("ar")
                || lang.startsWith("he")
                || lang.startsWith("iw")
                || lang.startsWith("fa")
                || lang.startsWith("ur")
                || lang.startsWith("hi")
                || lang.startsWith("mr")
                || lang.startsWith("ne")
                || lang.startsWith("bn")
                || lang.startsWith("pa")
                || lang.startsWith("gu")
                || lang.startsWith("ta")
                || lang.startsWith("te")
                || lang.startsWith("kn")
                || lang.startsWith("ml")
                || lang.startsWith("si")
                || lang.startsWith("th")
                || lang.startsWith("lo")
                || lang.startsWith("km")
                || lang.startsWith("my")
                || lang.startsWith("bo")
                || lang.startsWith("dz")
                || lang.startsWith("am")
                || lang.startsWith("ti");
    }

    private static boolean needsComplexShaping(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            Character.UnicodeScript script = Character.UnicodeScript.of(cp);
            switch (script) {
                case ARABIC,
                        HEBREW,
                        DEVANAGARI,
                        BENGALI,
                        GURMUKHI,
                        GUJARATI,
                        ORIYA,
                        TAMIL,
                        TELUGU,
                        KANNADA,
                        MALAYALAM,
                        SINHALA,
                        THAI,
                        LAO,
                        TIBETAN,
                        MYANMAR,
                        KHMER,
                        SYRIAC,
                        NKO,
                        MONGOLIAN,
                        ADLAM -> {
                    return true;
                }
                default -> {}
            }
        }
        return false;
    }

    private static int lastCodePoint(CharSequence value) {
        return value.length() == 0 ? 0 : Character.codePointBefore(value, value.length());
    }

    private static int firstCodePoint(String value) {
        return value.isEmpty() ? 0 : value.codePointAt(0);
    }

    private static boolean endsWithWhitespace(CharSequence value) {
        return value.length() > 0 && Character.isWhitespace(value.charAt(value.length() - 1));
    }

    private static boolean startsWithWhitespace(String value) {
        return !value.isEmpty() && Character.isWhitespace(value.charAt(0));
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
            if (cp < 0x20 || cp == 0x7F || cp == 0xFEFF || cp == 0x200B) {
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

    private static float median(List<Float> values) {
        if (values.isEmpty()) {
            return 0f;
        }
        List<Float> copy = new ArrayList<>(values);
        Collections.sort(copy);
        return copy.get(copy.size() / 2);
    }

    private static int modeColor(List<Integer> values) {
        Map<Integer, Integer> counts = new HashMap<>();
        int best = 0;
        int bestCount = 0;
        for (int value : values) {
            int count = counts.merge(value, 1, Integer::sum);
            if (count > bestCount) {
                bestCount = count;
                best = value;
            }
        }
        return best;
    }

    private static int wordCount(String value) {
        String trimmed = value.trim();
        return trimmed.isEmpty() ? 0 : trimmed.split("\\s+").length;
    }

    private static List<String> chunkText(String text) {
        if (text.length() <= MAX_SEGMENT_CHARS) {
            return List.of(text);
        }
        List<String> chunks = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(text.length(), start + MAX_SEGMENT_CHARS);
            if (end < text.length()) {
                int split = lastBoundary(text, start, end);
                if (split > start) {
                    end = split;
                }
            }
            chunks.add(text.substring(start, end).trim());
            start = end;
            while (start < text.length() && Character.isWhitespace(text.charAt(start))) {
                start++;
            }
        }
        return chunks;
    }

    private static int lastBoundary(String text, int start, int limit) {
        int floor = Math.max(start + MAX_SEGMENT_CHARS / 3, start + 1);
        for (int i = limit - 1; i >= floor; i--) {
            char c = text.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == ';' || c == '。' || c == '！' || c == '？'
                    || c == '；') {
                return i + 1;
            }
        }
        for (int i = limit - 1; i >= floor; i--) {
            if (Character.isWhitespace(text.charAt(i))) {
                return i + 1;
            }
        }
        return limit;
    }

    private static List<List<Segment>> batch(
            List<Segment> segments, int maxBlocks, int maxCharacters) {
        List<List<Segment>> batches = new ArrayList<>();
        List<Segment> current = new ArrayList<>();
        int chars = 0;
        for (Segment segment : segments) {
            int length = segment.text().length();
            if (!current.isEmpty()
                    && (current.size() >= maxBlocks || chars + length > maxCharacters)) {
                batches.add(current);
                current = new ArrayList<>();
                chars = 0;
            }
            current.add(segment);
            chars += length;
        }
        if (!current.isEmpty()) {
            batches.add(current);
        }
        return batches;
    }

    private static String joinChunks(List<String> parts) {
        StringBuilder builder = new StringBuilder();
        for (String part : parts) {
            if (builder.isEmpty()) {
                builder.append(part);
                continue;
            }
            if (isCjk(lastCodePoint(builder)) && isCjk(firstCodePoint(part))) {
                builder.append(part);
            } else {
                builder.append(' ').append(part);
            }
        }
        return builder.toString();
    }
}
