package stirling.software.SPDF.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;

import io.quarkus.scheduler.Scheduled;

/** Guards scheduler metrics config and the uniqueness of every declarative @Scheduled identity. */
class SchedulerConfigurationTest {

    @Test
    @DisplayName("quarkus.scheduler.metrics.enabled=true is committed in application.properties")
    void schedulerMetricsAreEnabled() throws IOException {
        String properties;
        try (InputStream in =
                Thread.currentThread()
                        .getContextClassLoader()
                        .getResourceAsStream("application.properties")) {
            assertThat(in).as("application.properties on test classpath").isNotNull();
            properties = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(properties).contains("quarkus.scheduler.metrics.enabled=true");
    }

    @Test
    @DisplayName("every @Scheduled method/identity resolves to a unique scheduler identity")
    void scheduledIdentitiesAreUnique() {
        JavaClasses classes =
                new ClassFileImporter()
                        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_JARS)
                        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                        .importPackages("stirling.software");

        Map<String, List<String>> ownersByIdentity = new LinkedHashMap<>();
        int scheduledMethods = 0;
        for (com.tngtech.archunit.core.domain.JavaClass javaClass : classes) {
            for (JavaMethod method : javaClass.getMethods()) {
                if (!method.isAnnotatedWith(Scheduled.class)) {
                    continue;
                }
                Scheduled scheduled = method.getAnnotationOfType(Scheduled.class);
                String identity =
                        scheduled.identity() == null || scheduled.identity().isBlank()
                                ? javaClass.getName() + "#" + method.getName()
                                : scheduled.identity();
                ownersByIdentity
                        .computeIfAbsent(identity, ignored -> new ArrayList<>())
                        .add(javaClass.getName() + "#" + method.getName());
                scheduledMethods++;
            }
        }

        assertThat(scheduledMethods).as("scheduled methods found by scan").isGreaterThan(0);
        assertThat(ownersByIdentity)
                .as("@Scheduled identities must be unique")
                .allSatisfy(
                        (identity, owners) ->
                                assertThat(owners)
                                        .as("duplicate @Scheduled identity %s", identity)
                                        .hasSize(1));
    }
}
