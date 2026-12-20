import { useTranslation } from "react-i18next";
import { SidebarTooltipContent } from "@editor/types/tips";

export const useTranslatePdfTips = (): SidebarTooltipContent => {
  const { t } = useTranslation();

  return {
    header: {
      title: t("translatePdf.tooltip.header.title", "Translate PDF"),
    },
    tips: [
      {
        title: t("translatePdf.tooltip.layout.title", "Layout-preserving"),
        description: t(
          "translatePdf.tooltip.layout.text",
          "Text is translated paragraph by paragraph and fitted back into the same rectangles. Images, vector graphics and page layout stay in place.",
        ),
      },
      {
        title: t("translatePdf.tooltip.formulas.title", "Formulas and code"),
        description: t(
          "translatePdf.tooltip.formulas.text",
          "With formulas kept untouched, equation lines, math fonts, code and symbol fonts are preserved as rendered.",
        ),
      },
      {
        title: t("translatePdf.tooltip.output.title", "Output modes"),
        description: t(
          "translatePdf.tooltip.output.text",
          "Translated PDF replaces the text on each page. Bilingual alternates original and translated pages. Both downloads a zip with one of each.",
        ),
      },
      {
        title: t("translatePdf.tooltip.provider.title", "Translation provider"),
        description: t(
          "translatePdf.tooltip.provider.text",
          "Uses the AI model configured in Server → AI Engine, or the translation provider settings on the server. The API key stays on the server.",
        ),
      },
    ],
  };
};
