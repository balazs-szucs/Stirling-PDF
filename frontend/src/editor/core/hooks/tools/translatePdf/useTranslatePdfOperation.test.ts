import { describe, expect, test } from "vitest";
import {
  buildTranslatePdfFormData,
  translatePdfFromApiParams,
  translatePdfToApiParams,
} from "@editor/hooks/tools/translatePdf/useTranslatePdfOperation";
import {
  defaultParameters,
  isValidPageRanges,
  type TranslatePdfParameters,
  validateTranslatePdfParameters,
} from "@editor/hooks/tools/translatePdf/useTranslatePdfParameters";

const params = (
  overrides: Partial<TranslatePdfParameters> = {},
): TranslatePdfParameters => ({
  ...defaultParameters,
  ...overrides,
});

describe("translatePdf parameter mapping", () => {
  test("maps all fields to the API request", () => {
    const api = translatePdfToApiParams(
      params({
        sourceLanguage: "en",
        targetLanguage: "zh-CN",
        outputMode: "both",
        pageRanges: " 1-3,7 ",
        preserveFormulas: false,
      }),
    );

    expect(api).toEqual({
      sourceLanguage: "en",
      targetLanguage: "zh-CN",
      outputMode: "both",
      pageRanges: "1-3,7",
      preserveFormulas: false,
    });
  });

  test("round-trips saved automation parameters", () => {
    const original = params({
      sourceLanguage: "de",
      targetLanguage: "fr",
      outputMode: "dual",
      pageRanges: "2",
      preserveFormulas: false,
    });

    expect(translatePdfFromApiParams(translatePdfToApiParams(original))).toEqual(
      original,
    );
  });

  test("builds multipart form data with the file input", () => {
    const file = new File(["%PDF-1.7"], "doc.pdf", { type: "application/pdf" });
    const form = buildTranslatePdfFormData(
      params({ targetLanguage: "ja", outputMode: "dual" }),
      file,
    );

    expect(form.get("fileInput")).toBe(file);
    expect(form.get("targetLanguage")).toBe("ja");
    expect(form.get("outputMode")).toBe("dual");
    expect(form.get("preserveFormulas")).toBe("true");
  });

  test("validates target language and output mode", () => {
    expect(validateTranslatePdfParameters(params())).toBe(true);
    expect(
      validateTranslatePdfParameters(params({ targetLanguage: "auto" })),
    ).toBe(false);
    expect(
      validateTranslatePdfParameters(params({ targetLanguage: "" })),
    ).toBe(false);
    expect(
      validateTranslatePdfParameters(params({ targetLanguage: "ar" })),
    ).toBe(true);
    expect(
      validateTranslatePdfParameters(params({ targetLanguage: "bn" })),
    ).toBe(false);
    expect(
      validateTranslatePdfParameters(params({ sourceLanguage: "ar" })),
    ).toBe(true);
    expect(isValidPageRanges("")).toBe(true);
    expect(isValidPageRanges("1-3,7")).toBe(true);
    expect(isValidPageRanges("abc")).toBe(false);
    expect(isValidPageRanges("0")).toBe(false);
    expect(isValidPageRanges("3-1")).toBe(false);
    expect(validateTranslatePdfParameters(params({ pageRanges: "abc" }))).toBe(
      false,
    );
  });
});
