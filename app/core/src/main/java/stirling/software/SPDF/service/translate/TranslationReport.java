package stirling.software.SPDF.service.translate;

/** Counters and stage timings for one translation run. */
public record TranslationReport(
        int pagesSelected,
        int pagesTranslated,
        int blocksTranslated,
        int blocksSkipped,
        int modelRequests,
        int failedRequests,
        long layoutMicros,
        long modelMicros,
        long typesetMicros) {

    public TranslationReport(
            int pagesSelected,
            int pagesTranslated,
            int blocksTranslated,
            int blocksSkipped,
            int modelRequests,
            int failedRequests) {
        this(
                pagesSelected,
                pagesTranslated,
                blocksTranslated,
                blocksSkipped,
                modelRequests,
                failedRequests,
                0,
                0,
                0);
    }
}
