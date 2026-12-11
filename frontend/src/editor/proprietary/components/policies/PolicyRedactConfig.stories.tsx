import { useState } from "react";
import type { Meta, StoryObj } from "@storybook/react-vite";
import { PolicyRedactConfig } from "@editor/components/policies/PolicyRedactConfig";
import { presetPatterns, type RedactPreset } from "@editor/data/redactPresets";

// Stand-in for the backend-served catalogue this story exercises.
const PRESETS: RedactPreset[] = [
  {
    id: "ssn",
    label: "Social Security numbers",
    pattern:
      "\\b(?!000|666|9\\d{2})\\d{3}([- ])(?!00)\\d{2}\\1(?!0000)\\d{4}\\b",
  },
  {
    id: "card",
    label: "Credit / debit cards",
    pattern:
      "\\b(?:4\\d{12}(?:\\d{3})?|5[1-5]\\d{14}|(?:222[1-9]|22[3-9]\\d|2[3-6]\\d{2}|27[01]\\d|2720)\\d{12}|3[47]\\d{13}|6(?:011|5\\d{2})\\d{12}|[2-6]\\d{3}([ -])\\d{4}\\1\\d{4}\\1\\d{4}|3[47]\\d{2}([ -])\\d{6}\\2\\d{5})\\b",
  },
  {
    id: "email",
    label: "Email addresses",
    pattern:
      "\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}\\b",
  },
];
import type { RedactParameters } from "@editor/hooks/tools/redact/useRedactParameters";

const BASE_PARAMETERS: RedactParameters = {
  mode: "automatic",
  wordsToRedact: [],
  useRegex: true,
  wholeWordSearch: false,
  caseSensitive: false,
  redactColor: "#000000",
  customPadding: 0.1,
  convertPDFToImage: true,
};

// onChange must be wired up for real, since the component normalises its
// params via an onChange call on mount.
function Harness({
  initialParameters,
  disabled,
}: {
  initialParameters: RedactParameters;
  disabled?: boolean;
}) {
  const [parameters, setParameters] =
    useState<RedactParameters>(initialParameters);
  return (
    <div style={{ maxWidth: 360 }}>
      <PolicyRedactConfig
        parameters={parameters}
        onChange={setParameters}
        disabled={disabled}
        presets={PRESETS}
      />
    </div>
  );
}

const meta = {
  title: "Policies/PolicyRedactConfig",
  component: Harness,
  parameters: { layout: "padded" },
} satisfies Meta<typeof Harness>;
export default meta;
type Story = StoryObj<typeof meta>;

/** No PII presets selected yet. */
export const Default: Story = {
  args: {
    initialParameters: BASE_PARAMETERS,
  },
};

/** SSN and credit card presets pre-selected. */
export const WithSelection: Story = {
  args: {
    initialParameters: {
      ...BASE_PARAMETERS,
      wordsToRedact: presetPatterns(PRESETS, ["ssn", "card"]),
    },
  },
};

/** Locked, e.g. when the policy step is view-only. */
export const Disabled: Story = {
  args: {
    initialParameters: BASE_PARAMETERS,
    disabled: true,
  },
};
