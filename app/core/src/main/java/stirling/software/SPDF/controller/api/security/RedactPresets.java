package stirling.software.SPDF.controller.api.security;

import java.util.List;

/**
 * Built-in auto-redact patterns — single source of truth for the editor picker, saved automations
 * and API callers (served in the app config, like the TSA presets). Labels are English fallbacks:
 * the frontend localizes by id. Patterns match shape only; check digits (IBAN mod-97, CPF, NHS
 * mod-11) are not regex-checkable and are not validated here.
 */
public final class RedactPresets {

    private RedactPresets() {}

    public record Preset(String id, String label, String pattern) {}

    public static final List<Preset> PRESETS =
            List.of(
                    // 123-45-6789 or 123 45 6789; rejects invalid areas (000/666/9xx),
                    // group 00, serial 0000, and mixed separators (backreference).
                    new Preset(
                            "ssn",
                            "Social Security numbers",
                            "\\b(?!000|666|9\\d{2})\\d{3}([- ])(?!00)\\d{2}\\1(?!0000)\\d{4}\\b"),
                    // Solid runs anchored to real IINs (Visa 13/16, MC 51-55 + 2221-2720,
                    // Amex 34/37, Discover 6011/65xx) + grouped 4-4-4-4 and Amex 4-6-5
                    // with a consistent separator enforced by backreference.
                    new Preset(
                            "card",
                            "Credit / debit cards",
                            "\\b(?:4\\d{12}(?:\\d{3})?|5[1-5]\\d{14}|(?:222[1-9]|22[3-9]\\d|2[3-6]\\d{2}|27[01]\\d|2720)\\d{12}|3[47]\\d{13}|6(?:011|5\\d{2})\\d{12}|[2-6]\\d{3}([ -])\\d{4}\\1\\d{4}\\1\\d{4}|3[47]\\d{2}([ -])\\d{6}\\2\\d{5})\\b"),
                    // Solid (GB29NWBK...) or space-grouped (GB29 NWBK 6016 ...) form.
                    new Preset(
                            "iban",
                            "IBANs",
                            "\\b[A-Z]{2}\\d{2}(?:[A-Z0-9]{11,30}|(?: [A-Z0-9]{4}){2,7}(?: [A-Z0-9]{1,4})?)\\b"),
                    // 9 digits constrained to valid Federal Reserve prefix ranges.
                    new Preset(
                            "routing",
                            "US routing numbers",
                            "\\b(?:0[1-9]|1[0-2]|2[1-9]|3[0-2]|6[1-9]|7[0-2]|80)\\d{7}\\b"),
                    // Context-anchored: only digits preceded by Account / Acct / A/C.
                    new Preset(
                            "account",
                            "Labeled account numbers",
                            "\\b(?:[Aa]cc(?:oun)?t|[Aa]/[Cc])(?:\\s+(?:[Nn]o\\.?|[Nn]umber|#))?\\s*[:#]?\\s*\\d{6,17}\\b"),
                    // Requires a real TLD (2+ letters); won't swallow a sentence-ending period.
                    new Preset(
                            "email",
                            "Email addresses",
                            "\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}\\b"),
                    // (555) 123-4567, 555-123-4567 (consistent separator), +E.164 solid or
                    // grouped, UK 0-prefixed grouped formats. Bare 10-digit runs excluded.
                    new Preset(
                            "phone",
                            "Phone numbers",
                            "\\(\\d{3}\\)[ .-]?\\d{3}[ .-]?\\d{4}\\b|\\b\\d{3}([ .-])\\d{3}\\1\\d{4}\\b|\\+\\d{1,3}[ .-]?\\d{6,12}\\b|\\+\\d{1,3}(?:[ .-]\\d{2,4}){2,5}\\b|\\b0\\d{2,4}[ -]\\d{3,4}[ -]?\\d{3,4}\\b"),
                    // NHS numbers are written 999 999 9999; a bare 10-digit run is too generic.
                    new Preset("nhs", "UK NHS numbers", "\\b\\d{3} \\d{3} \\d{4}\\b"),
                    // Two letters, six digits, one suffix letter (A-D). BG/GB/KN/NK/NT/TN/ZZ are
                    // never issued as the opening pair.
                    new Preset(
                            "ni",
                            "UK National Insurance numbers",
                            "\\b(?!BG|GB|KN|NK|NT|TN|ZZ)[A-Z]{2}\\d{6}[A-D]\\b"),
                    // 999 999 999 or 999-999-999 with a consistent separator; bare 9-digit
                    // runs are too generic to separate from other numbers.
                    new Preset("sin", "Canadian SINs", "\\b[1-9]\\d{2}([ -])\\d{3}\\1\\d{3}\\b"),
                    new Preset("pan", "Indian PANs", "\\b[A-Z]{5}\\d{4}[A-Z]\\b"),
                    // Grouped 4-4-4 with a consistent separator; the first digit is never 0 or 1.
                    new Preset(
                            "aadhaar",
                            "Indian Aadhaar numbers",
                            "\\b[2-9]\\d{3}([ -])\\d{4}\\1\\d{4}\\b"),
                    // The formatted shape (123.456.789-09); a bare 11-digit run is too generic.
                    new Preset("cpf", "Brazilian CPFs", "\\b\\d{3}\\.\\d{3}\\.\\d{3}-\\d{2}\\b"),
                    new Preset(
                            "cnpj",
                            "Brazilian CNPJs",
                            "\\b\\d{2}\\.\\d{3}\\.\\d{3}/\\d{4}-\\d{2}\\b"));
}
