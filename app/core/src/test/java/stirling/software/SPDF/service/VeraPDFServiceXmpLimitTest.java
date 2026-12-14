package stirling.software.SPDF.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDMetadata;
import org.junit.jupiter.api.Test;

import stirling.software.SPDF.model.api.security.PDFVerificationResult;
import stirling.software.common.util.XmpUtils;

class VeraPDFServiceXmpLimitTest {

    /** An XMP packet with {@code padding} bytes of whitespace, as packets carry for editing. */
    private static byte[] packet(int padding) {
        String xmp =
                "<?xpacket begin=\"\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>"
                        + "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"></x:xmpmeta>"
                        + " ".repeat(padding)
                        + "<?xpacket end=\"w\"?>";
        return xmp.getBytes(StandardCharsets.UTF_8);
    }

    private static PDMetadata metadata(PDDocument document, int padding) throws IOException {
        PDMetadata metadata = new PDMetadata(document);
        metadata.importXMPMetadata(packet(padding));
        return metadata;
    }

    private static byte[] save(PDDocument document) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        document.save(out);
        return out.toByteArray();
    }

    @Test
    void oversizedCatalogPacketIsNotValidated() throws Exception {
        byte[] pdf;
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage());
            document.getDocumentCatalog().setMetadata(metadata(document, XmpUtils.MAX_XMP_BYTES));
            pdf = save(document);
        }

        List<PDFVerificationResult> results =
                new VeraPDFService().validatePDF(new ByteArrayInputStream(pdf));

        assertThat(results).hasSize(1);
        assertThat(results.getFirst().isCompliant()).isFalse();
        assertThat(results.getFirst().getFailures())
                .extracting(PDFVerificationResult.ValidationIssue::getMessage)
                .singleElement()
                .asString()
                .startsWith("Not validated");
    }

    @Test
    void documentAboveSpoolThresholdIsReadFromTempFileAndCleanedUp() throws Exception {
        byte[] pdf;
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage());
            document.getDocumentCatalog()
                    .setMetadata(metadata(document, VeraPDFService.SPOOL_THRESHOLD_BYTES));
            pdf = save(document);
        }
        assertThat(pdf.length).isGreaterThan(VeraPDFService.SPOOL_THRESHOLD_BYTES);

        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        long spoolsBefore = countSpools(tmp);

        List<PDFVerificationResult> results =
                new VeraPDFService().validatePDF(new ByteArrayInputStream(pdf));

        // The oversized-packet verdict, reached via the spooled file...
        assertThat(results).hasSize(1);
        assertThat(results.getFirst().getFailures())
                .extracting(PDFVerificationResult.ValidationIssue::getMessage)
                .singleElement()
                .asString()
                .startsWith("Not validated");
        // ...and the spool is gone afterwards.
        assertThat(countSpools(tmp)).isEqualTo(spoolsBefore);
    }

    @Test
    void spoolIsDeletedWhenTheInputFailsMidCopy() throws Exception {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        long spoolsBefore = countSpools(tmp);

        byte[] prefix = new byte[VeraPDFService.SPOOL_THRESHOLD_BYTES + 1];
        java.io.InputStream failingTail =
                new java.io.InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException("stream failed mid-spool");
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        throw new IOException("stream failed mid-spool");
                    }
                };
        java.io.InputStream input =
                new java.io.SequenceInputStream(new ByteArrayInputStream(prefix), failingTail);

        assertThat(
                        org.junit.jupiter.api.Assertions.assertThrows(
                                IOException.class, () -> new VeraPDFService().validatePDF(input)))
                .hasMessageContaining("stream failed mid-spool");
        assertThat(countSpools(tmp)).isEqualTo(spoolsBefore);
    }

    @Test
    void spoolIsDeletedWhenValidationFailsOnCorruptDocument() throws Exception {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        long spoolsBefore = countSpools(tmp);

        byte[] corrupt = new byte[VeraPDFService.SPOOL_THRESHOLD_BYTES + 1024];
        java.util.Arrays.fill(corrupt, (byte) 'x');

        try {
            new VeraPDFService().validatePDF(new ByteArrayInputStream(corrupt));
        } catch (Exception expected) {
            // A corrupt >64MB input may either produce an error result or throw.
        }
        assertThat(countSpools(tmp)).isEqualTo(spoolsBefore);
    }

    private static long countSpools(Path tmp) throws IOException {
        try (var entries = Files.list(tmp)) {
            return entries.filter(p -> p.getFileName().toString().startsWith("stirling-verapdf-"))
                    .count();
        }
    }

    @Test
    void oversizedPagePacketIsFound() throws Exception {
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            page.setMetadata(metadata(document, XmpUtils.MAX_XMP_BYTES));

            assertThat(VeraPDFService.hasOversizedXmp(save(document))).isTrue();
        }
    }

    @Test
    void ordinaryPacketsPass() throws Exception {
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            document.getDocumentCatalog().setMetadata(metadata(document, 2_000));
            page.setMetadata(metadata(document, 2_000));

            assertThat(VeraPDFService.hasOversizedXmp(save(document))).isFalse();
        }
    }
}
