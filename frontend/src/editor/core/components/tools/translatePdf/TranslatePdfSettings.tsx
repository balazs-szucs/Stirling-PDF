import { useMemo } from "react";
import { Checkbox, Select, Stack, TextInput } from "@mantine/core";
import { useTranslation } from "react-i18next";
import ButtonSelector from "@editor/components/shared/ButtonSelector";
import { infoLabelProps } from "@editor/components/tools/shared/infoLabel";
import { Z_INDEX_AUTOMATE_DROPDOWN } from "@editor/styles/zIndex";
import {
  SOURCE_LANGUAGES,
  TARGET_LANGUAGES,
  TranslatePdfParameters,
  isValidPageRanges,
} from "@editor/hooks/tools/translatePdf/useTranslatePdfParameters";

const LANGUAGE_FALLBACK_NAMES: Record<string, string> = {
  bo: "Tibetan",
  ml: "Malayalam",
  mr: "Marathi",
  ne: "Nepali",
  ur: "Urdu",
  fa: "Persian",
};

interface TranslatePdfSettingsProps {
  parameters: TranslatePdfParameters;
  onParameterChange: <K extends keyof TranslatePdfParameters>(
    key: K,
    value: TranslatePdfParameters[K],
  ) => void;
  disabled?: boolean;
}

const TranslatePdfSettings = ({
  parameters,
  onParameterChange,
  disabled = false,
}: TranslatePdfSettingsProps) => {
  const { t, i18n } = useTranslation();

  const { sourceOptions, targetOptions } = useMemo(() => {
    const locale =
      typeof i18n.language === "string" && i18n.language ? i18n.language : "en";
    let displayNames: Intl.DisplayNames | null = null;
    try {
      displayNames =
        typeof Intl !== "undefined" &&
        typeof Intl.DisplayNames !== "undefined"
          ? new Intl.DisplayNames([locale], { type: "language" })
          : null;
    } catch {
      displayNames = null;
    }
    const label = (code: string) => {
      try {
        const resolved = displayNames?.of(code);
        if (resolved && resolved !== code) return resolved;
      } catch {
        // fall through to static map
      }
      return LANGUAGE_FALLBACK_NAMES[code] ?? code;
    };
    const toSortedOptions = (codes: readonly string[]) =>
      [...codes]
        .map((code) => ({ value: code, label: label(code) }))
        .sort((a, b) => a.label.localeCompare(b.label, locale));
    return {
      sourceOptions: toSortedOptions(SOURCE_LANGUAGES),
      targetOptions: toSortedOptions(TARGET_LANGUAGES),
    };
  }, [i18n.language]);

  const pageRangesInvalid = !isValidPageRanges(parameters.pageRanges);
  const dropdownProps = {
    withinPortal: true,
    zIndex: Z_INDEX_AUTOMATE_DROPDOWN,
    position: "bottom-start" as const,
  };

  return (
    <Stack gap="md">
      <Select
        label={t("translatePdf.settings.targetLanguage", "Target language")}
        value={parameters.targetLanguage}
        onChange={(value) => {
          if (value) onParameterChange("targetLanguage", value);
        }}
        data={targetOptions}
        searchable
        allowDeselect={false}
        disabled={disabled}
        maxDropdownHeight={260}
        styles={{ dropdown: { paddingTop: 4 } }}
        comboboxProps={dropdownProps}
      />

      <Select
        label={t("translatePdf.settings.sourceLanguage", "Source language")}
        value={parameters.sourceLanguage}
        onChange={(value) => {
          if (value) onParameterChange("sourceLanguage", value);
        }}
        data={[
          {
            value: "auto",
            label: t("translatePdf.settings.sourceAuto", "Detect automatically"),
          },
          ...sourceOptions,
        ]}
        searchable
        allowDeselect={false}
        disabled={disabled}
        maxDropdownHeight={260}
        styles={{ dropdown: { paddingTop: 4 } }}
        comboboxProps={dropdownProps}
      />

      <ButtonSelector<TranslatePdfParameters["outputMode"]>
        label={t("translatePdf.settings.outputMode", "Output")}
        value={parameters.outputMode}
        onChange={(value) => onParameterChange("outputMode", value)}
        disabled={disabled}
        options={[
          {
            value: "mono",
            label: t("translatePdf.settings.outputMono", "Translated"),
          },
          {
            value: "dual",
            label: t("translatePdf.settings.outputDual", "Bilingual"),
          },
          {
            value: "both",
            label: t("translatePdf.settings.outputBoth", "Both (.zip)"),
          },
        ]}
      />

      <TextInput
        placeholder={t(
          "translatePdf.settings.pageRangesPlaceholder",
          "All pages, or e.g. 1-3,7",
        )}
        value={parameters.pageRanges}
        onChange={(event) =>
          onParameterChange("pageRanges", event.currentTarget.value)
        }
        error={
          pageRangesInvalid
            ? t(
                "translatePdf.settings.pageRangesInvalid",
                "Use 1-based page ranges such as 1-3,7.",
              )
            : undefined
        }
        disabled={disabled}
        {...infoLabelProps(
          t("translatePdf.settings.pageRanges", "Pages"),
          t(
            "translatePdf.settings.pageRangesInfo",
            "Leave blank to translate every page. Use 1-based ranges such as 1-3,7.",
          ),
        )}
      />

      <Checkbox
        checked={parameters.preserveFormulas}
        onChange={(event) =>
          onParameterChange("preserveFormulas", event.currentTarget.checked)
        }
        disabled={disabled}
        {...infoLabelProps(
          t("translatePdf.settings.preserveFormulas", "Keep formulas untouched"),
          t(
            "translatePdf.settings.preserveFormulasInfo",
            "Lines using math fonts, equations or math symbols are left as original glyphs.",
          ),
        )}
      />
    </Stack>
  );
};

export default TranslatePdfSettings;
