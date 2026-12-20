import { test, expect } from "@editor/tests/helpers/stub-test-base";
import { uploadFiles } from "@editor/tests/helpers/ui-helpers";
import type { Page, Route } from "@playwright/test";
import fs from "node:fs";
import path from "node:path";

const SHOT_DIR = process.env.SHOT_DIR;
const SAMPLE_PDF = path.join(
  import.meta.dirname,
  "../test-fixtures/mushroom-life.pdf",
);

test.skip(!SHOT_DIR, "Set SHOT_DIR to capture the Translate PDF walkthrough");
test.describe.configure({ mode: "serial" });
test.use({ autoGoto: false, viewport: { width: 1500, height: 960 } });

type Theme = "light" | "dark";

function shotPath(name: string): string {
  if (!SHOT_DIR) throw new Error("SHOT_DIR is not set");
  fs.mkdirSync(SHOT_DIR, { recursive: true });
  return path.join(SHOT_DIR, `${name}.png`);
}

async function settle(page: Page): Promise<void> {
  await page.evaluate(
    () =>
      new Promise<void>((resolve) =>
        requestAnimationFrame(() => requestAnimationFrame(() => resolve())),
      ),
  );
}

async function applyTheme(page: Page, theme: Theme): Promise<void> {
  if (theme === "dark") {
    await page.addInitScript(() => {
      localStorage.setItem("mantine-color-scheme", "dark");
      localStorage.setItem("mantine-color-scheme-value", "dark");
    });
  }
  await page.emulateMedia({ colorScheme: theme });
}

async function enableRtl(page: Page): Promise<void> {
  await page.addInitScript(() => {
    localStorage.setItem("i18nextLng", "ar-AR");
    localStorage.setItem("i18nextLng-source", "3");
    localStorage.setItem("stirling-language", "ar-AR");
    localStorage.setItem("stirling-language-source", "user");
    const applyDir = () => {
      document.documentElement.setAttribute("dir", "rtl");
      document.documentElement.setAttribute("lang", "ar-AR");
    };
    if (document.documentElement) applyDir();
    else document.addEventListener("DOMContentLoaded", applyDir);
  });
}

async function stubTranslate(
  page: Page,
  options: { fail?: boolean; gate?: Promise<void> } = {},
): Promise<{ seen: Promise<void>; markSeen: () => void }> {
  let markSeen = () => {};
  const seen = new Promise<void>((resolve) => {
    markSeen = resolve;
  });
  await page.route("**/api/v1/misc/translate-pdf", async (route: Route) => {
    markSeen();
    if (options.gate) await options.gate;
    if (options.fail) {
      await route.fulfill({
        status: 502,
        contentType: "application/json",
        body: JSON.stringify({
          message:
            "Translation failed: Translation model did not return valid JSON.",
        }),
      });
      return;
    }
    await route.fulfill({
      status: 200,
      contentType: "application/pdf",
      headers: {
        "Content-Disposition": 'attachment; filename="translated.pdf"',
      },
      body: fs.readFileSync(SAMPLE_PDF),
    });
  });
  return { seen, markSeen };
}

async function openEmpty(page: Page): Promise<void> {
  await page.goto("/translate-pdf", { waitUntil: "domcontentloaded" });
  await expect(page.locator('[data-tour="run-button"]')).toBeVisible({
    timeout: 20_000,
  });
  await expect(page.getByText("Translate PDF").first()).toBeVisible();
}

async function waitForViewer(page: Page): Promise<void> {
  await expect
    .poll(
      () =>
        page.evaluate(() => {
          const image = document.querySelector(
            '[data-page-index] img',
          ) as HTMLImageElement | null;
          if (image) return image.complete && image.naturalWidth > 0;
          return Boolean(document.querySelector("[data-page-index] canvas"));
        }),
      { timeout: 20_000 },
    )
    .toBe(true);
  await expect(page.locator(".mantine-Loader-root")).toHaveCount(0);
}
async function openWithFile(page: Page): Promise<void> {
  await page.route("**/api/v1/misc/translate-pdf", (route) =>
    route.fulfill({
      status: 200,
      contentType: "application/pdf",
      headers: {
        "Content-Disposition": 'attachment; filename="translated.pdf"',
      },
      body: fs.readFileSync(SAMPLE_PDF),
    }),
  );
  await openEmpty(page);
  const filesButton = page.getByTestId("files-button");
  if (await filesButton.isVisible()) {
    await uploadFiles(page, SAMPLE_PDF);
  } else {
    const [chooser] = await Promise.all([
      page.waitForEvent("filechooser"),
      page.getByText("Computer", { exact: true }).click(),
    ]);
    await chooser.setFiles(SAMPLE_PDF);
  }
  await expect(page.getByText("Translation settings")).toBeVisible();
  await waitForViewer(page);
  await settle(page);
}

async function screenshot(page: Page, name: string): Promise<void> {
  await settle(page);
  await page.screenshot({ path: shotPath(name), fullPage: false });
}

const THEMES: Theme[] = ["light", "dark"];

for (const theme of THEMES) {
  test(`empty_${theme}`, async ({ page }) => {
    await applyTheme(page, theme);
    await openEmpty(page);
    await screenshot(page, `01_empty_${theme}`);
  });

  test(`settings_default_${theme}`, async ({ page }) => {
    await applyTheme(page, theme);
    await openWithFile(page);
    await screenshot(page, `02_settings_default_${theme}`);
  });

  test(`target_dropdown_${theme}`, async ({ page }) => {
    await applyTheme(page, theme);
    await openWithFile(page);
    await page.getByRole("textbox", { name: "Target language" }).click();
    await expect(page.getByRole("listbox")).toBeVisible();
    await screenshot(page, `03_target_dropdown_${theme}`);
  });

  test(`source_dropdown_${theme}`, async ({ page }) => {
    await applyTheme(page, theme);
    await openWithFile(page);
    await page.getByRole("textbox", { name: "Source language" }).click();
    await expect(page.getByRole("listbox")).toBeVisible();
    await screenshot(page, `04_source_dropdown_${theme}`);
  });

  test(`bilingual_selected_${theme}`, async ({ page }) => {
    await applyTheme(page, theme);
    await openWithFile(page);
    await page.getByText("Bilingual", { exact: true }).click();
    await expect(
      page.locator('input[type="radio"][value="dual"]'),
    ).toBeChecked();
    await screenshot(page, `05_bilingual_selected_${theme}`);
  });

  test(`ranges_and_formula_off_${theme}`, async ({ page }) => {
    await applyTheme(page, theme);
    await openWithFile(page);
    await page.getByPlaceholder("All pages, or e.g. 1-3,7").fill("1-3,7");
    await page.getByRole("checkbox").uncheck();
    await screenshot(page, `06_ranges_and_formula_off_${theme}`);
  });

  test(`guide_open_${theme}`, async ({ page }) => {
    await applyTheme(page, theme);
    await openWithFile(page);
    await page.locator("button.sui-info").first().click();
    const guide = page.locator(".sui-info-panel");
    await expect(guide).toBeVisible();
    await expect
      .poll(() => guide.evaluate((node) => getComputedStyle(node).opacity))
      .toBe("1");
    await screenshot(page, `07_guide_open_${theme}`);
  });

  test(`loading_${theme}`, async ({ page }) => {
    await applyTheme(page, theme);
    await openEmpty(page);
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    const { seen } = await stubTranslate(page, { gate });
    await uploadFiles(page, SAMPLE_PDF);
    await expect(page.getByText("Translation settings")).toBeVisible();
    await waitForViewer(page);
    await page.locator('[data-tour="run-button"]').click();
    await seen;
    await expect(
      page.locator('[data-tour="run-button"]').getByText(/Translating/i),
    ).toBeAttached();
    await expect
      .poll(() =>
        page
          .locator('[data-tour="run-button"] .mantine-Button-inner')
          .evaluate((node) => getComputedStyle(node).opacity),
      )
      .toBe("0");
    await screenshot(page, `08_loading_${theme}`);
    release();
    await expect(
      page.locator('[data-testid="review-panel-container"]'),
    ).toBeVisible();
  });

  test(`error_${theme}`, async ({ page }) => {
    await applyTheme(page, theme);
    await openEmpty(page);
    await stubTranslate(page, { fail: true });
    await uploadFiles(page, SAMPLE_PDF);
    await expect(page.getByText("Translation settings")).toBeVisible();
    await waitForViewer(page);
    await page.locator('[data-tour="run-button"]').click();
    await expect(page.getByRole("alert")).toContainText(
      /Translation failed|error/i,
    );
    await screenshot(page, `09_error_${theme}`);
  });

  test(`results_${theme}`, async ({ page }) => {
    await applyTheme(page, theme);
    await openWithFile(page);
    const resultPdf = path.join(
      import.meta.dirname,
      "../test-fixtures/paragraph-sample.pdf",
    );
    await page.route("**/api/v1/misc/translate-pdf", (route) =>
      route.fulfill({
        status: 200,
        contentType: "application/pdf",
        headers: {
          "Content-Disposition": 'attachment; filename="translated.pdf"',
        },
        body: fs.readFileSync(resultPdf),
      }),
    );
    await page.locator('[data-tour="run-button"]').click();
    await expect(
      page.locator('[data-testid="review-panel-container"]'),
    ).toBeVisible({ timeout: 20_000 });
    await expect(page.locator("[data-page-index]")).toHaveCount(1);
    await waitForViewer(page);
    await screenshot(page, `10_results_${theme}`);
  });
}

for (const theme of THEMES) {
  test(`rtl_settings_${theme}`, async ({ page }) => {
    await applyTheme(page, theme);
    await enableRtl(page);
    await openWithFile(page);
    await screenshot(page, `11_rtl_settings_${theme}`);
  });

  test(`mobile_settings_${theme}`, async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await applyTheme(page, theme);
    await openWithFile(page);
    await page.getByRole("tab", { name: "Tools", exact: true }).click();
    await expect(
      page.getByRole("tab", { name: "Tools", exact: true }),
    ).toHaveAttribute("aria-selected", "true");
    await expect
      .poll(() =>
        page.evaluate(() => {
          const slider = document.querySelector(".mobile-slider");
          return slider ? Math.abs(slider.scrollLeft) : 1;
        }),
      )
      .toBe(0);
    await expect(page.getByText("Translation settings")).toBeInViewport();
    await screenshot(page, `12_mobile_settings_${theme}`);
  });
}
