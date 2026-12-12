package stirling.software.SPDF.config;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import lombok.RequiredArgsConstructor;

import stirling.software.common.util.RequestUriUtils;
import stirling.software.common.web.OncePerRequestFilter;
import stirling.software.common.web.mvc.HandlerMapping;

@ApplicationScoped
@RequiredArgsConstructor
public class MetricsFilter extends OncePerRequestFilter {

    // Session-tagged meters are never evicted by Micrometer, so unbounded distinct
    // sessions would grow the registry (and every Prometheus scrape) without limit.
    // Cap distinct session meters; overflow requests fold into one shared counter.
    private static final int MAX_SESSION_COUNTERS = 10_000;

    private final MeterRegistry meterRegistry;
    private final ConcurrentHashMap<String, Counter> counters = new ConcurrentHashMap<>();

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (!RequestUriUtils.isTrackableResource(
                request.getContextPath(), request.getRequestURI())) {
            filterChain.doFilter(request, response);
            return;
        }

        try {
            filterChain.doFilter(request, response);
        } finally {
            String uri = countedUri(request);

            if (uri != null) {
                HttpSession session = request.getSession(false);
                String sessionId = (session != null) ? session.getId() : "no-session";
                String method = request.getMethod();
                String key = method + "\n" + uri + "\n" + sessionId;
                Counter counter = counters.get(key);
                if (counter == null && counters.size() >= MAX_SESSION_COUNTERS) {
                    sessionId = "overflow";
                    key = method + "\n" + uri + "\n" + sessionId;
                    counter = counters.get(key);
                }
                if (counter == null) {
                    String effectiveSession = sessionId;
                    counter =
                            counters.computeIfAbsent(
                                    key,
                                    k ->
                                            Counter.builder("http.requests")
                                                    .tag("session", effectiveSession)
                                                    .tag("method", method)
                                                    .tag("uri", uri)
                                                    .register(meterRegistry));
                }
                counter.increment();
            }
        }
    }

    private static String countedUri(HttpServletRequest request) {
        String contextPath = request.getContextPath();
        String requestUri = request.getRequestURI();
        String path =
                requestUri.startsWith(contextPath)
                        ? requestUri.substring(contextPath.length())
                        : requestUri;

        if (path.startsWith("/api/")) {
            Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            return pattern instanceof String s && s.startsWith("/api/") ? contextPath + s : null;
        }

        int secondSlash = path.indexOf('/', 1);
        return contextPath + (secondSlash < 0 ? path : path.substring(0, secondSlash));
    }
}
