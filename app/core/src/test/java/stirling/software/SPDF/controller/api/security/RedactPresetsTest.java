package stirling.software.SPDF.controller.api.security;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RedactPresetsTest {

    private static Pattern patternOf(String id) {
        return RedactPresets.PRESETS.stream()
                .filter(p -> p.id().equals(id))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no preset " + id))
                .pattern()
                .transform(
                        s -> Pattern.compile(s, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
    }

    @Test
    void idsAreUniqueAndPatternsCompile() {
        var ids = new HashSet<String>();
        for (var preset : RedactPresets.PRESETS) {
            assertTrue(ids.add(preset.id()), () -> "duplicate preset id " + preset.id());
            assertDoesNotThrow(() -> Pattern.compile(preset.pattern()));
        }
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            textBlock =
                    """
                    nhs | 999 999 9999
                    ni | AB123456C
                    sin | 123 456 782
                    pan | ABCDE1234F
                    aadhaar | 2345 6789 0123
                    cpf | 123.456.789-09
                    cnpj | 12.345.678/0001-95
                    """)
    void internationalPresetsMatchTheirFormats(String id, String sample) {
        assertTrue(patternOf(id).matcher(sample).find(), () -> id + " should match " + sample);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            textBlock =
                    """
                    nhs | 1234567890
                    nhs | 999-999-9999
                    ni | BG123456C
                    ni | AB123456Z
                    sin | 123456782
                    sin | 123 45-6782
                    pan | ABCD1234F
                    aadhaar | 1234 5678 9012
                    aadhaar | 2345-6789 0123
                    cpf | 12345678909
                    cnpj | 12345678000195
                    """)
    void internationalPresetsRejectLooseShapes(String id, String sample) {
        assertFalse(patternOf(id).matcher(sample).find(), () -> id + " should not match " + sample);
    }
}
