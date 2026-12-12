# Quarkus 4.0.2 performance / size iteration (Dec 2026)

Branch: `perf/quarkus-402-modernization` (clone of
`upstream/claude/quarkus-latest-migration-ab105f` @ `e14bd63200`).
Workload note: benchmark numbers below are macOS (18 cores, login off via seeded
`security.enableLogin=false`, `-Xmx2g`, host under unrelated load up to ~100 —
absolute wall times drift; CPU-per-request deltas for the parser change are
~3–7×, far above noise). PDFs: random-noise image PDFs, 267 KB / 4.9 MB / 47 MB.
Server CPU from `ps` time deltas (includes warmup requests).

## Discrepancy found in the 9 Dec report

The report describes two patched Quarkus classes plus
`quarkus.http.limits.max-chunk-size=64K` as shipped on the branch. The branch
actually contained only the `MultipartParser` CR-jump copy: no
`MultiPartParserDefinition` copy and no `max-chunk-size` anywhere. The headline
upload numbers were from uncommitted experiments. This iteration lands them
for real (below).

## Measured variants (CPU per request, incl. warmup)

| Variant | reject 47 MB (400) | rotate 4.7 MB @8c | rotate 4.7 MB @32c | rotate 267 KB @32c |
|---|---|---|---|---|
| 4.0.1 + CR-jump parser (branch HEAD) | 837 ms | 166 ms | 320 ms | 23 ms |
| 4.0.2 + CR-jump parser | 773 ms | 140 ms | 286 ms | 30 ms |
| 4.0.2 + both upload patches | **115 ms** | **62 ms** | **74 ms** | **6.5 ms** |
| 4.0.2 + upload-handler patch only (no max-chunk) | 335 ms | 94 ms | 186 ms | 20 ms |

Throughput (4.0.2 + both patches): rotate 4.7 MB 42→136 req/s @8c,
20.5→74.2 req/s @32c; small-file rotate 266→1,039 req/s @32c.
Attribution: both pieces are required. `max-chunk-size=64K` makes the
Vert.x→Undertow bridge deliver 64 KB chunks; the 64 KB `parseBlocking` buffer
stops the 1 KB read/write syscall churn. Either alone leaves most of the gap.

## Implemented in this iteration

1. **Quarkus 4.0.1 → 4.0.2** (`build.gradle` plugin + BOM). Verified against
   Maven Central; BOM still pins the LGPL `jboss-transaction-spi` 8.0.0, so
   the 9.0.0 force stays. Upstream `MultipartParser` 4.0.1→4.0.2 semantic diff
   is empty (CR-jump copy still applies cleanly). No server-side multipart fix
   in 4.0.2 — both patches remain necessary.
2. **Patched `MultiPartParserDefinition`** (second copied class, same
   removed-resources mechanism as `MultipartParser`): `parseBlocking` reads
   64 KB (was hard-coded 1 KB), bulk-writes the in-memory spool instead of a
   per-byte loop, drops a redundant `Arrays.copyOf(toByteArray())` at `endPart`.
   Plus `quarkus.http.limits.max-chunk-size=64K`.
3. **JPDFium ephemeral saves**: 8 `save(Path)` sites in merge/split/redact
   paths now `saveTo(path, SaveOptions.ephemeral())` — skips the
   fsync-publish (`OutputTransaction.publishDurable`) that cost up to ~4 s
   per small request on disk-backed temp dirs. All targets are
   request-lifetime temp files. PDFBox sites untouched.
4. **Removed unused `quarkus-mailer`** (proprietary): nothing imports
   `io.quarkus.mailer.*` or Qute; mail uses hand-copied `JavaMailSenderImpl`
   over `jakarta.mail`. Replaced with direct `org.eclipse.angus:angus-mail`
   (already a runtime dep via `:common`). Drops the mailer extension + Qute
   (235,144,191 → 234,180,444 bytes measured; SimpleJavaMail stays —
   `EmlParser` in `:common` uses it) and one extension's boot registration.
5. **Zip output buffering**: file-backed `ZipOutputStream` sites wrap the
   stream in a 256 KB `BufferedOutputStream` (13 production sites).
6. **Bounded metrics**: `MetricsFilter` caches `http.requests` counters and
   caps distinct session-tagged meters at 10,000 (overflow folds into one
   shared counter). Previously one never-evicted meter per session forever —
   registry and every Prometheus scrape grew without bound.

## Tree-shaking (round 2: enabled with exclusions)

`quarkus.package.jar.tree-shake.mode=classes` on the uber-jar (round-1
measurement, no exclusions): 235,144,191 → 193,754,510 bytes compressed
(−18%). Round 2 enables it **with** the safe-first
`quarkus.package.jar.tree-shake.excluded-artifacts` list (BouncyCastle ×3,
POI/poi-ooxml/XMLBeans, Batik bridge/transcoder, OpenSAML ×4 + Santuario
xmlsec, SnakeYAML-Engine): 234,185,637 → **199,468,291 bytes (−14.8%)**.
Smoke on the shaken jar: boot + liveness, main OpenAPI doc (2,584,864 B)
and group docs (file-processing 1,237,224 B — requires an explicit
`Accept: application/json`; without it the SPA fallback answers, identical
on shaken and unshaken jars), merge (200, valid 2-page PDF), split-pages
(200 zip), rotate/reject/small bench all correct at unshaken CPU levels.
Residual risk: proprietary-flavour reflection paths were not exercised
against the shaken jar — the excluded artifacts cover the known
reflection-heavy libraries (their classes verified present in the jar);
CI behave suites on the shaken packaging are the remaining gate.

## Jetty / Vert.x-native / virtual threads — settled

- **There is no `quarkus-jetty` extension** (quarkus.io/extensions 404,
  Maven Central zero hits for `io.quarkus:quarkus-jetty`). Jetty-in-Quarkus
  is not an option; the Jetty comparison stays a parser benchmark reference.
- **Servlet layer ≈ 0% for uploads** (report's minimal app; fleet agrees
  estimate <1–3% for small requests). Forcing the non-blocking `parse()` in
  servlet mode is unsafe: servlet pause/resume are no-ops, so `parser.parse()`
  could race. The patched blocking path is the right lever in servlet mode.
- Quarkus 4.0.2 fixes the HTTP/2 empty-DATA-frame truncation (#59095/#59169)
  and the HTTP/2+VT deadlock (#57911) — both argue for the 4.0.2 upgrade.

## Fleet research (100 area agents) — top next items, ranked

Implemented above from the fleet: mailer removal, metrics bound, ONNX thread
bound, zip buffering. Round 2 (section above) additionally implemented items
1, 2, 3, the factory part of 7, and the Agroal/compression parts of 11.
Remaining, by expected value:

1. **Remember-me does 3 reads + 1 write + rotation per request**
   (`PersistentTokenBasedRememberMeServices`): throttle rotation, merge
   get+update into one TX, or mint JWT on first remember-me success.
   Biggest login-on small-request cost found. Behaviour/security decision.
2. **Filter-chain duplication** (login-on path): JWT/UserAuth run in both
   outer and inner chains; `OncePerRequestFilter` builds its attribute-name
   string per call; normalized path recomputed per filter; `RequestMatcher`
   splits path per call; `AuditWebFilter` fills MDC keys no log format
   consumes; duplicate CORS (security + MVC). Cache names/paths once per
   request, drop dead MDC, dedupe CORS.
3. **CORS micro-costs**: regex recompiled per path-segment match
   (`RequestMatcher`), config lookup + `Vary` work even with no `Origin`
   header. Early-exit + precompiled patterns.
4. **G1 region size for large arrays** (Docker opts): at `-Xmx2g` region is
   1 MiB, so arrays >512 KB are humongous. A/B `-XX:G1HeapRegionSize=4m/8m`
   on quiet Linux; also A/B Parallel GC, and re-examine
   `G1PeriodicGCInterval=10000` (frees regions, does not uncommit — idle RSS
   ≈ peak committed either way) and `-XX:-UseBASE64Intrinsics` (no known
   JDK 25 correctness need; ~5 µs/cert decode penalty — drop after SAML test).
5. **Drop the commons-codec pin properly**: OpenSAML 5.3.0 / shib-support
   9.3.0 adds `net.shibboleth.shared.codec.base64.sanitizeWhitespace=true`
   for codec ≥1.23 strict Base64. Bump + property + SAML regression test,
   then remove the 1.22.1 force.
6. **Jackson Blackbird module** (`jackson-module-blackbird`, JDK ClassFile
   API codegen, claimed 1.19–2.32× on databind): A/B on JSON-heavy paths;
   polymorphic types fall back to stock serializers.
7. **PDFBox heap copies**: `createNewDocument()` uses unrestricted
   memory-only scratch for merge/split outputs; ~17 production
   `MultipartFile.getBytes()` full-PDF copies on top of already-spooled
   uploads (factory `filePath()` load exists). Bound scratch for outputs,
   convert hot sites to Path loads.
8. **Subprocess concurrency**: per-page Tesseract reloads (per type
   semaphore = 1, looped per page); semaphore defaults sum past core count
   across tool types, uncoordinated with `ResourceMonitor`.
9. **Leyden done properly**: Docker's runtime AOT training is boot-only
   (no HTTP load) and its 15–25% claim is unmeasured; `aot-jar` needs the
   explicit `jar.type=uber-jar` removed (aot auto-switch is blocked by it).
   Train with representative HTTP load, pin exact
   JDK digest build↔runtime.
10. **Native image build 12**: trace the captured channel owner with
    `--trace-object-instantiation=sun.nio.ch.*` + `-H:+PrintClassInitialization`
    (exact Mandrel spelling check first). Still a separate project —
    OpenSAML/Saxon/JNI remain the hard blockers.
11. **Housekeeping with real sizes**: fonts duplicated in jar
    (`static/fonts` 33 MB) and `/usr/share/fonts` in fat image (~20 MB
    compressed); universal release JAR ships all 8 JPDFium platforms
    (+59–89 MB vs per-arch); `quarkus.swagger-ui.always-include=true` and
    public `/v1/api-docs` in prod are product/security decisions
    (fleet areas 92/97/100); Agroal defaults (max 50) un-sized
    (area 54); compression media list includes already-compressed
    woff2/fonts (area 28).

## Round 2 (same day): fleet top items implemented

All on `perf/quarkus-402-modernization` after the round-1 commit. Host load
was 25–115 during measurement; CPU-per-request from alternating ABBA runs is
the reliable metric (wall/boot/RSS single-shots flagged where used).

**Security chain (fleet items 1–3)**

- `RequestMatcher`: patterns pre-split with wildcard segments compiled once
  at factory time (was regex compile per segment per request);
  `pathWithinApplication` cached in a request attribute (was recomputed by
  ~15 filters per request); static wildcard-segment regexes cached in a
  `ConcurrentHashMap`.
- `CorsFilter.addVary` fast path when no `Vary` header exists yet (the common
  case). Origin regexes were already precompiled in `CorsConfiguration`.
- Remember-me rotation throttled to 60 s: within the window the presented
  token still equals the stored token, so per-request auto-login skips the
  DB write + `Set-Cookie`. The window bounds off the token's stored date, so
  all cluster nodes agree; theft detection resumes at the next rotation.
- Filter dedupe: `OrderedFilterChain` runs every CDI `Filter` bean, and
  `JwtAuthenticationFilter`/`UserAuthenticationFilter` are also inside the
  security chains, so they were invoked twice per request (second run a
  no-op via `OncePerRequestFilter`, but still an invocation + attribute
  allocation). `FilterChainProxy.containedFilters()` now exposes chain
  members by identity and the ordered chain excludes them. When login is
  disabled the chains do not contain them, so they still run there exactly
  as before.
- `ValkeyRateLimitStore`: Bucket4j CAS `maxRetries=3` (default is unbounded
  — a hot bucket could spin a request thread against Valkey indefinitely).
  The filter already fails open on store errors, and a daily quota is not a
  security control, so bounded retries are the right trade.
- Compression media list trimmed: already-compressed font formats
  (woff/woff2/ttf/otf/…) removed from `quarkus.http.compress-media-types`.

**PDF path (fleet item 7, partial)**

- `CustomPDFDocumentFactory.load(MultipartFile)`: parser-spooled uploads are
  now parsed in place via non-deleting random-access read — no heap slurp
  for ≤10 MB uploads and no second temp-file copy for larger ones (the
  previous `>10 MB` path copied the spooled file to a fresh temp first).
  New `MultipartFile.spooledPath()` seam that never forces a spool;
  `InMemoryMultipartFile` keeps the old paths. Password loads unchanged.
  ABBA vs the round-1 jar: rotate 4.7 MB CPU/req within noise
  (@8c +10%, @32c −4%, small −15%, reject −10%) — no regression signal;
  the win is allocation/temp-IO, not headline CPU on this host.
- `getBytes()` removed at: `OverlayImageController` (PDF side →
  `load(MultipartFile)`), `ColorSpaceConversionStrategy` (→ `transferTo`),
  `ValidateComplianceController` (validates directly from the spooled file;
  bytes materialize only for the pass-through response). Remaining sites
  (`OfficeDocumentSanitizer`, EML/SVG helpers, proprietary audit/UA
  services, internal API client bodies) are byte[]-API-bound; converting
  them means changing those APIs' signatures — follow-up, not done here.
- Zip levels: bench on the bench PDFs showed `NO_COMPRESSION` 20–40× faster
  than default deflate at +0.07% size on already-compressed content
  (4.7 MB: ~130 ms → ~7 ms/file). `setLevel(NO_COMPRESSION)` applied at the
  10 file-backed sites that zip produced PDFs/PNGs (split ×4, chapters,
  poster, OCR, blank-page, extract-image-scans, PDF→CBZ, SVG→PDF).
  Deliberately excluded: `AutoSplitPdfController` (its PDFs are saved
  uncompressed by PDFBox — PDFBOX-6203 — so zip deflate is the only
  compression), `ExtractImagesController` (explicit `BEST_COMPRESSION` is
  documented author intent), `ConvertPDFToHtml`/`ExtractCSV` (text),
  `FormFillController` (explicit DEFLATED fields entry), `PipelineController`
  (arbitrary tool outputs, some uncompressed), `OfficeDocumentSanitizer`
  (format-internal). `BlankPageController` also gained the buffered
  and the buffered output it lacked.
- `JobQueue`: queued async jobs now run under a semaphore of
  `stirling.job.queue.max-concurrent-jobs` permits (default: cores). Before,
  dispatch was rate-limited but concurrently running jobs were unbounded on
  the virtual-thread executor.

**Runtime / boot (fleet items 4, 11 partial)**

- `DatabaseConfigSource`: non-SaaS Agroal pools sized — H2 max 10 / PG max
  20, min 2 (was Agroal default max 50). SaaS Hikari-mapped sizing unchanged.
- `EndpointRegistry`: lazy scan is now double-checked-locked (was an
  unsynchronised check-then-scan race on first concurrent requests).
  Jandex build-time collection remains the bigger follow-up (~10–50 ms
  one-off at first request, not boot).
- G1 heap-region A/B (`-XX:G1HeapRegionSize=8m` vs default, ABBA): mixed
  within noise (@8c better, @32c worse) — **no Docker flag change**;
  retest on a quiet Linux host before touching `_JVM_OPTS`.
- Jackson Blackbird micro-bench (DTO-shaped graph, 50k iters × 5 rounds):
  median stock-vs-Blackbird ratio 1.06 under load 100+ — inconclusive and
  Jackson is not the bottleneck here. **Not wired in** (no demonstrated
  benefit); retest on a quiet host.
- Docker heap sizing already has the fleet's container table in
  `scripts/init-without-ocr.sh` (MaxRAMPercentage 55/60/65/70% by container
  size, scaled MaxMetaspace) — nothing to add. Flag audit: the no-op-ish
  flags in standard `_JVM_OPTS` (`+UseG1GC`,
  `G1PeriodicGCSystemLoadThreshold=0.0`, `+UnlockExperimentalVMOptions`)
  are harmless defaults; `-XX:-UseBASE64Intrinsics` and
  `G1PeriodicGCInterval=10000` left untouched pending quiet-host A/B.

**Head-to-head vs current upstream main (Spring Boot 4.1.2, 3.6.0)**

Same harness, login off, `-Xmx2g`, alternating ABBA (host load 34–56).
Jar sizes: Spring fat jar 224.4 MB vs Quarkus uber-jar 223.3 MB (round-2,
pre-tree-shake). CPU per request (medians):

| Workload | Spring | Quarkus r2 | Δ |
|---|---|---|---|
| Rejected 47 MB upload | ~176 ms | ~170 ms | −3% |
| Rotate 4.7 MB @8c | ~99 ms | ~88 ms | −11% |
| Rotate 4.7 MB @32c | ~141 ms | ~143 ms | level |
| Rotate 267 KB @32c | ~12.2 ms | ~12.8 ms | level |

Wall-clock at 32 clients still favours Spring (37–45 vs 30–37 req/s on
4.7 MB) at equal CPU/req — contention/threading under external load, not
per-request cost. Boot-to-liveness: Quarkus ~10 s vs Spring ~26–54 s.
Idle RSS after GC: Quarkus 282–374 MB vs Spring 387–411 MB (noisy, treat
as indicative). Login-on small-request advantage (Dec report, 2.2–3.5×)
was not re-measured — this harness has no licence/API-key setup.

## Verification

- Targeted tests pass: `MetricsFilterTest`, `MergeControllerMoreTest`,
  `SplitPDFControllerTest`, `TextRedactionServiceTest`,
  `RedactControllerTest`; all modules compile (`:proprietary:compileJava`
  covers the ONNX + mailer changes).
- Live smoke on built jars: health, OpenAPI groups, Prometheus gate,
  rotate (200), rejected upload (400), merge (200, valid 2-page PDF),
  split-pages (200 zip).
- Full `task backend:check` was **not** run in this session (host load);
  run it before merge. Tree-shaken jar additionally needs the API/behave
  suites before enabling.
- Round 2 targeted tests pass: `:common` (factory, job queue, request
  matcher, CORS, remember-me, endpoint registry), `:stirling-pdf` (split
  ×4, poster, blank-page, overlay-image, validate-compliance, OCR,
  extract-image-scans, auto-split), `:proprietary` (DatabaseConfigSource,
  rate-limit, security configuration) + spotlessCheck on all modules.
  `OverlayImageControllerTest` stubs updated for `load(MultipartFile)`.
- Final combined-jar quick bench (`q402final`, unshaken): all statuses
  correct, but host load was 70-102 during the run, so its CPU/req
  (reject47 ~200 ms, rotate4.7@8c ~82 ms) is ~2x the earlier
  same-session alternating deltas and usable only as a correctness
  check. Boot/RSS single-shots under this load were discarded.

## Risks accepted with this iteration

- Two copied Quarkus classes to re-copy per upgrade (both now documented in
  file headers; fuzz/bench harness in the bench scratchpad re-validates the
  parser copy quickly).
- `max-chunk-size=64K` raises per-connection heap retention under many
  concurrent uploads (64 KB × connections) — the measured CPU win dominates
  at Stirling's concurrency.
- Ephemeral saves assume request-lifetime temp files (verified per site);
  a crash loses the temp output, which is deleted after the response anyway.
- Metrics overflow folds unique-user counting above 10k sessions into one
  bucket (previously: unbounded registry growth).
