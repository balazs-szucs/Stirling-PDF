package stirling.software.SPDF.controller.api;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import io.github.pixee.security.Filenames;
import io.swagger.v3.oas.annotations.Operation;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import stirling.software.SPDF.model.api.misc.TranslatePdfRequest;
import stirling.software.SPDF.service.translate.PageRanges;
import stirling.software.SPDF.service.translate.PdfTranslationService;
import stirling.software.SPDF.service.translate.TranslateOptions;
import stirling.software.SPDF.service.translate.TranslationException;
import stirling.software.SPDF.service.translate.TranslationOutcome;
import stirling.software.SPDF.service.translate.TranslationReport;
import stirling.software.common.annotations.AutoJobPostMapping;
import stirling.software.common.annotations.api.MiscApi;
import stirling.software.common.enumeration.ResourceWeight;
import stirling.software.common.model.ApplicationProperties;
import stirling.software.common.model.tool.ToolArity;
import stirling.software.common.model.tool.ToolFormat;
import stirling.software.common.model.tool.ToolIO;
import stirling.software.common.model.tool.ToolIOCase;
import stirling.software.common.model.tool.ToolIOWhen;
import stirling.software.common.service.CustomPDFDocumentFactory;
import stirling.software.common.util.TempFile;
import stirling.software.common.util.TempFileManager;
import stirling.software.common.util.WebResponseUtils;

@MiscApi
@Slf4j
@RequiredArgsConstructor
public class TranslatePdfController {

    private static final String LANGUAGE_PATTERN = "[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*";

    private final CustomPDFDocumentFactory pdfDocumentFactory;
    private final TempFileManager tempFileManager;
    private final PdfTranslationService translationService;
    private final ApplicationProperties applicationProperties;

    @AutoJobPostMapping(
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            value = "/translate-pdf",
            resourceWeight = ResourceWeight.LARGE_WEIGHT)
    @ToolIO(
            produces = ToolFormat.PDF,
            cases =
                    @ToolIOCase(
                            when = @ToolIOWhen(param = "outputMode", matches = "both"),
                            produces = ToolFormat.ZIP,
                            arity = ToolArity.SISO))
    @Operation(
            summary = "Translate a PDF while preserving its layout",
            description =
                    "Extracts text blocks, translates them through the configured translation"
                            + " backend, removes the source text glyphs and typesets the"
                            + " translation into the same rectangles. Formulas, images, vector"
                            + " graphics and layout are kept. Output can be translated-only"
                            + " ('mono'), bilingual alternating pages ('dual') or a zip containing"
                            + " both ('both').")
    public ResponseEntity<Resource> translatePdf(@ModelAttribute TranslatePdfRequest request)
            throws IOException {
        MultipartFile inputFile = request.getFileInput();
        if (inputFile == null || inputFile.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "fileInput is required.");
        }
        String sourceLanguage = normalizeLanguage(request.getSourceLanguage(), "auto", "source");
        String targetLanguage = normalizeLanguage(request.getTargetLanguage(), "en", "target");
        if ("auto".equalsIgnoreCase(targetLanguage)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "targetLanguage must name a language, not auto.");
        }
        if (PdfTranslationService.targetScriptUnsupported(targetLanguage)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Target language '"
                            + targetLanguage
                            + "' is not yet supported for output because no bundled font is"
                            + " available for its script.");
        }
        String outputMode =
                request.getOutputMode() == null
                        ? "mono"
                        : request.getOutputMode().trim().toLowerCase(Locale.ROOT);
        if (!outputMode.equals("mono")
                && !outputMode.equals("dual")
                && !outputMode.equals("both")) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "outputMode must be one of: mono, dual, both.");
        }

        byte[] originalBytes = inputFile.getBytes();
        String baseName = baseName(inputFile.getOriginalFilename());
        Set<Integer> pages;
        try (PDDocument original = pdfDocumentFactory.load(originalBytes)) {
            int pageCount = original.getNumberOfPages();
            if (pageCount == 0) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "The PDF has no pages to translate.");
            }
            try {
                pages = PageRanges.parse(request.getPageRanges(), pageCount);
            } catch (TranslationException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
            }
            int maxPages = Math.max(1, applicationProperties.getTranslation().getMaxPages());
            if (pages.size() > maxPages) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "Page selection has "
                                + pages.size()
                                + " pages, above the configured limit of "
                                + maxPages
                                + " (translation.maxPages).");
            }
        } catch (InvalidPasswordException e) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "PDF is password-protected and cannot be translated.",
                    e);
        } catch (IOException e) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Invalid or corrupted PDF file.", e);
        }
        TranslateOptions options =
                new TranslateOptions(
                        sourceLanguage, targetLanguage, pages, request.isPreserveFormulas());
        TranslationOutcome outcome;
        try {
            outcome = translationService.translate(originalBytes, options);
        } catch (TranslationException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage(), e);
        }
        TranslationReport report = outcome.report();
        log.info(
                "Translated PDF: pages {}/{} translated, {} blocks translated, {} skipped,"
                        + " {} model request(s), {} failed (layout {} ms, model {} ms, typeset"
                        + " {} ms)",
                report.pagesTranslated(),
                report.pagesSelected(),
                report.blocksTranslated(),
                report.blocksSkipped(),
                report.modelRequests(),
                report.failedRequests(),
                report.layoutMicros() / 1000,
                report.modelMicros() / 1000,
                report.typesetMicros() / 1000);
        if ("mono".equals(outputMode)) {
            TempFile output = new TempFile(tempFileManager, ".pdf");
            try {
                Files.write(output.getPath(), outcome.pdf());
            } catch (IOException | RuntimeException e) {
                output.close();
                throw e;
            }
            return WebResponseUtils.pdfFileToWebResponse(output, baseName + "-translated.pdf");
        }
        if ("both".equals(outputMode)) {
            return buildZip(outcome.pdf(), originalBytes, baseName);
        }
        try (PDDocument translated = pdfDocumentFactory.load(outcome.pdf())) {
            PDDocument dual = buildDual(originalBytes, translated);
            return WebResponseUtils.pdfDocToWebResponse(
                    dual, baseName + "-bilingual.pdf", tempFileManager);
        }
    }

    private ResponseEntity<Resource> buildZip(
            byte[] translatedBytes, byte[] originalBytes, String baseName) throws IOException {
        TempFile monoFile = new TempFile(tempFileManager, ".pdf");
        TempFile dualFile = new TempFile(tempFileManager, ".pdf");
        TempFile zipFile = null;
        boolean zipOwnedByResponse = false;
        try {
            Files.write(monoFile.getPath(), translatedBytes);
            try (PDDocument translated = pdfDocumentFactory.load(translatedBytes)) {
                PDDocument dual = buildDual(originalBytes, translated);
                dual.save(dualFile.getFile());
                dual.close();
            }
            zipFile = new TempFile(tempFileManager, ".zip");
            try (ZipOutputStream zip =
                    new ZipOutputStream(Files.newOutputStream(zipFile.getPath()))) {
                addZipEntry(zip, monoFile, baseName + "-translated.pdf");
                addZipEntry(zip, dualFile, baseName + "-bilingual.pdf");
            }
            ResponseEntity<Resource> response =
                    WebResponseUtils.fileToWebResponse(
                            zipFile,
                            baseName + "-translated.zip",
                            MediaType.APPLICATION_OCTET_STREAM);
            zipOwnedByResponse = true;
            return response;
        } finally {
            monoFile.close();
            dualFile.close();
            if (zipFile != null && !zipOwnedByResponse) {
                zipFile.close();
            }
        }
    }

    private PDDocument buildDual(byte[] originalBytes, PDDocument translated) throws IOException {
        PDDocument original = pdfDocumentFactory.load(originalBytes);
        PDDocument dual = new PDDocument();
        try {
            int pageCount = translated.getNumberOfPages();
            for (int i = 0; i < pageCount; i++) {
                dual.importPage(original.getPage(i));
                dual.importPage(translated.getPage(i));
            }
            if (translated.getDocumentInformation() != null) {
                dual.getDocumentInformation()
                        .setTitle(translated.getDocumentInformation().getTitle());
                dual.getDocumentInformation()
                        .setAuthor(translated.getDocumentInformation().getAuthor());
                dual.getDocumentInformation()
                        .setSubject(translated.getDocumentInformation().getSubject());
                dual.getDocumentInformation()
                        .setKeywords(translated.getDocumentInformation().getKeywords());
            }
            return dual;
        } catch (IOException | RuntimeException e) {
            dual.close();
            throw e;
        } finally {
            original.close();
        }
    }

    private static void addZipEntry(ZipOutputStream zip, TempFile file, String name)
            throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        Files.copy(file.getPath(), zip);
        zip.closeEntry();
    }

    private static String normalizeLanguage(String value, String fallback, String field) {
        String normalized = value == null || value.isBlank() ? fallback : value.trim();
        if (normalized.equalsIgnoreCase("auto")) {
            return "auto";
        }
        if (normalized.length() > 35 || !normalized.matches(LANGUAGE_PATTERN)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Invalid "
                            + field
                            + " language code '"
                            + normalized
                            + "'; use a code like en, de, zh-CN or ja.");
        }
        return normalized;
    }

    private static String baseName(String originalFilename) {
        String simple =
                originalFilename == null
                        ? "document.pdf"
                        : Filenames.toSimpleFileName(originalFilename);
        if (simple == null || simple.isBlank()) {
            simple = "document.pdf";
        }
        return simple.replaceFirst("(?i)\\.pdf$", "");
    }
}
