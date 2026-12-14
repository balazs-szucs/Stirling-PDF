package stirling.software.SPDF.controller.api.converters;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;

import lombok.RequiredArgsConstructor;

import stirling.software.SPDF.config.swagger.CsvConversionResponse;
import stirling.software.SPDF.model.api.converters.PdfToCsvRequest;
import stirling.software.SPDF.service.OfficeConversionService;
import stirling.software.common.annotations.AutoJobPostMapping;
import stirling.software.common.enumeration.ResourceWeight;
import stirling.software.common.model.tool.ToolArity;
import stirling.software.common.model.tool.ToolFormat;
import stirling.software.common.model.tool.ToolIO;
import stirling.software.common.service.CustomPDFDocumentFactory;
import stirling.software.common.util.GeneralUtils;
import stirling.software.common.util.TempFile;
import stirling.software.common.util.TempFileManager;
import stirling.software.common.util.WebResponseUtils;
import stirling.software.common.util.ZipBombGuard;
import stirling.software.common.web.MediaType;
import stirling.software.common.web.ResponseEntity;
import stirling.software.officeconvert.OfficeConvert;
import stirling.software.officeconvert.PdfToXlsx;

@stirling.software.common.annotations.HttpEndpoint
@stirling.software.common.web.FormOrQueryParams
@Path("/api/v1/convert")
@Tag(
        name = "Convert",
        description =
                """
                Convert PDFs to and from other formats (Word, images, HTML, Markdown, PDF/A, CBZ/CBR, EML, etc.).

                Typical uses:
                • Turn PDFs into Word or text for editing
                • Convert office files, images, HTML, or email (EML) into PDFs
                • Create PDF/A for long-term archiving
                • Export PDFs as images, HTML, CSV, or Markdown for search, analysis, or reuse
                """)
@RequiredArgsConstructor
public class ExtractCSVController {

    private final CustomPDFDocumentFactory pdfDocumentFactory;
    private final TempFileManager tempFileManager;
    private final OfficeConversionService officeConversionService;

    private static final MediaType CSV = MediaType.parseMediaType("text/csv");

    @POST
    @Path("/pdf/csv")
    @Consumes(MediaType.MULTIPART_FORM_DATA_VALUE)
    @AutoJobPostMapping(resourceWeight = ResourceWeight.LARGE_WEIGHT)
    @CsvConversionResponse
    @ToolIO(produces = ToolFormat.CSV, arity = ToolArity.SIMO)
    @Operation(
            summary = "Extracts the tables in a PDF to CSV",
            description =
                    "Extracts the tables from the selected pages of a PDF. By default each table"
                            + " is its own CSV, zipped when there is more than one; with"
                            + " singleFile, every table goes in one CSV with a blank line between"
                            + " tables. Tables are found with or without ruled borders, and a"
                            + " table that continues across pages stays one table. Scanned pages"
                            + " need OCR first.")
    public ResponseEntity<?> pdfToCsv(@BeanParam PdfToCsvRequest request) throws Exception {
        String baseName =
                GeneralUtils.removeExtension(request.getFileInput().getOriginalFilename());
        boolean singleFile = request.isSingleFile();

        TempFile tempOut = tempFileManager.createManagedTempFile(singleFile ? ".csv" : ".zip");
        try (PDDocument document = pdfDocumentFactory.load(request)) {
            List<Integer> pages = request.getPageNumbersList(document, true);
            if (pages.isEmpty()) {
                tempOut.close();
                return ResponseEntity.noContent().build();
            }
            OfficeConvert.Settings settings =
                    officeConversionService.settings(request.getTableDetection());
            officeConversionService.convertPages(
                    document,
                    pages,
                    tempOut.getPath(),
                    "csv",
                    singleFile ? settings : settings.csvFiles(PdfToXlsx.CsvFiles.PER_TABLE));
        } catch (Exception e) {
            tempOut.close();
            throw e;
        }

        if (singleFile) {
            if (!OfficeConversionService.hasValues(tempOut.getPath())) {
                tempOut.close();
                return ResponseEntity.noContent().build();
            }
            return WebResponseUtils.fileToWebResponse(tempOut, baseName + "_extracted.csv", CSV);
        }
        List<byte[]> tables;
        try {
            tables = tablesInOrder(tempOut.getPath());
        } finally {
            tempOut.close();
        }
        if (tables.isEmpty()) {
            return ResponseEntity.noContent().build();
        }
        if (tables.size() == 1) {
            return WebResponseUtils.bytesToWebResponse(
                    tables.getFirst(), baseName + "_extracted.csv", CSV);
        }
        return WebResponseUtils.bytesToWebResponse(
                zip(tables, baseName),
                baseName + "_extracted.zip",
                MediaType.APPLICATION_OCTET_STREAM);
    }

    static List<byte[]> tablesInOrder(java.nio.file.Path zip) throws IOException {
        List<byte[]> tables = new ArrayList<>();
        ZipBombGuard.Budget budget = new ZipBombGuard.Budget();
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            while (in.getNextEntry() != null) {
                tables.add(budget.readEntry(in));
            }
        }
        return tables;
    }

    private static byte[] zip(List<byte[]> tables, String baseName) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (int i = 0; i < tables.size(); i++) {
                zip.putNextEntry(new ZipEntry(baseName + "_t" + (i + 1) + ".csv"));
                zip.write(tables.get(i));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
