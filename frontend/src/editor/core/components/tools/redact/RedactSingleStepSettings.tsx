import { Stack, Divider } from "@mantine/core";
import { RedactParameters } from "@editor/hooks/tools/redact/useRedactParameters";
import RedactWordsSettings from "@editor/components/tools/redact/RedactWordsSettings";
import RedactAdvancedSettings from "@editor/components/tools/redact/RedactAdvancedSettings";
import type { RedactPreset } from "@editor/data/redactPresets";

interface RedactSingleStepSettingsProps {
  parameters: RedactParameters;
  onParameterChange: <K extends keyof RedactParameters>(
    key: K,
    value: RedactParameters[K],
  ) => void;
  disabled?: boolean;
  presets?: readonly RedactPreset[];
}

const RedactSingleStepSettings = ({
  parameters,
  onParameterChange,
  disabled = false,
  presets,
}: RedactSingleStepSettingsProps) => (
  <Stack gap="md">
    <RedactWordsSettings
      parameters={parameters}
      onParameterChange={onParameterChange}
      disabled={disabled}
      presets={presets}
    />

    <Divider />

    <RedactAdvancedSettings
      parameters={parameters}
      onParameterChange={onParameterChange}
      disabled={disabled}
      presets={presets}
    />
  </Stack>
);

export default RedactSingleStepSettings;
