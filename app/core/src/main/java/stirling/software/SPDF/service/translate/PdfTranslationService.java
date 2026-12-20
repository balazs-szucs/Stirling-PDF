package stirling.software.SPDF.service.translate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import stirling.software.SPDF.service.translate.PdfLayout.PageGlyphs;
import stirling.software.SPDF.service.translate.PdfLayout.PageLayout;
import stirling.software.SPDF.service.translate.PdfLayout.ShowOp;
import stirling.software.SPDF.service.translate.PdfLayout.TextBlock;
import stirling.software.SPDF.service.translate.PdfTypesetter.TextPlan;
import stirling.software.SPDF.service.translate.TranslationClient.Segment;
import stirling.software.common.model.ApplicationProperties;

/**
 * Layout-preserving PDF translation: extract blocks, batch them through the configured model with
 * duplicate text de-duplicated, then remove the source glyphs and typeset the translation into the
 * same rectangles. Pages whose content stream does not line up with the extracted operators are
 * left untouched rather than risking text loss.
 */
@Service
@Slf4j
public class PdfTranslationService {

    private static final int MAX_SEGMENT_CHARS = 1600;
    private static final int MIN_BATCH_CHARS = 400;

    private final TranslationClient translationClient;
    private final ApplicationProperties applicationProperties;

    PdfTranslationService(
            TranslationClient translationClient, ApplicationProperties applicationProperties) {
        this.translationClient = translationClient;
        this.applicationProperties = applicationProperties;
    }

    /**
     * Returns true when {@code targetLanguage} requires BiDi reordering or OpenType complex shaping
     * handled via PDFBox and JPDFium HarfBuzz rather than direct PDFium text edits.
     */
    public static boolean targetNeedsShaping(String targetLanguage) {
        return PdfiumLayoutTranslator.targetNeedsShaping(targetLanguage);
    }

    /**
     * Returns true when {@code targetLanguage} uses a complex script with no bundled font for
     * shaped output.
     */
    public static boolean targetScriptUnsupported(String targetLanguage) {
        return ComplexScriptShaper.isUnsupportedTargetLanguage(targetLanguage);
    }

    /**
     * Byte-oriented entry point used by the controller. The PDFium object-model engine is tried
     * first for its better layout and typography preservation; anything it declines or fails on
     * falls back to the PDFBox path without changing the API response.
     */
    public TranslationOutcome translate(byte[] inputBytes, TranslateOptions options)
            throws IOException {
        try {
            return new PdfiumLayoutTranslator(
                            options, translationClient, applicationProperties.getTranslation())
                    .translate(inputBytes);
        } catch (TranslationException e) {
            throw e;
        } catch (PdfiumLayoutTranslator.FallbackException e) {
            log.debug("PDFium translation fallback: {}", e.getMessage());
        } catch (RuntimeException e) {
            log.warn("PDFium translation failed, falling back to PDFBox: {}", e.getMessage());
        }
        try (PDDocument document = Loader.loadPDF(inputBytes, "", null, null)) {
            if (document.isEncrypted()) {
                document.setAllSecurityToBeRemoved(true);
            }
            TranslationReport report = translate(document, options);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            document.save(output);
            return new TranslationOutcome(output.toByteArray(), report);
        }
    }

    public TranslationReport translate(PDDocument document, TranslateOptions options)
            throws IOException {
        ApplicationProperties.Translation config = applicationProperties.getTranslation();
        int maxPages = Math.max(1, config.getMaxPages());
        if (options.pages().isEmpty()) {
            return new TranslationReport(0, 0, 0, 0, 0, 0);
        }
        if (options.pages().size() > maxPages) {
            throw new TranslationException(
                    "Page selection has "
                            + options.pages().size()
                            + " pages, above the configured limit of "
                            + maxPages
                            + " (translation.maxPages).");
        }

        long layoutStart = System.nanoTime();
        Map<Integer, PageGlyphs> glyphs = PdfLayoutExtractor.extract(document, options.pages());
        TreeMap<Integer, PageLayout> layouts = new TreeMap<>();
        List<TextBlock> candidateBlocks = new ArrayList<>();
        for (Map.Entry<Integer, PageGlyphs> entry : new TreeMap<>(glyphs).entrySet()) {
            int pageIndex = entry.getKey();
            PDPage page = document.getPage(pageIndex);
            float width = page.getCropBox().getWidth();
            float height = page.getCropBox().getHeight();
            PageLayout layout =
                    PageLayoutAnalyzer.analyze(
                            entry.getValue(), width, height, options.preserveFormulas());
            if (!layout.blocks().isEmpty()) {
                layouts.put(pageIndex, layout);
                candidateBlocks.addAll(layout.blocks());
            }
        }
        long layoutMicros = (System.nanoTime() - layoutStart) / 1_000;
        if (candidateBlocks.isEmpty()) {
            return new TranslationReport(options.pages().size(), 0, 0, 0, 0, 0, layoutMicros, 0, 0);
        }

        Map<String, List<String>> dedupedTexts = new LinkedHashMap<>();
        List<Segment> segments = new ArrayList<>();
        Map<TextBlock, List<String>> blockChunkIds = new LinkedHashMap<>();
        int nextChunk = 0;
        for (TextBlock block : candidateBlocks) {
            String text = block.text;
            List<String> ids = dedupedTexts.get(text);
            if (ids == null) {
                ids = new ArrayList<>();
                for (String chunk : chunkText(text)) {
                    String id = "s" + nextChunk++;
                    ids.add(id);
                    segments.add(new Segment(id, chunk));
                }
                dedupedTexts.put(text, ids);
            }
            blockChunkIds.put(block, ids);
        }

        int concurrency = Math.max(1, config.getConcurrency());
        int maxBatchBlocks = Math.max(1, config.getMaxBlocksPerRequest());
        int maxBatchChars = Math.max(MIN_BATCH_CHARS, config.getMaxCharactersPerRequest());
        List<List<Segment>> batches = batch(segments, maxBatchBlocks, maxBatchChars);
        AtomicInteger requestCount = new AtomicInteger();
        AtomicInteger failureCount = new AtomicInteger();
        long modelStart = System.nanoTime();
        BatchOutcome outcome =
                runBatches(
                        batches,
                        concurrency,
                        options.sourceLanguage(),
                        options.targetLanguage(),
                        requestCount,
                        failureCount);
        Map<String, String> translations = outcome.translations();
        if (translations.isEmpty()) {
            String detail =
                    outcome.firstError() == null
                            ? "no translated segments were returned"
                            : outcome.firstError().getMessage();
            throw new TranslationException("Translation failed: " + detail, outcome.firstError());
        }
        List<Segment> missing = new ArrayList<>();
        for (Segment segment : segments) {
            if (!translations.containsKey(segment.id())) {
                missing.add(segment);
            }
        }
        if (!missing.isEmpty()) {
            BatchOutcome retry =
                    runBatches(
                            batch(missing, maxBatchBlocks, maxBatchChars),
                            concurrency,
                            options.sourceLanguage(),
                            options.targetLanguage(),
                            requestCount,
                            failureCount);
            translations.putAll(retry.translations());
            if (translations.isEmpty()) {
                String detail =
                        retry.firstError() == null
                                ? "no translated segments were returned"
                                : retry.firstError().getMessage();
                throw new TranslationException("Translation failed: " + detail, retry.firstError());
            }
        }

        long modelMicros = (System.nanoTime() - modelStart) / 1_000;
        long typesetStart = System.nanoTime();
        DocumentFonts fonts = new DocumentFonts(document);
        fonts.observeDocument(candidateBlocks);
        Map<Integer, List<TextPlan>> plansByPage = new TreeMap<>();
        int blocksSkipped = 0;
        for (TextBlock block : candidateBlocks) {
            List<String> ids = blockChunkIds.get(block);
            List<String> parts = new ArrayList<>(ids.size());
            boolean complete = true;
            for (String id : ids) {
                String translated = translations.get(id);
                if (translated == null || translated.isBlank()) {
                    complete = false;
                    break;
                }
                parts.add(translated);
            }
            if (!complete) {
                blocksSkipped++;
                continue;
            }
            String translated = joinChunks(parts);
            TextPlan plan = PdfTypesetter.plan(block, translated, fonts, options.targetLanguage());
            if (plan == null) {
                blocksSkipped++;
                continue;
            }
            plansByPage.computeIfAbsent(block.pageIndex, ignored -> new ArrayList<>()).add(plan);
        }

        int pagesTranslated = 0;
        int blocksTranslated = 0;
        for (Map.Entry<Integer, List<TextPlan>> entry : plansByPage.entrySet()) {
            int pageIndex = entry.getKey();
            List<TextPlan> plans = entry.getValue();
            PageLayout layout = layouts.get(pageIndex);
            if (layout == null || plans.isEmpty()) {
                continue;
            }
            int beforeConflict = plans.size();
            plans = resolveCollisions(plans, layout);
            blocksSkipped += beforeConflict - plans.size();
            if (plans.isEmpty()) {
                continue;
            }
            PDPage page = document.getPage(pageIndex);
            for (TextPlan plan : plans) {
                for (ShowOp op : plan.block().ownedOps) {
                    op.removable = true;
                }
            }
            boolean rewritten;
            try {
                rewritten =
                        PdfContentRewriter.removeTranslatedText(document, page, layout.showOps());
            } catch (IOException | RuntimeException e) {
                log.warn(
                        "Could not rewrite page {} content stream: {}",
                        pageIndex + 1,
                        e.getMessage());
                rewritten = false;
            }
            if (!rewritten) {
                for (TextPlan plan : plans) {
                    for (ShowOp op : plan.block().ownedOps) {
                        op.removable = false;
                    }
                }
                blocksSkipped += plans.size();
                continue;
            }
            try (PDPageContentStream stream =
                    new PDPageContentStream(
                            document, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
                for (TextPlan plan : plans) {
                    PdfTypesetter.draw(stream, plan);
                }
            } catch (IOException | RuntimeException e) {
                throw new TranslationException(
                        "Failed to typeset translated text on page " + (pageIndex + 1) + ".", e);
            }
            pagesTranslated++;
            blocksTranslated += plans.size();
        }

        long typesetMicros = (System.nanoTime() - typesetStart) / 1_000;
        return new TranslationReport(
                options.pages().size(),
                pagesTranslated,
                blocksTranslated,
                blocksSkipped,
                requestCount.get(),
                failureCount.get(),
                layoutMicros,
                modelMicros,
                typesetMicros);
    }

    /**
     * Keep only plans whose lines do not collide with preserved original text or earlier plans. A
     * conflicting plan is dropped so its original text stays in place; this avoids drawing two
     * texts on top of each other in columns, formula-heavy papers and overlapping source blocks.
     */
    private static List<TextPlan> resolveCollisions(List<TextPlan> plans, PageLayout layout) {
        Set<PdfLayout.ShowOp> candidateOps = new java.util.HashSet<>();
        for (TextPlan plan : plans) {
            candidateOps.addAll(plan.block().ownedOps);
        }
        List<float[]> occupied = new ArrayList<>();
        for (PdfLayout.ShowOp op : layout.showOps()) {
            if (candidateOps.contains(op)) {
                continue;
            }
            if (op.hasBounds()) {
                occupied.add(new float[] {op.boundX0, op.boundY0, op.boundX1, op.boundY1});
                continue;
            }
            for (PdfLayout.Glyph glyph : op.glyphs) {
                if (glyph.x1() - glyph.x0() > 0.2f && glyph.y1() - glyph.y0() > 0.2f) {
                    occupied.add(new float[] {glyph.x0(), glyph.y0(), glyph.x1(), glyph.y1()});
                }
            }
        }
        List<TextPlan> accepted = new ArrayList<>();
        for (TextPlan plan : plans) {
            List<float[]> boxes = PdfTypesetter.lineBoxes(plan);
            boolean collides = false;
            for (float[] box : boxes) {
                if (box[2] - box[0] < 0.5f || box[3] - box[1] < 0.5f) {
                    continue;
                }
                for (float[] other : occupied) {
                    if (overlapsSignificantly(box, other)) {
                        collides = true;
                        break;
                    }
                }
                if (collides) {
                    break;
                }
            }
            if (collides) {
                for (PdfLayout.TextLine line : plan.block().lines) {
                    for (PdfLayout.Glyph glyph : line.glyphs) {
                        if (glyph.x1() - glyph.x0() > 0.2f && glyph.y1() - glyph.y0() > 0.2f) {
                            occupied.add(
                                    new float[] {glyph.x0(), glyph.y0(), glyph.x1(), glyph.y1()});
                        }
                    }
                }
            } else {
                accepted.add(plan);
                occupied.addAll(boxes);
            }
        }
        return accepted;
    }

    private static boolean overlapsSignificantly(float[] a, float[] b) {
        float x0 = Math.max(a[0], b[0]);
        float y0 = Math.max(a[1], b[1]);
        float x1 = Math.min(a[2], b[2]);
        float y1 = Math.min(a[3], b[3]);
        if (x1 <= x0 + 0.5f || y1 <= y0 + 0.5f) {
            return false;
        }
        float overlap = (x1 - x0) * (y1 - y0);
        float minArea = Math.min((a[2] - a[0]) * (a[3] - a[1]), (b[2] - b[0]) * (b[3] - b[1]));
        return minArea > 0.5f && overlap / minArea > 0.05f;
    }

    private record BatchOutcome(Map<String, String> translations, Throwable firstError) {}

    private BatchOutcome runBatches(
            List<List<Segment>> batches,
            int concurrency,
            String sourceLanguage,
            String targetLanguage,
            AtomicInteger requestCount,
            AtomicInteger failureCount) {
        if (batches.isEmpty()) {
            return new BatchOutcome(Map.of(), null);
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
                                        return translationClient.translate(
                                                batch, sourceLanguage, targetLanguage);
                                    } finally {
                                        semaphore.release();
                                    }
                                }));
            }
            for (int i = 0; i < futures.size(); i++) {
                requestCount.incrementAndGet();
                try {
                    List<Segment> result = futures.get(i).get();
                    for (Segment segment : result) {
                        translations.put(segment.id(), segment.text());
                    }
                } catch (ExecutionException e) {
                    failureCount.incrementAndGet();
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    if (firstError == null) {
                        firstError = cause;
                    }
                    log.warn(
                            "Translation batch {} of {} failed: {}",
                            i + 1,
                            futures.size(),
                            cause.getMessage());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failureCount.incrementAndGet();
                    if (firstError == null) {
                        firstError = e;
                    }
                    break;
                }
            }
        } finally {
            executor.shutdownNow();
        }
        return new BatchOutcome(translations, firstError);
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

    private static String joinChunks(List<String> parts) {
        StringBuilder builder = new StringBuilder();
        for (String part : parts) {
            if (builder.isEmpty()) {
                builder.append(part);
                continue;
            }
            int last = builder.codePointBefore(builder.length());
            int first = part.codePointAt(0);
            if (isCjk(last) && isCjk(first)) {
                builder.append(part);
            } else {
                builder.append(' ').append(part);
            }
        }
        return builder.toString();
    }

    private static boolean isCjk(int codePoint) {
        Character.UnicodeScript script = Character.UnicodeScript.of(codePoint);
        return script == Character.UnicodeScript.HAN
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.HANGUL;
    }
}
