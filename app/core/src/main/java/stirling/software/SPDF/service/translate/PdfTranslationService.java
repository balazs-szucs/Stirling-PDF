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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.font.encoding.WinAnsiEncoding;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget;
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm;
import org.apache.pdfbox.pdmodel.interactive.form.PDChoice;
import org.apache.pdfbox.pdmodel.interactive.form.PDComboBox;
import org.apache.pdfbox.pdmodel.interactive.form.PDField;
import org.apache.pdfbox.pdmodel.interactive.form.PDListBox;
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField;
import org.apache.pdfbox.pdmodel.interactive.form.PDVariableText;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import stirling.software.SPDF.service.translate.PdfLayout.PageGlyphs;
import stirling.software.SPDF.service.translate.PdfLayout.PageLayout;
import stirling.software.SPDF.service.translate.PdfLayout.ShowOp;
import stirling.software.SPDF.service.translate.PdfLayout.TextBlock;
import stirling.software.SPDF.service.translate.PdfTypesetter.TextPlan;
import stirling.software.SPDF.service.translate.TranslationClient.Segment;
import stirling.software.common.model.ApplicationProperties;
import stirling.software.officeconvert.extract.FontInfo;
import stirling.software.officeconvert.extract.Glyph;
import stirling.software.officeconvert.layout.Line;
import stirling.software.officeconvert.layout.LineBuilder;
import stirling.software.officeconvert.layout.LogicalOrder;

/**
 * Layout-preserving PDF translation: extract blocks, batch them through a {@link TranslationClient}
 * with duplicate text de-duplicated, then remove the source glyphs and typeset the translation into
 * the same rectangles. Pages whose content stream does not line up with the extracted operators are
 * left untouched rather than risking text loss.
 */
@Service
@Slf4j
public class PdfTranslationService {

    private static final int MAX_SEGMENT_CHARS = 1600;
    private static final int MIN_BATCH_CHARS = 400;
    private static final Pattern DA_FONT_PATTERN = Pattern.compile("/(\\S+)(\\s+[0-9.]+\\s+Tf)");
    private static final COSName TR_HELV_FONT = COSName.getPDFName("TrHelv");

    private final TranslationClient translationClient;
    private final ApplicationProperties applicationProperties;

    @Autowired
    PdfTranslationService(
            ObjectProvider<TranslationClient> translationClientProvider,
            ApplicationProperties applicationProperties) {
        this(translationClientProvider.getIfAvailable(), applicationProperties);
    }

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
        if (translationClient == null) {
            throw new TranslationException("No translation backend is configured.");
        }
        try {
            TranslationOutcome primary =
                    new PdfiumLayoutTranslator(
                                    options,
                                    translationClient,
                                    applicationProperties.getTranslation())
                            .translate(inputBytes);
            return translateFormFields(primary, options);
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
            return translateFormFields(
                    new TranslationOutcome(output.toByteArray(), report), options);
        }
    }

    private TranslationOutcome translateFormFields(
            TranslationOutcome outcome, TranslateOptions options) {
        if (options.pages().isEmpty()) {
            return outcome;
        }
        try (PDDocument document = Loader.loadPDF(outcome.pdf(), "", null, null)) {
            PDAcroForm form = document.getDocumentCatalog().getAcroForm();
            if (form == null) {
                return outcome;
            }
            Map<PDPage, Integer> pageIndices = new java.util.IdentityHashMap<>();
            Map<COSDictionary, Integer> widgetPages = new java.util.IdentityHashMap<>();
            int idx = 0;
            for (PDPage page : document.getPages()) {
                pageIndices.put(page, idx);
                if (options.pages().contains(idx)) {
                    for (PDAnnotation ann : page.getAnnotations()) {
                        widgetPages.put(ann.getCOSObject(), idx);
                    }
                }
                idx++;
            }
            List<PDField> fields = new ArrayList<>();
            Map<String, String> uniqueTexts = new LinkedHashMap<>();
            List<Segment> segments = new ArrayList<>();
            for (PDField field : form.getFieldTree()) {
                if (!(field instanceof PDTextField)
                        && !(field instanceof PDComboBox)
                        && !(field instanceof PDListBox)) {
                    continue;
                }
                if (field.isReadOnly()) {
                    continue;
                }
                if (field instanceof PDTextField tf && tf.isPassword()) {
                    continue;
                }
                if (!fieldOnSelectedPage(field, pageIndices, widgetPages, options.pages())) {
                    continue;
                }
                boolean hasAny = false;
                if (field instanceof PDChoice choice) {
                    for (String opt : choice.getOptions()) {
                        if (isTranslatableFieldText(opt)) {
                            registerFieldSegment(opt, uniqueTexts, segments);
                            hasAny = true;
                        }
                    }
                    for (String val : choice.getValue()) {
                        if (isTranslatableFieldText(val)) {
                            registerFieldSegment(val, uniqueTexts, segments);
                            hasAny = true;
                        }
                    }
                } else {
                    String value = field.getValueAsString();
                    if (isTranslatableFieldText(value)) {
                        registerFieldSegment(value, uniqueTexts, segments);
                        hasAny = true;
                    }
                }
                if (hasAny) {
                    fields.add(field);
                }
            }
            if (segments.isEmpty()) {
                return outcome;
            }
            ApplicationProperties.Translation config = applicationProperties.getTranslation();
            int concurrency = Math.max(1, config.getConcurrency());
            int maxBatchBlocks = Math.max(1, config.getMaxBlocksPerRequest());
            int maxBatchChars = Math.max(MIN_BATCH_CHARS, config.getMaxCharactersPerRequest());
            AtomicInteger requests = new AtomicInteger();
            AtomicInteger failures = new AtomicInteger();
            BatchOutcome batchOutcome =
                    runBatches(
                            translationClient,
                            batch(segments, maxBatchBlocks, maxBatchChars),
                            concurrency,
                            options.sourceLanguage(),
                            options.targetLanguage(),
                            requests,
                            failures);
            Map<String, String> translated = batchOutcome.translations();
            int updated = 0;
            for (PDField field : fields) {
                try {
                    if (field instanceof PDChoice choice) {
                        List<String> origOpts = choice.getOptions();
                        List<String> newOpts = new ArrayList<>(origOpts.size());
                        boolean optChanged = false;
                        StringBuilder combined = new StringBuilder();
                        for (String opt : origOpts) {
                            String next = lookupFieldTranslation(opt, uniqueTexts, translated);
                            newOpts.add(next);
                            if (!next.equals(opt)) {
                                optChanged = true;
                            }
                            combined.append(next);
                        }
                        List<String> origVals = choice.getValue();
                        List<String> newVals = new ArrayList<>(origVals.size());
                        boolean valChanged = false;
                        for (String val : origVals) {
                            String next = lookupFieldTranslation(val, uniqueTexts, translated);
                            newVals.add(next);
                            if (!next.equals(val)) {
                                valChanged = true;
                            }
                            combined.append(next);
                        }
                        if (optChanged || valChanged) {
                            ensureCompatibleFieldFont(form, choice, combined.toString());
                            if (optChanged) {
                                choice.setOptions(newOpts);
                            }
                            if (!choice.isMultiSelect() && newVals.size() == 1) {
                                choice.setValue(newVals.get(0));
                            } else {
                                choice.setValue(newVals);
                            }
                            updated++;
                        }
                    } else {
                        String sourceValue = field.getValueAsString();
                        String targetValue =
                                lookupFieldTranslation(sourceValue, uniqueTexts, translated);
                        if (!targetValue.equals(sourceValue)) {
                            if (field instanceof PDVariableText vt) {
                                ensureCompatibleFieldFont(form, vt, targetValue);
                            }
                            field.setValue(targetValue);
                            updated++;
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    log.debug(
                            "Could not update form field '{}': {}",
                            field.getFullyQualifiedName(),
                            e.getMessage());
                }
            }
            if (updated == 0) {
                return outcome;
            }
            form.setNeedAppearances(true);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.save(out);
            TranslationReport r = outcome.report();
            return new TranslationOutcome(
                    out.toByteArray(),
                    new TranslationReport(
                            r.pagesSelected(),
                            r.pagesTranslated(),
                            r.blocksTranslated() + updated,
                            r.blocksSkipped(),
                            r.modelRequests() + requests.get(),
                            r.failedRequests() + failures.get(),
                            r.layoutMicros(),
                            r.modelMicros(),
                            r.typesetMicros()));
        } catch (IOException | RuntimeException e) {
            log.debug("Form field translation skipped: {}", e.getMessage());
            return outcome;
        }
    }

    private static boolean isTranslatableFieldText(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String trimmed = value.trim();
        return !trimmed.equalsIgnoreCase("Off")
                && !trimmed.equalsIgnoreCase("Yes")
                && !trimmed.equalsIgnoreCase("On")
                && !FormulaDetector.isNonLinguistic(trimmed);
    }

    private static void registerFieldSegment(
            String text, Map<String, String> uniqueTexts, List<Segment> segments) {
        if (!uniqueTexts.containsKey(text)) {
            String id = "f" + segments.size();
            uniqueTexts.put(text, id);
            segments.add(new Segment(id, text));
        }
    }

    private static String lookupFieldTranslation(
            String source, Map<String, String> uniqueTexts, Map<String, String> translated) {
        String id = uniqueTexts.get(source);
        if (id == null) {
            return source;
        }
        String target = translated.get(id);
        return target == null || target.isBlank() ? source : target;
    }

    /**
     * Subsetted Type0 fonts embedded in AcroForm fields (e.g. pdfcpu CJK forms) remap ASCII bytes
     * to shifted glyph IDs when NeedAppearances regenerates the field with Latin text. Switch to a
     * standard WinAnsi Helvetica face whenever the translated value is WinAnsi-encodable.
     */
    private static void ensureCompatibleFieldFont(
            PDAcroForm form, PDVariableText field, String targetText) throws IOException {
        if (!allWinAnsi(targetText)) {
            return;
        }
        String da = field.getDefaultAppearance();
        if (da == null || da.isBlank()) {
            return;
        }
        Matcher matcher = DA_FONT_PATTERN.matcher(da);
        if (!matcher.find()) {
            return;
        }
        String fontName = matcher.group(1);
        PDResources resources = form.getDefaultResources();
        PDFont existing =
                resources == null ? null : resources.getFont(COSName.getPDFName(fontName));
        if (!(existing instanceof PDType0Font)) {
            return;
        }
        if (resources == null) {
            resources = new PDResources();
            form.setDefaultResources(resources);
        }
        if (resources.getFont(TR_HELV_FONT) == null) {
            resources.put(TR_HELV_FONT, new PDType1Font(Standard14Fonts.FontName.HELVETICA));
        }
        String updatedDa =
                da.substring(0, matcher.start())
                        + "/TrHelv"
                        + matcher.group(2)
                        + da.substring(matcher.end());
        field.setDefaultAppearance(updatedDa);
    }

    private static boolean allWinAnsi(String text) {
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (cp != '\n' && cp != '\r' && cp != '\t' && !WinAnsiEncoding.INSTANCE.contains(cp)) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    private static boolean fieldOnSelectedPage(
            PDField field,
            Map<PDPage, Integer> pageIndices,
            Map<COSDictionary, Integer> widgetPages,
            Set<Integer> selectedPages) {
        for (PDAnnotationWidget widget : field.getWidgets()) {
            if (widgetPages.containsKey(widget.getCOSObject())) {
                return true;
            }
            PDPage page = widget.getPage();
            Integer index = page == null ? null : pageIndices.get(page);
            if (index != null && selectedPages.contains(index)) {
                return true;
            }
        }
        return false;
    }

    public TranslationReport translate(PDDocument document, TranslateOptions options)
            throws IOException {
        if (translationClient == null) {
            throw new TranslationException("No translation backend is configured.");
        }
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
                        translationClient,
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
                            translationClient,
                            batch(missing, maxBatchBlocks, maxBatchChars),
                            concurrency,
                            options.sourceLanguage(),
                            options.targetLanguage(),
                            requestCount,
                            failureCount);
            translations.putAll(retry.translations());
            List<Segment> stillMissing = new ArrayList<>();
            for (Segment segment : missing) {
                if (!translations.containsKey(segment.id())) {
                    stillMissing.add(segment);
                }
            }
            if (!stillMissing.isEmpty() && stillMissing.size() <= 32) {
                BatchOutcome singleRetry =
                        runBatches(
                                translationClient,
                                batch(stillMissing, 1, maxBatchChars),
                                concurrency,
                                options.sourceLanguage(),
                                options.targetLanguage(),
                                requestCount,
                                failureCount);
                translations.putAll(singleRetry.translations());
            }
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
        Map<TextBlock, String> translatedByBlock = new java.util.IdentityHashMap<>();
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
            translatedByBlock.put(block, translated);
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
            plans =
                    resolveCollisions(
                            plans, layout, translatedByBlock, fonts, options.targetLanguage());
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
                        PdfContentRewriter.removeTranslatedText(document, page, layout.rootScope());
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
     * Keep only plans whose lines do not collide with preserved original text or earlier plans.
     * Multi-line plans take priority and conflicting plans try shrinking before falling back to the
     * original source text so columns, formulas, and tight margins stay translated without overlap.
     */
    private static List<TextPlan> resolveCollisions(
            List<TextPlan> plans,
            PageLayout layout,
            Map<TextBlock, String> translatedByBlock,
            DocumentFonts fonts,
            String targetLanguage) {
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
        List<TextPlan> ordered = new ArrayList<>(plans);
        ordered.sort(
                (a, b) -> {
                    int byLines = Integer.compare(b.block().lines.size(), a.block().lines.size());
                    if (byLines != 0) {
                        return byLines;
                    }
                    if (Math.abs(a.block().y1 - b.block().y1) > 0.5f) {
                        return Float.compare(b.block().y1, a.block().y1);
                    }
                    return Float.compare(a.block().x0, b.block().x0);
                });
        float[] retryScales = {0.88f, 0.76f, 0.64f, 0.52f};
        List<TextPlan> accepted = new ArrayList<>();
        for (TextPlan plan : ordered) {
            TextPlan chosen = plan;
            List<float[]> boxes = PdfTypesetter.lineBoxes(chosen);
            if (collidesWithAny(boxes, occupied)) {
                String translated = translatedByBlock.get(plan.block());
                TextPlan shrunk = null;
                if (translated != null) {
                    for (float scale : retryScales) {
                        TextPlan candidate =
                                PdfTypesetter.plan(
                                        plan.block(), translated, fonts, targetLanguage, scale);
                        if (candidate == null) {
                            continue;
                        }
                        List<float[]> candidateBoxes = PdfTypesetter.lineBoxes(candidate);
                        if (!collidesWithAny(candidateBoxes, occupied)) {
                            shrunk = candidate;
                            boxes = candidateBoxes;
                            break;
                        }
                    }
                }
                if (shrunk == null) {
                    for (PdfLayout.TextLine line : plan.block().lines) {
                        for (PdfLayout.Glyph glyph : line.glyphs) {
                            if (glyph.x1() - glyph.x0() > 0.2f && glyph.y1() - glyph.y0() > 0.2f) {
                                occupied.add(
                                        new float[] {
                                            glyph.x0(), glyph.y0(), glyph.x1(), glyph.y1()
                                        });
                            }
                        }
                    }
                    continue;
                }
                chosen = shrunk;
            }
            accepted.add(chosen);
            occupied.addAll(boxes);
        }
        return accepted;
    }

    private static boolean collidesWithAny(List<float[]> boxes, List<float[]> occupied) {
        for (float[] box : boxes) {
            if (box[2] - box[0] < 0.5f || box[3] - box[1] < 0.5f) {
                continue;
            }
            for (float[] other : occupied) {
                if (overlapsSignificantly(box, other)) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean overlapsSignificantly(float[] a, float[] b) {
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

    record BatchOutcome(Map<String, String> translations, Throwable firstError) {}

    static BatchOutcome runBatches(
            TranslationClient translationClient,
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

    static List<List<Segment>> batch(List<Segment> segments, int maxBlocks, int maxCharacters) {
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

    static List<String> chunkText(String text) {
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

    static String joinChunks(List<String> parts) {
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

    static boolean isCjk(int codePoint) {
        Character.UnicodeScript script = Character.UnicodeScript.of(codePoint);
        return script == Character.UnicodeScript.HAN
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.HANGUL;
    }

    static boolean hasRtl(String text) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            byte dir = Character.getDirectionality(cp);
            if (dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT
                    || dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    /**
     * Converts visual-order glyphs on one baseline into logical reading order using Office
     * Convert's BiDi logic so RTL PDFs are sent to the translator in logical word order.
     */
    static String logicalLineText(List<Glyph> glyphs) {
        if (glyphs.isEmpty()) {
            return "";
        }
        List<Line> built = LineBuilder.build(glyphs);
        if (built.isEmpty()) {
            return "";
        }
        if (built.size() == 1) {
            return LogicalOrder.text(built.get(0), 0, true);
        }
        boolean rtl = built.stream().anyMatch(LogicalOrder::rtlBase);
        List<Line> ordered = new ArrayList<>(built);
        if (rtl) {
            ordered.sort((a, b) -> Float.compare(b.right, a.right));
        }
        StringBuilder out = new StringBuilder();
        for (Line line : ordered) {
            String part = LogicalOrder.text(line, 0, true);
            if (part.isBlank()) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append(' ');
            }
            out.append(part.trim());
        }
        return out.toString();
    }

    static Glyph officeGlyph(
            String text,
            float x,
            float width,
            float baseline,
            float size,
            int rgb,
            int seq,
            boolean bold,
            boolean italic) {
        return new Glyph(
                text,
                x,
                Math.max(0f, width),
                baseline,
                size,
                size * 0.8f,
                size * 0.2f,
                FontInfo.DEFAULT,
                rgb,
                seq,
                size * 0.25f,
                bold,
                italic);
    }

    static String normalizeText(String value) {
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
}
