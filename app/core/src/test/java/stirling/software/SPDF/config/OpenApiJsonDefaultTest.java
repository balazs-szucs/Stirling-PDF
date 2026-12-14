package stirling.software.SPDF.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OpenApiJsonDefaultTest {

    @Test
    @DisplayName("maps the public management document URL to the internal management-api name")
    void aliasesManagementDocument() {
        assertThat(OpenApiJsonDefault.documentName("management")).isEqualTo("management-api");
    }

    @Test
    @DisplayName("leaves default and other group names unchanged")
    void leavesOtherNamesUnchanged() {
        assertThat(OpenApiJsonDefault.documentName("")).isEqualTo("");
        assertThat(OpenApiJsonDefault.documentName("file-processing")).isEqualTo("file-processing");
        assertThat(OpenApiJsonDefault.documentName("system")).isEqualTo("system");
    }
}
