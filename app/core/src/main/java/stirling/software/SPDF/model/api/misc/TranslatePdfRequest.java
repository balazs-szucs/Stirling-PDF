package stirling.software.SPDF.model.api.misc;

import io.swagger.v3.oas.annotations.media.Schema;

import lombok.Data;
import lombok.EqualsAndHashCode;

import stirling.software.common.model.api.PDFFile;

@Data
@EqualsAndHashCode(callSuper = true)
public class TranslatePdfRequest extends PDFFile {

    @Schema(
            description =
                    "Output document: 'mono' replaces the text on each page, 'dual' interleaves"
                            + " original and translated pages, 'both' returns a zip with both PDFs.",
            allowableValues = {"mono", "dual", "both"},
            defaultValue = "mono")
    private String outputMode = "mono";

    @Schema(
            description = "Source language code, or 'auto' to let the translation model detect it.",
            defaultValue = "auto")
    private String sourceLanguage = "auto";

    @Schema(
            description = "Target language code (for example 'en', 'de', 'zh-CN', 'ja').",
            defaultValue = "en")
    private String targetLanguage = "en";

    @Schema(
            description =
                    "1-based page ranges to translate, for example '1-3,7'. Blank translates every"
                            + " page.",
            defaultValue = "")
    private String pageRanges = "";

    @Schema(
            description =
                    "Keep formula lines (math fonts and equation-like text) untouched instead of"
                            + " translating them.",
            defaultValue = "true")
    private boolean preserveFormulas = true;
}
