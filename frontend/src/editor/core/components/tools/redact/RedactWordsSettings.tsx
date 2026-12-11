import { Stack } from "@mantine/core";
import type { RedactParameters } from "@editor/hooks/tools/redact/useRedactParameters";
import { RedactPresetSelect } from "@editor/components/tools/redact/RedactPresetSelect";
import WordsToRedactInput from "@editor/components/tools/redact/WordsToRedactInput";
import {
  customWordsForDisplay,
  selectedPresetIds,
  withCustomWordAdded,
  withCustomWordRemoved,
  withPresets,
  type RedactWords,
} from "@editor/components/tools/redact/redactWords";
import {
  useRedactPresets,
  type RedactPreset,
} from "@editor/data/redactPresets";

interface RedactWordsSettingsProps {
  parameters: RedactParameters;
  onParameterChange: <K extends keyof RedactParameters>(
    key: K,
    value: RedactParameters[K],
  ) => void;
  disabled?: boolean;
  /** Defaults to the backend-served catalogue from the app config. */
  presets?: readonly RedactPreset[];
}

export default function RedactWordsSettings({
  parameters,
  onParameterChange,
  disabled,
  presets: presetsProp,
}: RedactWordsSettingsProps) {
  const configPresets = useRedactPresets();
  const presets = presetsProp ?? configPresets;
  const apply = (next: RedactWords) => {
    onParameterChange("wordsToRedact", next.wordsToRedact);
    if (next.useRegex !== parameters.useRegex) {
      onParameterChange("useRegex", next.useRegex);
    }
  };

  return (
    <Stack gap="md">
      <RedactPresetSelect
        presets={presets}
        value={selectedPresetIds(presets, parameters)}
        onChange={(ids) => apply(withPresets(presets, parameters, ids))}
        disabled={disabled}
      />
      <WordsToRedactInput
        wordsToRedact={customWordsForDisplay(presets, parameters)}
        onAddWord={(word) =>
          apply(withCustomWordAdded(presets, parameters, word))
        }
        onRemoveWord={(index) =>
          apply(withCustomWordRemoved(presets, parameters, index))
        }
        disabled={disabled}
      />
    </Stack>
  );
}
