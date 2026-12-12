package stirling.software.common.security.web;

import java.util.List;

import jakarta.servlet.http.HttpServletRequest;

/** Request predicate; path patterns are Spring path patterns matched within the context path. */
@FunctionalInterface
public interface RequestMatcher {

    boolean matches(HttpServletRequest request);

    static RequestMatcher any() {
        return request -> true;
    }

    /** Any of {@code patterns} ({@code /a}, {@code /a/*}, {@code /a/**}), any method. */
    static RequestMatcher paths(String... patterns) {
        return method(null, patterns);
    }

    /** Pre-split patterns with wildcard segments compiled once, instead of per request. */
    static RequestMatcher method(String method, String... patterns) {
        List<CompiledPattern> compiled = new java.util.ArrayList<>();
        for (String pattern : patterns) {
            compiled.add(new CompiledPattern(pattern));
        }
        return request -> {
            if (method != null && !method.equalsIgnoreCase(request.getMethod())) {
                return false;
            }
            String path = pathWithinApplication(request);
            for (CompiledPattern p : compiled) {
                if (p.matches(path)) {
                    return true;
                }
            }
            return false;
        };
    }

    final class CompiledPattern {
        private final String[] segments;
        private final java.util.regex.Pattern[] wildcards;
        private final boolean matchAll;
        private final String prefixBase;

        CompiledPattern(String pattern) {
            if (pattern.equals("/**") || pattern.equals("**")) {
                this.matchAll = true;
                this.segments = new String[0];
                this.wildcards = new java.util.regex.Pattern[0];
                this.prefixBase = null;
            } else if (pattern.endsWith("/**")) {
                this.matchAll = false;
                this.prefixBase = pattern.substring(0, pattern.length() - 3);
                this.segments = this.prefixBase.split("/", -1);
                this.wildcards = compileWildcards(this.segments);
            } else {
                this.matchAll = false;
                this.prefixBase = null;
                this.segments = pattern.split("/", -1);
                this.wildcards = compileWildcards(this.segments);
            }
        }

        private static java.util.regex.Pattern[] compileWildcards(String[] segments) {
            java.util.regex.Pattern[] out = new java.util.regex.Pattern[segments.length];
            for (int i = 0; i < segments.length; i++) {
                String seg = segments[i];
                if (seg.indexOf('*') >= 0 && !seg.equals("*")) {
                    out[i] = java.util.regex.Pattern.compile(segmentRegex(seg));
                }
            }
            return out;
        }

        boolean matches(String path) {
            if (matchAll) {
                return true;
            }
            String[] s = path.split("/", -1);
            if (prefixBase != null) {
                if (path.equals(prefixBase)) {
                    return true;
                }
                if (s.length < segments.length || !path.startsWith(prefixBase + "/")) {
                    return false;
                }
            } else if (s.length != segments.length) {
                return false;
            }
            for (int i = 0; i < segments.length; i++) {
                if (!segmentMatches(i, s[i])) {
                    return false;
                }
            }
            return true;
        }

        private boolean segmentMatches(int index, String segment) {
            String pattern = segments[index];
            if (pattern.equals("*") || (pattern.startsWith("{") && pattern.endsWith("}"))) {
                return !segment.isEmpty();
            }
            java.util.regex.Pattern wildcard = wildcards[index];
            if (wildcard != null) {
                return wildcard.matcher(segment).matches();
            }
            return pattern.equals(segment);
        }
    }

    private static String segmentRegex(String pattern) {
        StringBuilder regex = new StringBuilder();
        for (String part : pattern.split("\\*", -1)) {
            if (!regex.isEmpty()) {
                regex.append(".*");
            }
            regex.append(java.util.regex.Pattern.quote(part));
        }
        return regex.toString();
    }

    default RequestMatcher and(RequestMatcher other) {
        return request -> matches(request) && other.matches(request);
    }

    default RequestMatcher or(RequestMatcher other) {
        return request -> matches(request) || other.matches(request);
    }

    default RequestMatcher negate() {
        return request -> !matches(request);
    }

    String PATH_CACHE_ATTRIBUTE = RequestMatcher.class.getName() + ".pathWithinApplication";

    static String pathWithinApplication(HttpServletRequest request) {
        Object cached = request.getAttribute(PATH_CACHE_ATTRIBUTE);
        if (cached instanceof String path) {
            return path;
        }
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            uri = uri.substring(ctx.length());
        }
        int semi = uri.indexOf(';');
        if (semi >= 0) {
            uri = uri.substring(0, semi);
        }
        String path = uri.isEmpty() ? "/" : uri;
        request.setAttribute(PATH_CACHE_ATTRIBUTE, path);
        return path;
    }

    /**
     * Spring PathPattern subset: literal segments, {@code *}, {@code {var}}, trailing {@code /**}.
     */
    static boolean pathMatches(String pattern, String path) {
        if (pattern.equals("/**") || pattern.equals("**")) {
            return true;
        }
        if (pattern.endsWith("/**")) {
            String base = pattern.substring(0, pattern.length() - 3);
            return path.equals(base)
                    || (path.startsWith(base + "/") && segmentsMatch(base, path, true));
        }
        return segmentsMatch(pattern, path, false);
    }

    private static boolean segmentsMatch(String pattern, String path, boolean prefixOnly) {
        String[] p = pattern.split("/", -1);
        String[] s = path.split("/", -1);
        if (prefixOnly ? s.length < p.length : s.length != p.length) {
            return false;
        }
        for (int i = 0; i < p.length; i++) {
            if (!segmentMatches(p[i], s[i])) {
                return false;
            }
        }
        return true;
    }

    private static boolean segmentMatches(String pattern, String segment) {
        if (pattern.equals("*") || (pattern.startsWith("{") && pattern.endsWith("}"))) {
            return !segment.isEmpty();
        }
        if (pattern.indexOf('*') < 0) {
            return pattern.equals(segment);
        }
        return WILDCARD_CACHE
                .computeIfAbsent(pattern, p -> java.util.regex.Pattern.compile(segmentRegex(p)))
                .matcher(segment)
                .matches();
    }

    java.util.concurrent.ConcurrentHashMap<String, java.util.regex.Pattern> WILDCARD_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
}
