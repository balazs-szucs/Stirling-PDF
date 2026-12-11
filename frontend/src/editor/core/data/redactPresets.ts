import { useAppConfig } from "@editor/contexts/AppConfigContext";

/**
 * One built-in auto-redact type from the backend catalogue. The backend serves
 * the list in the app config, so the editor, saved automations and API callers
 * share one source; this module only resolves ids against a passed-in list.
 */
export interface RedactPreset {
  id: string;
  /** English label; the fallback for the `redact.presets.<id>` translation. */
  label: string;
  /** Java regex the auto-redact endpoint matches with `useRegex` on. */
  pattern: string;
}

/** Backend-served presets, or none when the connected backend predates them. */
export function useRedactPresets(): RedactPreset[] {
  const { config } = useAppConfig();
  return config?.redactPresets ?? [];
}

export function isRedactPresetId(
  presets: readonly RedactPreset[],
  value: string,
): boolean {
  return presets.some((p) => p.id === value);
}

export function presetIdOfPattern(
  presets: readonly RedactPreset[],
  pattern: string,
): string | undefined {
  return presets.find((p) => p.pattern === pattern)?.id;
}

export function presetPatterns(
  presets: readonly RedactPreset[],
  ids: readonly string[],
): string[] {
  const byId = new Map(presets.map((p) => [p.id, p.pattern]));
  return ids.flatMap((id) => byId.get(id) ?? []);
}
