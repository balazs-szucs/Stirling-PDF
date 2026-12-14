package stirling.software.saas.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;

import io.quarkus.scheduler.Scheduled;

/** SaaS schedulers must keep unique declarative identities. */
class SchedulerIdentityTest {

    @Test
    @DisplayName("every SaaS @Scheduled identity is unique")
    void scheduledIdentitiesAreUnique() {
        JavaClasses classes =
                new ClassFileImporter()
                        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_JARS)
                        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                        .importPackages("stirling.software.saas");

        Map<String, List<String>> ownersByIdentity = new LinkedHashMap<>();
        int scheduledMethods = 0;
        for (JavaClass javaClass : classes) {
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

        assertThat(scheduledMethods).as("SaaS scheduled methods found by scan").isGreaterThan(0);
        assertThat(ownersByIdentity)
                .as("@Scheduled identities must be unique")
                .allSatisfy(
                        (identity, owners) ->
                                assertThat(owners)
                                        .as("duplicate @Scheduled identity %s", identity)
                                        .hasSize(1));
    }
}
