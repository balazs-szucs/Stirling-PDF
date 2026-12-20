import { BaseParameters } from "@editor/types/parameters";
import {
  useBaseParameters,
  BaseParametersHook,
} from "@editor/hooks/tools/shared/useBaseParameters";

export interface TranslatePdfParameters extends BaseParameters {
  sourceLanguage: string;
  targetLanguage: string;
  outputMode: "mono" | "dual" | "both";
  pageRanges: string;
  preserveFormulas: boolean;
}

/** Target languages supported for output (Latin, CJK, Cyrillic, Greek, RTL, Indic, Thai, Tibetan). */
export const TARGET_LANGUAGES = [
  "en",
  "zh-CN",
  "zh-TW",
  "ja",
  "ko",
  "de",
  "fr",
  "es",
  "pt",
  "it",
  "nl",
  "pl",
  "ru",
  "uk",
  "cs",
  "sv",
  "da",
  "fi",
  "no",
  "tr",
  "vi",
  "id",
  "ms",
  "ro",
  "hu",
  "el",
  "ar",
  "he",
  "fa",
  "ur",
  "hi",
  "mr",
  "ne",
  "th",
  "ml",
  "bo",
] as const;

/** Source languages supported for extraction, including RTL and Indic scripts. */
export const SOURCE_LANGUAGES = TARGET_LANGUAGES;

export const TRANSLATE_LANGUAGES = SOURCE_LANGUAGES;

export type TranslateLanguage = (typeof SOURCE_LANGUAGES)[number];

export const defaultParameters: TranslatePdfParameters = {
  sourceLanguage: "auto",
  targetLanguage: "en",
  outputMode: "mono",
  pageRanges: "",
  preserveFormulas: true,
};

const PAGE_RANGE_ITEM = /^(\d+)(?:\s*-\s*(\d+))?$/;

export function isValidPageRanges(spec: string): boolean {
  const trimmed = spec.trim();
  if (trimmed === "") return true;
  for (const part of trimmed.split(",")) {
    const match = PAGE_RANGE_ITEM.exec(part.trim());
    if (!match) return false;
    const start = Number(match[1]);
    const end = match[2] === undefined ? start : Number(match[2]);
    if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end)) {
      return false;
    }
    if (start < 1 || start > end) return false;
  }
  return true;
}

export function validateTranslatePdfParameters(
  params: TranslatePdfParameters,
): boolean {
  return (
    params.targetLanguage.trim() !== "" &&
    params.targetLanguage !== "auto" &&
    (TARGET_LANGUAGES as readonly string[]).includes(params.targetLanguage) &&
    (params.outputMode === "mono" ||
      params.outputMode === "dual" ||
      params.outputMode === "both") &&
    isValidPageRanges(params.pageRanges)
  );
}

export type TranslatePdfParametersHook =
  BaseParametersHook<TranslatePdfParameters>;

export const useTranslatePdfParameters = (): TranslatePdfParametersHook => {
  return useBaseParameters({
    defaultParameters,
    endpointName: "translate-pdf",
    validateFn: validateTranslatePdfParameters,
  });
};
