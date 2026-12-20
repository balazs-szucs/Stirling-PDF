import { useCallback } from "react";
import { useTranslation } from "react-i18next";
import {
  useToolOperation,
  defineSingleFileTool,
} from "@editor/hooks/tools/shared/useToolOperation";
import {
  objectToFormData,
  type ToolApiParams,
  type ToolEndpoint,
} from "@editor/hooks/tools/shared/toolApiMapping";
import { useToolResources } from "@editor/hooks/tools/shared/useToolResources";
import { getFilenameFromHeaders } from "@editor/utils/fileResponseUtils";
import { createStandardErrorHandler } from "@editor/utils/toolErrorHandler";
import {
  TranslatePdfParameters,
  defaultParameters,
  validateTranslatePdfParameters,
} from "@editor/hooks/tools/translatePdf/useTranslatePdfParameters";

const ENDPOINT = "/api/v1/misc/translate-pdf" satisfies ToolEndpoint;
type TranslatePdfApiParams = ToolApiParams[typeof ENDPOINT];

const stripPdfExtension = (name: string): string =>
  name.replace(/\.pdf$/i, "") || "document";

export const translatePdfToApiParams = (
  parameters: TranslatePdfParameters,
): TranslatePdfApiParams => ({
  outputMode: parameters.outputMode,
  sourceLanguage: parameters.sourceLanguage,
  targetLanguage: parameters.targetLanguage,
  pageRanges: parameters.pageRanges.trim(),
  preserveFormulas: parameters.preserveFormulas,
});

export const translatePdfFromApiParams = (
  apiParams: TranslatePdfApiParams,
): Partial<TranslatePdfParameters> => ({
  outputMode: apiParams.outputMode ?? defaultParameters.outputMode,
  sourceLanguage: apiParams.sourceLanguage ?? defaultParameters.sourceLanguage,
  targetLanguage: apiParams.targetLanguage ?? defaultParameters.targetLanguage,
  pageRanges: apiParams.pageRanges ?? defaultParameters.pageRanges,
  preserveFormulas:
    apiParams.preserveFormulas ?? defaultParameters.preserveFormulas,
});

export const buildTranslatePdfFormData = (
  parameters: TranslatePdfParameters,
  file: File,
): FormData =>
  objectToFormData(translatePdfToApiParams(parameters), { fileInput: file });

export const translatePdfOperationConfig = defineSingleFileTool({
  validateParams: validateTranslatePdfParameters,
  buildFormData: buildTranslatePdfFormData,
  toApiParams: translatePdfToApiParams,
  fromApiParams: translatePdfFromApiParams,
  operationType: "translatePdf",
  endpoint: ENDPOINT,
  defaultParameters,
  preserveBackendFilename: true,
});

async function isZip(blob: Blob): Promise<boolean> {
  try {
    const header = new Uint8Array(await blob.slice(0, 2).arrayBuffer());
    return header.length === 2 && header[0] === 0x50 && header[1] === 0x4b;
  } catch {
    return false;
  }
}

export const useTranslatePdfOperation = () => {
  const { t } = useTranslation();
  const { extractZipFiles } = useToolResources();

  const responseHandler = useCallback(
    async (
      blob: Blob,
      originalFiles: File[],
      responseHeaders?: Record<string, unknown>,
    ): Promise<File[]> => {
      if (await isZip(blob)) {
        const extracted = await extractZipFiles(blob);
        if (extracted.length > 0) return extracted;
      }
      const contentDisposition = responseHeaders?.["content-disposition"] as
        | string
        | undefined;
      const backendFilename = getFilenameFromHeaders(contentDisposition);
      const base = stripPdfExtension(originalFiles[0]?.name ?? "document.pdf");
      return [
        new File([blob], backendFilename || `${base}-translated.pdf`, {
          type: blob.type || "application/pdf",
          lastModified: Date.now(),
        }),
      ];
    },
    [extractZipFiles],
  );

  return useToolOperation<TranslatePdfParameters>({
    ...translatePdfOperationConfig,
    responseHandler,
    getErrorMessage: createStandardErrorHandler(
      t(
        "translatePdf.error.failed",
        "An error occurred while translating the PDF.",
      ),
    ),
  });
};
