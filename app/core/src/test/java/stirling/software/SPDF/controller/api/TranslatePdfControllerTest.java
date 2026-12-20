package stirling.software.SPDF.controller.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

import stirling.software.SPDF.model.api.misc.TranslatePdfRequest;
import stirling.software.SPDF.service.translate.PdfTranslationService;
import stirling.software.SPDF.service.translate.TranslateOptions;
import stirling.software.SPDF.service.translate.TranslationException;
import stirling.software.SPDF.service.translate.TranslationOutcome;
import stirling.software.SPDF.service.translate.TranslationReport;
import stirling.software.common.model.ApplicationProperties;
import stirling.software.common.service.CustomPDFDocumentFactory;
import stirling.software.common.util.TempFileManager;
import stirling.software.common.util.TempFileRegistry;

@ExtendWith(MockitoExtension.class)
class TranslatePdfControllerTest {

    @TempDir Path tempDir;
    @Mock private CustomPDFDocumentFactory pdfDocumentFactory;
    @Mock private PdfTranslationService translationService;

    private ApplicationProperties properties;
    private TempFileManager tempFileManager;
    private TranslatePdfController controller;

    @BeforeEach
    void setUp() throws IOException {
        properties = new ApplicationProperties();
        properties.getSystem().getTempFileManagement().setBaseTmpDir(tempDir.toString());
        properties.getSystem().getTempFileManagement().setPrefix("translate-test-");
        tempFileManager = new TempFileManager(new TempFileRegistry(), properties);
        controller =
                new TranslatePdfController(
                        pdfDocumentFactory, tempFileManager, translationService, properties);
        lenient()
                .when(pdfDocumentFactory.load(any(byte[].class)))
                .thenAnswer(inv -> Loader.loadPDF(inv.<byte[]>getArgument(0)));
        lenient()
                .when(translationService.translate(any(byte[].class), any(TranslateOptions.class)))
                .thenAnswer(
                        inv ->
                                new TranslationOutcome(
                                        inv.getArgument(0),
                                        new TranslationReport(1, 1, 2, 0, 1, 0)));
    }

    private byte[] pdfBytes(int pages) throws IOException {
        try (PDDocument document = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (int i = 0; i < pages; i++) {
                PDPage page = new PDPage(PDRectangle.LETTER);
                document.addPage(page);
                try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                    stream.beginText();
                    stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    stream.newLineAtOffset(72, 700);
                    stream.showText("Page " + (i + 1));
                    stream.endText();
                }
            }
            document.save(out);
            return out.toByteArray();
        }
    }

    private TranslatePdfRequest request(byte[] bytes, String mode, String target) {
        TranslatePdfRequest request = new TranslatePdfRequest();
        request.setFileInput(
                new MockMultipartFile("fileInput", "sample.pdf", "application/pdf", bytes));
        request.setOutputMode(mode);
        request.setTargetLanguage(target);
        return request;
    }

    private static byte[] readBody(ResponseEntity<Resource> response) throws IOException {
        try (InputStream in = response.getBody().getInputStream()) {
            return in.readAllBytes();
        }
    }

    @Test
    void monoReturnsTranslatedPdfWithSuffixedName() throws Exception {
        ResponseEntity<Resource> response =
                controller.translatePdf(request(pdfBytes(2), "mono", "de"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getContentDisposition().getFilename())
                .contains("sample-translated.pdf");
        byte[] body = readBody(response);
        try (PDDocument result = Loader.loadPDF(body)) {
            assertThat(result.getNumberOfPages()).isEqualTo(2);
        }
    }

    @Test
    void dualInterleavesOriginalAndTranslatedPages() throws Exception {
        ResponseEntity<Resource> response =
                controller.translatePdf(request(pdfBytes(2), "dual", "de"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getContentDisposition().getFilename())
                .contains("sample-bilingual.pdf");
        try (PDDocument result = Loader.loadPDF(readBody(response))) {
            assertThat(result.getNumberOfPages()).isEqualTo(4);
        }
    }

    @Test
    void bothReturnsZipWithMonoAndDualEntries() throws Exception {
        ResponseEntity<Resource> response =
                controller.translatePdf(request(pdfBytes(1), "both", "de"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getContentDisposition().getFilename())
                .contains("sample-translated.zip");
        Map<String, byte[]> entries = new HashMap<>();
        try (ZipInputStream zip =
                new ZipInputStream(new ByteArrayInputStream(readBody(response)))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entries.put(entry.getName(), zip.readAllBytes());
            }
        }
        assertThat(entries.keySet())
                .containsExactlyInAnyOrder("sample-translated.pdf", "sample-bilingual.pdf");
        assertThat(
                        new String(
                                entries.get("sample-translated.pdf"),
                                0,
                                5,
                                StandardCharsets.US_ASCII))
                .isEqualTo("%PDF-");
        try (PDDocument bilingual = Loader.loadPDF(entries.get("sample-bilingual.pdf"))) {
            assertThat(bilingual.getNumberOfPages()).isEqualTo(2);
        }
    }

    @Test
    void validatesRequestAndPageLimit() throws IOException {
        assertThatThrownBy(() -> controller.translatePdf(request(pdfBytes(1), "mono", "e")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Invalid target language");

        assertThatThrownBy(() -> controller.translatePdf(request(pdfBytes(1), "weird", "de")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("outputMode");

        TranslatePdfRequest invalidRange = request(pdfBytes(1), "mono", "de");
        invalidRange.setPageRanges("2-3");
        assertThatThrownBy(() -> controller.translatePdf(invalidRange))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("exceeds");

        properties.getTranslation().setMaxPages(1);
        TranslatePdfRequest tooMany = request(pdfBytes(2), "mono", "de");
        tooMany.setPageRanges("1-2");
        assertThatThrownBy(() -> controller.translatePdf(tooMany))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("limit");
    }

    @Test
    void providerFailureBecomesBadGateway() throws IOException {
        when(translationService.translate(any(byte[].class), any(TranslateOptions.class)))
                .thenThrow(new TranslationException("provider down"));

        assertThatThrownBy(() -> controller.translatePdf(request(pdfBytes(1), "mono", "de")))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(
                        e ->
                                assertThat(((ResponseStatusException) e).getStatusCode())
                                        .isEqualTo(HttpStatus.BAD_GATEWAY));
    }

    @Test
    void missingFileIsBadRequest() {
        TranslatePdfRequest request = new TranslatePdfRequest();
        assertThatThrownBy(() -> controller.translatePdf(request))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("fileInput");
    }

    @Test
    void acceptsShapedTargetLanguagesAndRejectsUnbundledScripts() throws Exception {
        byte[] bytes = pdfBytes(1);
        for (String lang : new String[] {"ar", "he", "hi", "th", "ml", "bo", "ur", "fa"}) {
            assertThat(controller.translatePdf(request(bytes, "mono", lang)).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }
        assertThatThrownBy(() -> controller.translatePdf(request(bytes, "mono", "bn")))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(
                        e ->
                                assertThat(((ResponseStatusException) e).getStatusCode())
                                        .isEqualTo(HttpStatus.BAD_REQUEST))
                .hasMessageContaining("no bundled font");

        TranslatePdfRequest arabicSource = request(bytes, "mono", "en");
        arabicSource.setSourceLanguage("ar");
        assertThat(controller.translatePdf(arabicSource).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void mapsEncryptedAndCorruptPdfErrorsToBadRequest() throws Exception {
        byte[] encrypted;
        try (PDDocument doc = Loader.loadPDF(pdfBytes(1));
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            StandardProtectionPolicy policy =
                    new StandardProtectionPolicy("ownerpw", "secret", new AccessPermission());
            policy.setEncryptionKeyLength(128);
            doc.protect(policy);
            doc.save(out);
            encrypted = out.toByteArray();
        }
        assertThatThrownBy(() -> controller.translatePdf(request(encrypted, "mono", "de")))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(
                        e ->
                                assertThat(((ResponseStatusException) e).getStatusCode())
                                        .isEqualTo(HttpStatus.BAD_REQUEST))
                .hasMessageContaining("password-protected");

        org.mockito.Mockito.reset(pdfDocumentFactory);
        when(pdfDocumentFactory.load(any(byte[].class))).thenThrow(new IOException("bad header"));
        assertThatThrownBy(() -> controller.translatePdf(request(pdfBytes(1), "mono", "de")))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(
                        e ->
                                assertThat(((ResponseStatusException) e).getStatusCode())
                                        .isEqualTo(HttpStatus.BAD_REQUEST))
                .hasMessageContaining("Invalid or corrupted PDF");
    }
}
