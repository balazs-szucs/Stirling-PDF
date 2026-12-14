package stirling.software.common.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Optional libraries are referenced by simple-java-mail and commons-compress bytecode; they must
 * stay on the runtime classpath so native-image analysis can resolve them.
 */
class OptionalDependencyPresenceTest {

    @Test
    @DisplayName("simple-java-mail S/MIME support class is on the runtime classpath")
    void smimeModulePresent() throws Exception {
        assertThat(
                        Class.forName(
                                "org.simplejavamail.internal.smimesupport.model.OriginalSmimeDetailsImpl"))
                .isNotNull();
    }

    @Test
    @DisplayName("zstd-jni class required by commons-compress is on the runtime classpath")
    void zstdJniPresent() throws Exception {
        assertThat(Class.forName("com.github.luben.zstd.ZstdInputStream")).isNotNull();
    }
}
