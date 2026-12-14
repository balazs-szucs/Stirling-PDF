package stirling.software.SPDF.config;

import java.util.List;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

@ApplicationScoped
public class MetricsConfig {

    // Keep explicit app meters plus finite infrastructure families enabled. The old
    // blanket deny hid cluster, scheduler and JVM metrics even when their binders were on.
    static final List<String> ALLOWED_PREFIXES =
            List.of(
                    "stirling.mcp.",
                    "stirling.cluster.",
                    "stirling_cluster_",
                    "quarkus.scheduler.",
                    "quarkus_scheduler_",
                    "jvm.",
                    "process.",
                    "system.",
                    "jdbc.",
                    "agroal.",
                    "hikaricp.");

    @Produces
    @Singleton
    public MeterFilter meterFilter() {
        return new MeterFilter() {
            @Override
            public MeterFilterReply accept(Meter.Id id) {
                String name = id.getName();
                if ("http.requests".equals(name)
                        || ALLOWED_PREFIXES.stream().anyMatch(name::startsWith)) {
                    return MeterFilterReply.NEUTRAL;
                }
                return MeterFilterReply.DENY;
            }
        };
    }
}
