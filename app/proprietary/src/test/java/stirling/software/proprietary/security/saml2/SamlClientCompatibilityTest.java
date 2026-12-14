package stirling.software.proprietary.security.saml2;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.coveo.saml.XMLHelper;

/**
 * saml-client 5.0.0 was compiled against the old shibboleth utilities package while OpenSAML 5.3
 * uses the shared package; both must be present for logout and the native-image parse.
 */
class SamlClientCompatibilityTest {

    @Test
    @DisplayName("saml-client XML parser dependencies resolve")
    void xmlHelperCreatesParser() throws Exception {
        assertThat(XMLHelper.createDOMParser()).isNotNull();
        assertThat(
                        Class.forName(
                                "net.shibboleth.utilities.java.support.component.ComponentInitializationException"))
                .isNotNull();
    }

    @Test
    @DisplayName("optional EL and veraPDF WCAG classes required by libraries are present")
    void optionalLibraryClassesPresent() throws Exception {
        assertThat(Class.forName("javax.el.ExpressionFactory")).isNotNull();
        assertThat(
                        Class.forName(
                                "org.verapdf.wcag.algorithms.semanticalgorithms.containers.StaticContainers"))
                .isNotNull();
    }
}
