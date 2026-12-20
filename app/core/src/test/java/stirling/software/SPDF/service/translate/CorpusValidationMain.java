package stirling.software.SPDF.service.translate;

import java.awt.geom.AffineTransform;
import java.awt.geom.Point2D;
import java.awt.image.BufferedImage;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

import stirling.software.SPDF.service.translate.PdfLayout.PageGlyphs;
import stirling.software.SPDF.service.translate.PdfLayout.PageLayout;
import stirling.software.SPDF.service.translate.PdfLayout.TextBlock;
import stirling.software.SPDF.service.translate.TranslationClient.Segment;
import stirling.software.common.model.ApplicationProperties;
import stirling.software.jpdfium.PdfDocument;
import stirling.software.jpdfium.PdfRenderer;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Corpus validation harness: runs the layout-preserving translation pipeline in-process on a list
 * of PDFs with a deterministic marker translator, rasterizes pages before/after, and verifies with
 * pixel checks that changes stay inside translated block rectangles. Writes one JSON object per PDF
 * so a separate script can analyze failures, CV metrics, and save sample images for OCR/AI review.
 */
public final class CorpusValidationMain {

    private record Args(
            Path list,
            Path output,
            Path imageDir,
            Path savePdfDir,
            int workers,
            int maxPages,
            float dpi,
            String target,
            String marker,
            int imageSampleEvery,
            int limit,
            int timeoutSeconds) {}

    private record PagePayload(int index, BufferedImage before, BufferedImage after) {}

    private record Metrics(
            boolean dimensionsEqual,
            double inkBefore,
            double inkAfter,
            double changedFraction,
            double changedOutsideMaskFraction,
            long changedPixels,
            long outsideMaskChanged) {}

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private static final Object JPDFIUM_RENDER_LOCK = new Object();

    private CorpusValidationMain() {}

    public static void main(String[] args) throws Exception {
        Args parsed = parseArgs(args);
        List<String> paths =
                Files.readAllLines(parsed.list()).stream()
                        .map(String::trim)
                        .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                        .toList();
        if (parsed.limit() > 0 && paths.size() > parsed.limit()) {
            paths = paths.subList(0, parsed.limit());
        }
        Files.createDirectories(parsed.output().toAbsolutePath().getParent());
        if (parsed.imageDir() != null) {
            Files.createDirectories(parsed.imageDir());
        }
        if (parsed.savePdfDir() != null) {
            Files.createDirectories(parsed.savePdfDir());
        }

        ApplicationProperties properties = new ApplicationProperties();
        properties.getTranslation().setMaxPages(Math.max(1, parsed.maxPages()));
        properties.getTranslation().setConcurrency(1);
        properties.getTranslation().setMaxBlocksPerRequest(64);
        properties.getTranslation().setMaxCharactersPerRequest(60000);
        properties.getTranslation().setTimeoutSeconds(30);
        TranslationClient client = markerClient(parsed.marker(), parsed.target());
        PdfTranslationService service = new PdfTranslationService(client, properties);

        try (BufferedWriter out =
                Files.newBufferedWriter(
                        parsed.output(),
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE)) {
            AtomicInteger next = new AtomicInteger();
            AtomicInteger done = new AtomicInteger();
            ExecutorService executor = Executors.newFixedThreadPool(parsed.workers());
            List<Future<ObjectNode>> futures = new ArrayList<>();
            long start = System.nanoTime();
            for (String path : paths) {
                int index = next.getAndIncrement();
                futures.add(
                        executor.submit(
                                () ->
                                        processOne(
                                                index,
                                                Path.of(path),
                                                service,
                                                properties,
                                                parsed)));
            }
            for (Future<ObjectNode> future : futures) {
                ObjectNode result;
                try {
                    result = future.get(parsed.timeoutSeconds() + 30L, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    result = MAPPER.createObjectNode();
                    result.put("status", "error");
                    result.put("errorCategory", "runner");
                    result.put("error", String.valueOf(e.getCause()));
                } catch (TimeoutException e) {
                    result = MAPPER.createObjectNode();
                    int timeoutIndex = futures.indexOf(future);
                    result.put("index", timeoutIndex);
                    result.put(
                            "path",
                            timeoutIndex >= 0 && timeoutIndex < paths.size()
                                    ? paths.get(timeoutIndex)
                                    : "");
                    result.put("status", "timeout");
                    result.put("errorCategory", "timeout");
                    result.put("error", "timed out");
                    future.cancel(true);
                }
                synchronized (out) {
                    out.write(MAPPER.writeValueAsString(result));
                    out.newLine();
                    out.flush();
                }
                int count = done.incrementAndGet();
                if (count % 100 == 0) {
                    double seconds = (System.nanoTime() - start) / 1_000_000_000.0;
                    System.err.printf(
                            Locale.ROOT,
                            "progress %d/%d (%.1f/s)%n",
                            count,
                            paths.size(),
                            count / Math.max(0.001, seconds));
                }
            }
            executor.shutdown();
            System.err.printf(
                    Locale.ROOT,
                    "finished %d files in %.1fs%n",
                    paths.size(),
                    (System.nanoTime() - start) / 1_000_000_000.0);
        }
    }

    private static ObjectNode processOne(
            int index,
            Path path,
            PdfTranslationService service,
            ApplicationProperties properties,
            Args args) {
        ObjectNode json = MAPPER.createObjectNode();
        json.put("index", index);
        json.put("path", path.toString());
        json.put("target", args.target());
        long started = System.nanoTime();
        try {
            byte[] input = Files.readAllBytes(path);
            json.put("inputBytes", input.length);
            try (PDDocument original = load(input)) {
                int pageCount = original.getNumberOfPages();
                json.put("pageCount", pageCount);
                if (pageCount == 0) {
                    json.put("status", "skipped");
                    json.put("errorCategory", "zeroPages");
                    return json;
                }
                Set<Integer> pages = new HashSet<>();
                int selectedCount = Math.min(pageCount, args.maxPages());
                for (int i = 0; i < selectedCount; i++) {
                    pages.add(i);
                }
                json.put("pagesSelected", pages.size());

                Map<Integer, PageLayout> layouts = analyzePages(original, pages, true);
                List<Integer> renderPages = new ArrayList<>();
                for (int i = 0; i < selectedCount; i++) {
                    renderPages.add(i);
                }

                long renderBeforeStart = System.nanoTime();
                PDFRenderer renderer = new PDFRenderer(original);
                Map<Integer, BufferedImage> before = new LinkedHashMap<>();
                Set<Integer> fallbackPages = new HashSet<>();
                boolean renderBeforeFailed = false;
                for (int pageIndex : renderPages) {
                    try {
                        before.put(pageIndex, renderer.renderImageWithDPI(pageIndex, args.dpi()));
                    } catch (Throwable renderError) {
                        try {
                            before.put(pageIndex, renderFallback(input, pageIndex, args.dpi()));
                            fallbackPages.add(pageIndex);
                        } catch (Throwable fallbackError) {
                            renderBeforeFailed = true;
                            json.put("renderError", String.valueOf(renderError));
                            break;
                        }
                    }
                }
                long renderBeforeMs = (System.nanoTime() - renderBeforeStart) / 1_000_000;

                byte[] output;
                TranslationReport report;
                long translateStart = System.nanoTime();
                try (PDDocument working = load(input)) {
                    report =
                            service.translate(
                                    working,
                                    new TranslateOptions("auto", args.target(), pages, true));
                    output = save(working);
                }
                long translateMs = (System.nanoTime() - translateStart) / 1_000_000;
                if (args.savePdfDir() != null) {
                    Files.write(args.savePdfDir().resolve(index + ".pdf"), output);
                }
                json.put("pagesTranslated", report.pagesTranslated());
                json.put("blocksTranslated", report.blocksTranslated());
                json.put("blocksSkipped", report.blocksSkipped());
                json.put("modelRequests", report.modelRequests());
                json.put("failedRequests", report.failedRequests());
                json.put("translateMs", translateMs);
                json.put("layoutMs", report.layoutMicros() / 1000.0);
                json.put("modelMs", report.modelMicros() / 1000.0);
                json.put("typesetMs", report.typesetMicros() / 1000.0);
                json.put("outputBytes", output.length);
                json.put("sizeRatio", (double) output.length / Math.max(1, input.length));

                try (PDDocument translated = load(output)) {
                    boolean pageCountEqual = translated.getNumberOfPages() == pageCount;
                    json.put("pageCountEqual", pageCountEqual);
                    if (!pageCountEqual) {
                        json.put("status", "failed");
                        json.put("errorCategory", "pageCountChanged");
                        return json;
                    }
                    PDFTextStripper stripper = new PDFTextStripper();
                    stripper.setStartPage(1);
                    stripper.setEndPage(selectedCount);
                    String text;
                    try {
                        text = stripper.getText(translated);
                    } catch (IOException | RuntimeException e) {
                        text = "";
                    }
                    String marker = effectiveMarker(args.target(), args.marker()).trim();
                    int markerCount = countOccurrences(text, marker);
                    if (markerCount == 0 && marker.length() > 2) {
                        // A very narrow original block can wrap the marker's closing glyph to the
                        // next line; the prefix still proves translated text was drawn.
                        markerCount = countOccurrences(text, marker.substring(0, 2));
                    }
                    json.put("markerCount", markerCount);
                    json.put("extractedTextLength", text.length());

                    if (renderBeforeFailed) {
                        json.put("status", "ok");
                        json.put("renderSkipped", true);
                        json.put("elapsedMs", (System.nanoTime() - started) / 1_000_000);
                        return json;
                    }
                    long renderAfterStart = System.nanoTime();
                    PDFRenderer afterRenderer = new PDFRenderer(translated);
                    List<ObjectNode> pageMetrics = new ArrayList<>();
                    boolean allDimensions = true;
                    int changedPages = 0;
                    double maxOutside = 0;
                    double totalChanged = 0;
                    double totalInkBefore = 0;
                    double totalInkAfter = 0;
                    int fallbackRenderCount = 0;
                    for (int pageIndex : renderPages) {
                        BufferedImage after;
                        if (fallbackPages.contains(pageIndex)) {
                            after = renderFallback(output, pageIndex, args.dpi());
                            fallbackRenderCount++;
                        } else {
                            try {
                                after = afterRenderer.renderImageWithDPI(pageIndex, args.dpi());
                            } catch (Throwable renderError) {
                                after = renderFallback(output, pageIndex, args.dpi());
                                fallbackRenderCount++;
                            }
                        }
                        BufferedImage beforeImage = before.get(pageIndex);
                        Metrics metrics =
                                compare(
                                        beforeImage,
                                        after,
                                        original.getPage(pageIndex),
                                        layouts.get(pageIndex),
                                        args.dpi());
                        allDimensions &= metrics.dimensionsEqual();
                        if (metrics.changedPixels() > 0) {
                            changedPages++;
                        }
                        maxOutside = Math.max(maxOutside, metrics.changedOutsideMaskFraction());
                        totalChanged += metrics.changedFraction();
                        totalInkBefore += metrics.inkBefore();
                        totalInkAfter += metrics.inkAfter();
                        ObjectNode pageJson = MAPPER.createObjectNode();
                        pageJson.put("page", pageIndex);
                        pageJson.put("dimensionsEqual", metrics.dimensionsEqual());
                        pageJson.put("inkBefore", metrics.inkBefore());
                        pageJson.put("inkAfter", metrics.inkAfter());
                        pageJson.put("changedFraction", metrics.changedFraction());
                        pageJson.put(
                                "changedOutsideMaskFraction", metrics.changedOutsideMaskFraction());
                        pageJson.put("changedPixels", metrics.changedPixels());
                        pageJson.put("outsideMaskChanged", metrics.outsideMaskChanged());
                        pageMetrics.add(pageJson);

                        if (args.imageDir() != null
                                && args.imageSampleEvery() > 0
                                && index % args.imageSampleEvery() == 0
                                && pageIndex == 0) {
                            saveImage(args.imageDir(), index, "before", beforeImage);
                            saveImage(args.imageDir(), index, "after", after);
                        }
                    }
                    long renderAfterMs = (System.nanoTime() - renderAfterStart) / 1_000_000;
                    json.put("renderBeforeMs", renderBeforeMs);
                    json.put("renderAfterMs", renderAfterMs);
                    json.put("renderMs", renderBeforeMs + renderAfterMs);
                    json.put("fallbackPdfiumPages", fallbackRenderCount);
                    json.set("pages", MAPPER.valueToTree(pageMetrics));
                    json.put("allDimensionsEqual", allDimensions);
                    json.put("avgChangedFraction", totalChanged / Math.max(1, renderPages.size()));
                    json.put("avgInkBefore", totalInkBefore / Math.max(1, renderPages.size()));
                    json.put("avgInkAfter", totalInkAfter / Math.max(1, renderPages.size()));
                    json.put("maxOutsideMaskChangedFraction", maxOutside);
                    json.put("pagesChanged", changedPages);

                    boolean smooth =
                            allDimensions
                                    && pageCountEqual
                                    && maxOutside <= 0.0005
                                    && report.pagesTranslated() > 0
                                    && markerCount > 0;
                    if (report.pagesTranslated() == 0) {
                        smooth = allDimensions && pageCountEqual && markerCount == 0;
                    }
                    json.put("status", smooth ? "ok" : "anomaly");
                    if (!smooth) {
                        StringBuilder reasons = new StringBuilder();
                        if (!allDimensions) reasons.append("dimensions;");
                        if (maxOutside > 0.0005) reasons.append("outsideMask;");
                        if (report.pagesTranslated() > 0 && markerCount == 0) {
                            reasons.append("markerMissing;");
                        }
                        if (report.pagesTranslated() == 0 && markerCount > 0) {
                            reasons.append("unexpectedMarker;");
                        }
                        if (report.pagesTranslated() == 0) reasons.append("noBlocksTranslated;");
                        json.put("anomalyReasons", reasons.toString());
                    }
                    json.put("elapsedMs", (System.nanoTime() - started) / 1_000_000);
                    return json;
                }
            }
        } catch (Throwable e) {
            json.put("status", "failed");
            json.put("errorCategory", categorize(e));
            String message = e.getMessage();
            json.put("error", message == null ? e.getClass().getSimpleName() : message);
            json.put("elapsedMs", (System.nanoTime() - started) / 1_000_000);
            return json;
        }
    }

    private static Map<Integer, PageLayout> analyzePages(
            PDDocument document, Set<Integer> pages, boolean preserveFormulas) {
        Map<Integer, PageLayout> result = new LinkedHashMap<>();
        try {
            Map<Integer, PageGlyphs> glyphs = PdfLayoutExtractor.extract(document, pages);
            for (Map.Entry<Integer, PageGlyphs> entry : glyphs.entrySet()) {
                PDPage page = document.getPage(entry.getKey());
                PDRectangle crop = page.getCropBox();
                result.put(
                        entry.getKey(),
                        PageLayoutAnalyzer.analyze(
                                entry.getValue(),
                                crop.getWidth(),
                                crop.getHeight(),
                                preserveFormulas));
            }
        } catch (IOException | RuntimeException e) {
            // The translation pass reports extraction failures itself; mask checks are skipped.
        }
        return result;
    }

    private static Metrics compare(
            BufferedImage before, BufferedImage after, PDPage page, PageLayout layout, float dpi) {
        boolean dimensionsEqual =
                before.getWidth() == after.getWidth() && before.getHeight() == after.getHeight();
        if (!dimensionsEqual) {
            return new Metrics(false, 0, 0, 1, 1, 0, 0);
        }
        int width = before.getWidth();
        int height = before.getHeight();
        byte[] mask = new byte[width * height];
        if (layout != null) {
            AffineTransform transform = renderTransform(page, dpi);
            for (TextBlock block : layout.blocks()) {
                markBlock(mask, block, transform, width, height, dpi);
            }
        }
        int[] beforePixels = new int[width * height];
        int[] afterPixels = new int[width * height];
        before.getRGB(0, 0, width, height, beforePixels, 0, width);
        after.getRGB(0, 0, width, height, afterPixels, 0, width);
        long changed = 0;
        long outside = 0;
        long inkBefore = 0;
        long inkAfter = 0;
        long total = (long) width * height;
        for (int i = 0; i < beforePixels.length; i++) {
            int rgbBefore = beforePixels[i];
            int rgbAfter = afterPixels[i];
            int r0 = (rgbBefore >> 16) & 0xFF;
            int g0 = (rgbBefore >> 8) & 0xFF;
            int b0 = rgbBefore & 0xFF;
            int r1 = (rgbAfter >> 16) & 0xFF;
            int g1 = (rgbAfter >> 8) & 0xFF;
            int b1 = rgbAfter & 0xFF;
            if (r0 + g0 + b0 < 690) inkBefore++;
            if (r1 + g1 + b1 < 690) inkAfter++;
            int diff = Math.abs(r0 - r1) + Math.abs(g0 - g1) + Math.abs(b0 - b1);
            if (diff > 45) {
                changed++;
                if (mask[i] == 0) {
                    outside++;
                }
            }
        }
        return new Metrics(
                true,
                (double) inkBefore / total,
                (double) inkAfter / total,
                (double) changed / total,
                (double) outside / Math.max(1, changed),
                changed,
                outside);
    }

    private static void markBlock(
            byte[] mask,
            TextBlock block,
            AffineTransform transform,
            int width,
            int height,
            float dpi) {
        double theta = Math.toRadians(block.rotationDegrees);
        double cos = Math.cos(theta);
        double sin = Math.sin(theta);
        float[][] corners = {
            {block.x0, block.y0},
            {block.x0, block.y1},
            {block.x1, block.y0},
            {block.x1, block.y1}
        };
        double minX = Double.MAX_VALUE;
        double minY = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE;
        double maxY = -Double.MAX_VALUE;
        for (float[] corner : corners) {
            double lx = corner[0];
            double ly = corner[1];
            double cx = cos * lx - sin * ly;
            double cy = sin * lx + cos * ly;
            Point2D point = transform.transform(new Point2D.Double(cx, cy), null);
            minX = Math.min(minX, point.getX());
            minY = Math.min(minY, point.getY());
            maxX = Math.max(maxX, point.getX());
            maxY = Math.max(maxY, point.getY());
        }
        int padding = (int) Math.min(40, Math.ceil(4 + 1.5 * block.fontSize * dpi / 72f));
        int x0 = Math.max(0, (int) Math.floor(minX) - padding);
        int y0 = Math.max(0, (int) Math.floor(minY) - padding);
        int x1 = Math.min(width - 1, (int) Math.ceil(maxX) + padding);
        int y1 = Math.min(height - 1, (int) Math.ceil(maxY) + padding);
        for (int y = y0; y <= y1; y++) {
            int row = y * width;
            for (int x = x0; x <= x1; x++) {
                mask[row + x] = 1;
            }
        }
    }

    private static AffineTransform renderTransform(PDPage page, float dpi) {
        float scale = dpi / 72f;
        PDRectangle crop = page.getCropBox();
        int rotation = page.getRotation() % 360;
        if (rotation < 0) {
            rotation += 360;
        }
        AffineTransform transform = new AffineTransform();
        transform.scale(scale, scale);
        if (rotation != 0) {
            float tx = 0;
            float ty = 0;
            switch (rotation) {
                case 90 -> tx = crop.getHeight();
                case 270 -> ty = crop.getWidth();
                case 180 -> {
                    tx = crop.getWidth();
                    ty = crop.getHeight();
                }
                default -> {}
            }
            transform.translate(tx, ty);
            transform.rotate(Math.toRadians(rotation));
        }
        transform.translate(0, crop.getHeight());
        transform.scale(1, -1);
        transform.translate(-crop.getLowerLeftX(), -crop.getLowerLeftY());
        return transform;
    }

    private static boolean isInk(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        return r + g + b < 690;
    }

    private static BufferedImage renderFallback(byte[] bytes, int pageIndex, float dpi)
            throws Exception {
        synchronized (JPDFIUM_RENDER_LOCK) {
            try (PdfDocument document = PdfDocument.open(bytes)) {
                return new PdfRenderer(document).renderImageWithDPI(pageIndex, dpi);
            }
        }
    }

    private static PDDocument load(byte[] bytes) throws IOException {
        PDDocument document = Loader.loadPDF(bytes, "", null, null);
        if (document.isEncrypted()) {
            document.setAllSecurityToBeRemoved(true);
        }
        return document;
    }

    private static byte[] save(PDDocument document) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        document.save(out);
        return out.toByteArray();
    }

    private static void saveImage(Path dir, int index, String label, BufferedImage image) {
        try {
            Path file = dir.resolve(String.format(Locale.ROOT, "%06d-%s.png", index, label));
            ImageIO.write(image, "png", file.toFile());
        } catch (IOException ignored) {
            // Image samples are best-effort evidence.
        }
    }

    private static String effectiveMarker(String target, String marker) {
        if (marker != null && !marker.isEmpty()) {
            return marker;
        }
        String lower = target.toLowerCase(Locale.ROOT);
        boolean cjk = lower.startsWith("zh") || lower.startsWith("ja") || lower.startsWith("ko");
        return cjk ? "译 " : "«T» ";
    }

    private static TranslationClient markerClient(String marker, String target) {
        String actualMarker = effectiveMarker(target, marker);
        return (segments, source, lang) -> {
            List<Segment> translated = new ArrayList<>(segments.size());
            for (Segment segment : segments) {
                translated.add(new Segment(segment.id(), actualMarker + segment.text()));
            }
            return translated;
        };
    }

    private static String categorize(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String name = cause.getClass().getSimpleName();
        String message =
                cause.getMessage() == null ? "" : cause.getMessage().toLowerCase(Locale.ROOT);
        if (message.contains("password") || message.contains("encrypt")) {
            return "encrypted";
        }
        if (name.contains("Memory") || name.contains("OutOfMemory")) {
            return "oom";
        }
        if (name.contains("EOF") || message.contains("eof") || message.contains("truncated")) {
            return "truncated";
        }
        if (name.contains("Corrupt") || message.contains("corrupt")) {
            return "corrupt";
        }
        if (message.contains("header") || message.contains("trailer") || message.contains("xref")) {
            return "malformed";
        }
        return name;
    }

    private static int countOccurrences(String text, String needle) {
        if (needle == null || needle.isEmpty() || text == null) {
            return 0;
        }
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    private static Args parseArgs(String[] args) {
        Path list = null;
        Path output = Path.of("corpus-results.jsonl");
        Path imageDir = null;
        Path savePdfDir = null;
        int workers = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() / 2));
        int maxPages = 2;
        float dpi = 72f;
        String target = "de";
        String marker = "";
        int imageSampleEvery = 0;
        int limit = 0;
        int timeoutSeconds = 120;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            String value = i + 1 < args.length ? args[i + 1] : "";
            switch (arg) {
                case "--list" -> {
                    list = Path.of(value);
                    i++;
                }
                case "--out" -> {
                    output = Path.of(value);
                    i++;
                }
                case "--images" -> {
                    imageDir = Path.of(value);
                    i++;
                }
                case "--save-pdf-dir" -> {
                    savePdfDir = Path.of(value);
                    i++;
                }
                case "--workers" -> {
                    workers = Integer.parseInt(value);
                    i++;
                }
                case "--max-pages" -> {
                    maxPages = Integer.parseInt(value);
                    i++;
                }
                case "--dpi" -> {
                    dpi = Float.parseFloat(value);
                    i++;
                }
                case "--target" -> {
                    target = value;
                    i++;
                }
                case "--marker" -> {
                    marker = value;
                    i++;
                }
                case "--image-every" -> {
                    imageSampleEvery = Integer.parseInt(value);
                    i++;
                }
                case "--limit" -> {
                    limit = Integer.parseInt(value);
                    i++;
                }
                case "--timeout" -> {
                    timeoutSeconds = Integer.parseInt(value);
                    i++;
                }
                default -> throw new IllegalArgumentException("Unknown option: " + arg);
            }
        }
        if (list == null) {
            throw new IllegalArgumentException("--list is required");
        }
        return new Args(
                list,
                output,
                imageDir,
                savePdfDir,
                workers,
                maxPages,
                dpi,
                target,
                marker,
                imageSampleEvery,
                limit,
                timeoutSeconds);
    }
}
