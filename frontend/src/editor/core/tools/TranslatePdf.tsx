import { useTranslation } from "react-i18next";
import { createToolFlow } from "@editor/components/tools/shared/createToolFlow";
import TranslatePdfSettings from "@editor/components/tools/translatePdf/TranslatePdfSettings";
import { useTranslatePdfTips } from "@editor/components/tooltips/useTranslatePdfTips";
import { useTranslatePdfParameters } from "@editor/hooks/tools/translatePdf/useTranslatePdfParameters";
import { useTranslatePdfOperation } from "@editor/hooks/tools/translatePdf/useTranslatePdfOperation";
import { useBaseTool } from "@editor/hooks/tools/shared/useBaseTool";
import { BaseToolProps } from "@editor/types/tool";

const TranslatePdf = (props: BaseToolProps) => {
  const { t } = useTranslation();
  const translateTips = useTranslatePdfTips();

  const base = useBaseTool(
    "translatePdf",
    useTranslatePdfParameters,
    useTranslatePdfOperation,
    props,
  );

  return createToolFlow({
    files: {
      selectedFiles: base.selectedFiles,
      isCollapsed: base.hasResults,
    },
    steps: [
      {
        title: t("translatePdf.settings.title", "Translation settings"),
        isCollapsed: base.settingsCollapsed,
        onCollapsedClick: base.settingsCollapsed
          ? base.handleSettingsReset
          : undefined,
        tooltip: translateTips,
        content: (
          <TranslatePdfSettings
            parameters={base.params.parameters}
            onParameterChange={base.params.updateParameter}
            disabled={base.endpointLoading}
          />
        ),
      },
    ],
    executeButton: {
      text: t("translatePdf.submit", "Translate PDF"),
      isVisible: !base.hasResults,
      loadingText: t("translatePdf.translating", "Translating…"),
      onClick: base.handleExecute,
      endpointEnabled: base.endpointEnabled,
      paramsValid: base.params.validateParameters(),
    },
    review: {
      isVisible: base.hasResults,
      operation: base.operation,
      title: t("translatePdf.results.title", "Translation Results"),
      onFileClick: base.handleThumbnailClick,
      onUndo: base.handleUndo,
    },
  });
};

export default TranslatePdf;
