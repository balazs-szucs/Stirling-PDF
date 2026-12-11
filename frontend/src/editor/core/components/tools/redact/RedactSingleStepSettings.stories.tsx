import { useState } from "react";
import type { Meta, StoryObj } from "@storybook/react-vite";
import RedactSingleStepSettings from "@editor/components/tools/redact/RedactSingleStepSettings";
import {
  RedactParameters,
  defaultParameters,
} from "@editor/hooks/tools/redact/useRedactParameters";
import type { RedactPreset } from "@editor/data/redactPresets";

// Stand-in for the backend-served catalogue this story exercises.
const PRESETS: RedactPreset[] = [
  {
    id: "ssn",
    label: "Social Security numbers",
    pattern:
      "\\b(?!000|666|9\\d{2})\\d{3}([- ])(?!00)\\d{2}\\1(?!0000)\\d{4}\\b",
  },
  {
    id: "email",
    label: "Email addresses",
    pattern:
      "\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}\\b",
  },
  {
    id: "phone",
    label: "Phone numbers",
    pattern:
      "\\(\\d{3}\\)[ .-]?\\d{3}[ .-]?\\d{4}\\b|\\b\\d{3}([ .-])\\d{3}\\1\\d{4}\\b|\\+\\d{1,3}[ .-]?\\d{6,12}\\b|\\+\\d{1,3}(?:[ .-]\\d{2,4}){2,5}\\b|\\b0\\d{2,4}[ -]\\d{3,4}[ -]?\\d{3,4}\\b",
  },
];

const meta = {
  title: "Tools/Redact/Parts/RedactSingleStepSettings",
  component: RedactSingleStepSettings,
  parameters: { layout: "padded" },
  args: {
    parameters: defaultParameters,
    onParameterChange: () => {},
  },
} satisfies Meta<typeof RedactSingleStepSettings>;
export default meta;
type Story = StoryObj<typeof meta>;

function SettingsDemo({
  initialParameters = defaultParameters,
  disabled,
}: {
  initialParameters?: RedactParameters;
  disabled?: boolean;
}) {
  const [parameters, setParameters] =
    useState<RedactParameters>(initialParameters);

  return (
    <RedactSingleStepSettings
      parameters={parameters}
      onParameterChange={(key, value) =>
        setParameters((prev) => ({ ...prev, [key]: value }))
      }
      disabled={disabled}
      presets={PRESETS}
    />
  );
}

export const Default: Story = {
  render: () => <SettingsDemo />,
};

export const AutomaticWithWords: Story = {
  render: () => (
    <SettingsDemo
      initialParameters={{
        ...defaultParameters,
        wordsToRedact: ["Confidential", "SSN"],
      }}
    />
  ),
};

export const Disabled: Story = {
  render: () => (
    <SettingsDemo
      disabled
      initialParameters={{
        ...defaultParameters,
        wordsToRedact: ["Confidential"],
      }}
    />
  ),
};
