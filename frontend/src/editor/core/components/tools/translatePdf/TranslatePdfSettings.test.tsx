import { describe, expect, test, vi } from "vitest";
import { fireEvent, render, screen } from "@testing-library/react";
import { MantineProvider } from "@mantine/core";
import TranslatePdfSettings from "@editor/components/tools/translatePdf/TranslatePdfSettings";
import {
  defaultParameters,
  type TranslatePdfParameters,
} from "@editor/hooks/tools/translatePdf/useTranslatePdfParameters";

function renderSettings(
  onParameterChange = vi.fn(),
  parameters: TranslatePdfParameters = defaultParameters,
) {
  render(
    <MantineProvider env="test">
      <TranslatePdfSettings
        parameters={parameters}
        onParameterChange={onParameterChange}
      />
    </MantineProvider>,
  );
  return onParameterChange;
}

describe("TranslatePdfSettings", () => {
  test("exposes language, page range and formula controls", () => {
    renderSettings();

    expect(screen.getAllByRole("textbox").length).toBeGreaterThanOrEqual(3);
    expect(screen.getByRole("checkbox")).toBeInTheDocument();
    expect(screen.getByRole("radiogroup")).toBeInTheDocument();
  });

  test("updates page ranges and formula toggle", () => {
    const onParameterChange = renderSettings();

    fireEvent.change(
      screen.getByLabelText("translatePdf.settings.pageRanges"),
      { target: { value: "1-3,7" } },
    );
    expect(onParameterChange).toHaveBeenCalledWith("pageRanges", "1-3,7");

    fireEvent.click(screen.getByRole("checkbox"));
    expect(onParameterChange).toHaveBeenCalledWith("preserveFormulas", false);
  });

  test("shows validation error for malformed page ranges", () => {
    renderSettings(vi.fn(), { ...defaultParameters, pageRanges: "abc" });
    expect(
      screen.getByText("translatePdf.settings.pageRangesInvalid"),
    ).toBeInTheDocument();
  });
});
