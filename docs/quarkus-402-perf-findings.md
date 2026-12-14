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


## Round 3: fleet-40 + jar/perf experiments

40 read-only research agents (JVM/GC, packaging, HTTP/REST, security,
persistence, CDI/boot, PDF/native, deployment, modernization) plus local
experiments. Implemented below; everything else is documented verdicts.

**Jar size (uber-jar, compressed bytes)**

| Variant | Size | Δ |
|---|---|---|
| Round-2 shaken + exclusions | 199,468,291 | — |
| Round-3: drop BouncyCastle exclusions (shaker chain-analysis keeps reachable BC: 7,771→4,870 classes), exact-path sourcemap ignores, dependency-list off | 195,118,218 | −2.2% |

Ignored-entries are **exact paths** (HashSet contains in the builder), not
globs — `**.map` matched nothing. Four sourcemaps (swagger-ui bundle/preset/
css + bootstrap css) excluded by exact path; jakarta/javamail `.map`
resources untouched. Fonts stay in the jar (33 MB): they are
classpath-loaded at runtime by PDFBox-facing code, not just served; moving
them out is a product decision affecting the standalone jar.

**Implemented from the fleet**

- Security chain: `RequestMatcher` precompiled patterns + per-request path
  cache + regex cache; CORS `Vary` fast path; remember-me rotation throttle
  (60 s, stored-date based); ordered-chain dedupe of JWT/UserAuth (identity
  exclusion via `FilterChainProxy.containedFilters()`).
- Valkey rate-limit CAS retries bounded (`maxRetries=3`; filter fails open).
- PDF: `CustomPDFDocumentFactory` output documents from
  `createNewDocumentBasedOnOldDocument` now use mixed scratch (10 MB) instead
  of unbounded memory-only — the load path's file spill is no longer negated
  by a fully-heap output copy. `getBytes()` removed at ColorSpace
  (`transferTo`).
- Zip levels measured and applied at 10 binary-output sites (see round-2
  section for the bench; excluded sites documented there).
- `JobQueue` semaphore (round 2) plus the same permits acquired on the
  direct async path in `JobExecutorService` (the queued path is unreachable
  from endpoints today: `queueable=true` has zero callers).
- ProcessExecutor bug fix: settings were read from a never-wired
  `new ApplicationProperties()`, so every configured subprocess limit in
  `settings.yml` was silently ignored (e.g. QPDF 2 effective vs 4 configured).
  Now resolved from the CDI producer with a defaults fallback for tests.
- OpenAPI serving: JSON requests terminate in `OpenApiJsonDefault` with
  cached raw+gzip variants, strong ETag, 304 handling and 1 h public cache
  (was: Vert.x re-gzipped 2.5 MB per hit, ~25–80 ms CPU). Group docs now
  also answer without an explicit JSON `Accept` (SPA fallback no longer
  claims `/v1/*`).
- TempFile registry leaks: `deleteTempFile` unregisters when the file is
  already gone (factory deletes via `DeletingRandomAccessFile` bypassed the
  registry, leaking an entry per large load forever).
- Stamp fonts: byte-cached faces, no per-request temp-file copy.
- Agroal: acquisition-timeout restored to the Hikari-era 30 s in both
  self-hosted and SaaS mappings (Quarkus default is 5 s), leak detection
  300 s, multiple-acquisition warn.
- OpenSAML 5.2.1 → 5.3.0 (shib-support 9.3.0): drop the commons-codec 1.22.1
  pin (BOM 1.23.0 now resolves) with
  `-Dnet.shibboleth.shared.codec.base64.sanitizeWhitespace=true` set in
  `SPDFApplication.main` before OpenSAML loads. SAML trust engines cached
  per (entity, cert-set) instead of rebuilt per assertion.
  `SAML20AssertionValidator` call disambiguated for the new 5.3 constructor.
- Jackson: `ToolUsageSignalService` migrated from v2 databind to
  `tools.jackson` (the only true v2 consumer in own code; annotation-package
  imports elsewhere are Jackson 3-compatible and untouched). BCrypt hash via
  the non-deprecated `char[]` overload.
- ImageIO registry warmed at startup (`ToolIORegistry`) instead of spiking
  on the first image endpoint/OpenAPI build.
- Scheduler: the four 24 h boot-time DB/file cleanups now start delayed 10 m
  (the ≤1 s thundering herd remains for the cheap jobs).
- `LegalConsent` second-level cache READ_WRITE → READ_ONLY (append-only).
- MCP meter registration cached per (tool, outcome) instead of `register()`
  per call.
- Response copy buffers: static-file copy capped by payload up to 256 KB
  (was 16 KB alloc per request), region writer likewise (was 8 KB).
- Docker: drop Shenandoah experimental interval/uncommit flags (idle-cycle
  tax; defaults are the right fallback triggers), drop `+UseStringDeduplication`
  from Shenandoah images (G1-only feature, was a no-op), drop
  `-XX:-UseBASE64Intrinsics` (no JDK 25 justification; ~5 µs/cert penalty).
  `UnlockExperimentalVMOptions` kept (zero gain removing, protects custom opts).

**Measured and rejected / deferred**

- Leyden `aot-jar` spike (manual training with HTTP load):
  `app.aot` = 213 MB (+109% artifact). Alternating boots (×3):
  plain 3.60/3.86/3.60 s → Leyden 1.94/1.92/1.91 s (−47%); idle RSS
  795/780/804 → 622/630/638 MB (−21%); first-bench CPU equal-or-better
  (no time-to-peak regression at this scale). Not adopted as default
  packaging: cache size, exact-JDK/path pinning and Docker's existing
  runtime-training script (boot-only, custom classloader — likely
  near-zero benefit per fleet) need a deliberate rework. Best fit is the
  desktop cold-start path. Reverted to uber-jar after the spike.
- Code cache measured: with Docker's `-XX:ReservedCodeCacheSize=96m
  -XX:CICompilerCount=2`, boot + rotate/reject load peaked at **23.8 MB of
  96 MB (24%)**, zero flushes. Keep 96 m (decision rule was >80% → raise).
- G1 heap-region 8m A/B: mixed within noise — no flag change.
- Jackson Blackbird micro-bench (DTO graph): median ratio 1.06 under load —
  inconclusive, not wired in.
- Debug-info trim (`-g:lines,source`): ≤0.65 MB compressed on own classes —
  not worth the debugger cost.
- Vert.x native transport (epoll): no published gains, servlet path
  bottleneck elsewhere — parked. Swagger/OpenAPI prod exposure hardening,
  subprocess global budget + `--jobs` caps, static double-resolve fix,
  Fault-Tolerance migration, @ConfigMapping: documented follow-ups with
  recipes in the fleet findings (this doc's round-3 notes + part-2 backlog).



## Native (GraalVM/Mandrel) desktop spike

Goal: bootable native binary for the desktop backend (jlink today).
Environment: local Oracle GraalVM 25.0.4 does **not** work — Quarkus 4.0.2's
runner feature calls a Mandrel-only SVM API
(`registerBuildTimeIndyIncludeList` NoSuchMethodError). Working path:
`-Dquarkus.native.container-build=true` (Mandrel builder image, linux-arm64)
with `-Dquarkus.package.jar.enabled=false` (explicit `jar.type=uber-jar`
otherwise conflicts: "Outputting both native and JAR packages").

Blockers cleared, in order (all via command-line
`--initialize-at-run-time` except the first):

1. Lettuce pause detector NoClassDefFoundError (optional LatencyUtils
   missing) — fixed properly by adding `org.latencyutils:LatencyUtils:2.0.3`
   to `app/proprietary/build.gradle`.
2. `OnnxFormDetector` build-time init (ORT absent): runtime-init. Analysis
   then needs `ai.onnxruntime.OrtException` present → bundle ORT
   (`-PbundleOnnxRuntime=true`, as Docker does) + runtime-init
   `ai.onnxruntime.OrtEnvironment`. Form detection itself stays unavailable
   in native (JNI extraction does not work in native images) — same as
   today's desktop jar without bundled ORT.
3. commons-logging `Log4JLogger` (log4j1 absent): runtime-init.
4. Lettuce `DefaultClientResources.create()` captured a Netty
   `DnsNameResolverBuilder` instance into the image heap via a synthetic
   bean factory. Netty's own properties force that builder to RUN_TIME and
   GraalVM's suggested BUILD_TIME flag conflicts with them. What works:
   runtime-init on `DefaultClientResources` + its `Builder` (prevents the
   build-time instantiation path).
5. `SecureRandom` instance in image heap (static fields): runtime-init sweep
   over all 23 Stirling classes holding static
   SecureRandom/HttpClient/Executor/Random state (collected by grep).
6. commons-compress Zstd classes (optional zstd-jni absent): runtime-init.
7. `IssuerDiscoveryProbe` held cloud-metadata `InetAddress` instances in a
   static `Set` (the Dec report's unnamed build-11 channel): fixed in code —
   literals are resolved per check, no static address instances remain.
8. JJWT `io.jsonwebtoken.impl.security.Randoms` static SecureRandom:
   runtime-init (library class, same pattern as #5).
9. POI `RandomSingleton`, XSLF/XSSF class-initializer XMLBeans cast failures:
   runtime-init at package scope (`org.apache.poi.`, `org.apache.xmlbeans.`).
10. AWT `FontManager` captured at build time via a SmallRye-Config error
    message formatting path (`String.format` → `java.awt.Font.toString` →
    `SunFontManager` init → TrueTypeFont `FileChannel` in heap):
    runtime-init `sun.font.FontFamily`/`sun.font.SunFontManager`.

**Later blockers (builds 19–25):** build-time-init for XMLBeans
`DocumentFactory` cleared its heap instance; next were POI
`TypeSystemHolder`, JJWT/POI static `SecureRandom` holders, XSLF/XSSF
class-initializer XMLBeans cast failures (POI package runtime-init), and
AWT `FontManager` capture via a SmallRye config error-formatting path
(`String.format` → `java.awt.Font.toString` → `SunFontManager` init).
Pointing runtime-init at the whole AWT font stack conflicts with GraalVM's
supertype policies; `FontManagerFactory`+`FontFamily` runtime-init was the
combination that got past it. That exposed the current wall: a heap-verifier
failure on `AbstractInterruptibleChannel.closeLock` — some `FileChannel`
is created during augmentation (the build log shows PDFBox's
`FileSystemFontProvider` building its on-disk font cache at build time, but
runtime-init on the PDFBox font classes did not clear it, so the creator is
either another path or constructor execution from synthetic roots that
init-policy flags cannot defer).

**Build 26 (cancelled, inconclusive):** added runtime-init for `OfficeToPdfService` +
JPDFium's `stirling.software.jpdfium.panama` package (required for its FFM binding
classes). A follow-up audit then ruled the warm-up out as the channel creator:
`StartupEvent` fires only when the native image executes, never during augmentation, and
the warm-up thread, temp files and font scan are all runtime-side. The container compile
was cancelled by a server restart before heap verification, so build 26 proves nothing
either way. The diagnostic route stands: `--trace-object-instantiation=sun.nio.ch.FileChannelImpl`
(exact FQCN — a wildcard silently matches nothing) plus `-H:HeapVerifierVerbosity=3`
(spelling verified against Mandrel 25.0.5.1) via
`quarkus.native.additional-build-args-append`, then defer the named creator. PDFBox's
font-cache scan itself creates only transient, closed channels, so the creator is
elsewhere (AWT `SunFontManager` capture is the documented mechanism for this exact
verifier failure).

**Build 27 (watchdog-killed):** build-26 flags plus
`--trace-object-instantiation=sun.nio.ch.FileChannelImpl` and
`-H:HeapVerifierVerbosity=3` (verified active against Mandrel 25.0.5.1) and reports on.
The image generator's deadlock watchdog aborted the build (exit 30) after 37 minutes at
host load ~170: compilation starved, heap verification never ran, no creator named.
Build 28 drops `-H:+PrintClassInitialization` (105k lines of log volume that itself slows
the builder) and sets `-H:DeadlockWatchdogInterval=3600`.

**Builds 28–30 (same wall):** 28 reached heap verification in 19 minutes and died on the
original `closeLock` error; verifier warnings show `FontManagerFactory.instance` /
`X11FontManager` static fields being scanned despite package runtime-init. 29 flipped
`FontManagerFactory` from build-time-init to the `quarkus-awt` package set
(`sun.font,sun.awt,java.awt,sun.java2d` runtime-init): identical failure, AWT static
fields still scanned. 30 added `-H:TraceClassInitialization` for the six suspect classes: no
firings at all (their `<clinit>`s never execute in the builder), and
`--trace-object-instantiation` stayed silent throughout — the instance enters the heap
without class initialization (analysis-created constant or constructor-only paths), so
init-policy flags cannot defer it. Build 31 tries the canonical extension route
(`quarkus-awt` + `quarkus-pdfbox`, property-gated) instead of more CLI flags.

**Builds 31–36 (extensions route, stopped):** `-PstirlingNativeExtensions` adds
`quarkus-awt` + `quarkus-pdfbox:4.0.0` (off by default; JVM jar unchanged). The
`closeLock` wall disappeared; instead the heap scan names one runtime-init class per
build whose instance analysis embedded as a constant (Batik CSS opacity, officeconvert
`FontResolver`/`SubstituteGlyphs`, POI draw hints): `GlyphList`, `AlphaComposite`,
`Cursor`, `Drawable$DrawableHint`, `FontRenderContext`, `java.awt.Font` were cleared in
sequence by exact `--initialize-at-build-time` overrides; build 36 surfaced
`java.awt.geom.AffineTransform` next. Each is a safe immutable value type and iterations
cost ~1–4 minutes, but the tail (more AWT/Batik/POI constants) is unbounded from here.
Stopped at 36: finishing the spike means harvesting the remaining constants into
in-repo `META-INF/native-image` config (not CLI flags) and enabling the extensions in
the desktop task — a deliberate follow-up, not more blind iterations. No binary linked.

**Builds 37–38 (config codified, stopped):** the accumulated CLI flags were codified into
`app/core/src/main/resources/META-INF/native-image/stirling.software/stirling-pdf/native-image.properties`
(deduped runtime-init list + build-25 build-time list + the six exact overrides). Build 37
(repo config only, no CLI init flags) reproduced build 36's `AffineTransform` stop exactly
(2m03s), proving equivalence. Build 38 added bulk `--initialize-at-build-time=java.awt.geom`
(cleared `AffineTransform`); next named class: `java.awt.image.ComponentColorModel`. The
remaining tail is the `java.awt.image` constant family — same safe-value pattern, unknown
count. Stopped at 38 builds: the in-tree config is the durable artifact; finishing needs
the constant harvest completed in that file plus a desktop-task native target, as a
deliberate follow-up. Disk note: build 37's first attempt died on `No space left on
device` (98% full from other sessions' Docker images/build cache) — pruned dangling
images only (2 GB; the 39.7 GB "reclaimable" estimate shared layers with active images),
active images untouched.

**Builds 39–43 (bulk families, stopped at 43):** bulk package overrides cleared one
family per build — `java.awt.image` (build 40, after `ComponentColorModel`),
`java.awt.color` (build 41, `ICC_ColorSpace`), `sun.java2d.cmm` (build 42,
`ProfileDeferralInfo`) — then exact nested-class tokens proved necessary under the
runtime-init `sun.awt` package: `SunHints`/`SunHints$Value` cleared in build 43,
surfacing `SunHints$Key` next. Pattern: analysis embeds instances of runtime-init
classes as constants (static finals in Batik/POI/PDFBox/officeconvert paths); bulk
build-time packages work only where no runtime package token competes (longest-prefix
wins), nested classes need individual exact tokens. Stopped at 43 builds total: every
discovered override is recorded in the in-repo `native-image.properties`, and finishing
the harvest (`SunHints$Key` and beyond) plus wiring the desktop task is the deliberate
follow-up — not more blind iterations. No binary linked.

**Accumulated flags (build 25):** runtime-init — OnnxFormDetector,
Log4JLogger, OrtEnvironment, Lettuce DefaultClientResources(+Builder), 23
Stirling static-state holders, commons-compress Zstd×2, JJWT Randoms, POI
RandomSingleton + XSLFSimpleShape + XSSFChartSheet, sun.font.FontFamily +
FontManagerFactory, PDFBox FileSystemFontProvider/FontCache/PDFontFactory;
build-time-init — XMLBeans DocumentFactory, POI TypeSystemHolder.
Command-line: `-Dquarkus.native.enabled=true
-Dquarkus.package.jar.enabled=false -Dquarkus.native.container-build=true
-PbundleOnnxRuntime=true -PjpdfiumPlatforms=none
-PjpdfiumNativePlatforms=linux-arm64`. No linked binary was produced in
this spike (25 builds).

Builds 7→11 reached 26,053 reachable types (vs ~75k in the Dec report's
Mandrel attempts — tree-shaking plus current augmentation trims the graph).
Each late-stage retry costs ~12 min of container compilation, so remaining
blockers after #6 are being iterated sparingly. The flag set that got
furthest is recorded in the build logs under the bench scratchpad
(`native-build*.log`); for a real desktop native target the flags belong in
the desktop build (`-Dquarkus.native.additional-build-args` in
`.taskfiles/desktop.yml` or a `META-INF/native-image` config in the app),
with per-OS Mandrel on CI runners (macOS arm64 binary cannot come from the
Linux container build used here).

If a binary links: smoke = boot in linux/arm64 container with staged
linux-arm64 JPDFium natives on `java.library.path`, rotate + merge curls,
boot/RSS vs jlink baseline (66 MB runtime + 195 MB jar, ~42 s cold start
measured under load in the fleet audit).

**Builds 44–55 (harvest resumed, paused at parse stage):** with the codified
`native-image.properties` in place, heap-verifier failures now iterate in ~90 s
(container analysis cache warm). Harvested into the properties file, each verified
by the next named failure: `sun.awt.SunHints$Key`, `sun.awt.SunHints$LCDContrastKey`,
`java.awt.Rectangle`, `javax.imageio.ImageTypeSpecifier`, `java.awt.Color`,
`java.awt.SystemColor` (all build-time-init), and run-time-init for
`officeconvert...Encryption` (embedded `SecureRandom`), Batik
`DefaultFontFamilyResolver` (embeds an `AWTGVTFont` list). Heap verification now
PASSES with this config. The blocker moved to parse stage: unresolved elements
for optional dependencies absent from the image classpath (and absent on the JVM
classpath too — verified in the Gradle caches), reported because the referencing
classes are registered for linking at build time:
`OriginalSmimeDetailsImpl` (simple-java-mail smime), veraPDF
`StaticContainers` (wcag-algorithms), AWS CRT `CRC64NVME`, plus method-level
skews (`LogFactoryImpl.handleThrowable`, commons-compress zstd ctor,
mbassy `ElFilter.isELAvailable`, coveo `SamlClient.setSPKeys`). Neither
run-time-init (properties or CLI position) nor
`-H:+ReportUnsupportedElementsAtRuntime` suppresses parse-time unresolved
errors. Finishing requires deliberate dependency work — add the missing
artifacts (wcag-algorithms, smime-support, aws-crt checksums) or align the
skewed versions — scheduled as its own change, not more blind iterations.
No binary linked; desktop task wiring still pending on top of this.


## Round 4: fleet follow-through (implemented)

From the 48-agent research fleet + 16 standalone experiments. Host load was 70–90
throughout, so no wall-clock deltas are claimed from this session; each item rests on a
measured unit cost or a source-level audit, and all pass the targeted tests under
Verification.

- **H2 2.3.232 → 2.4.240.** The part-2 claim that 2.4 changed the file format was
  wrong: MVStore stays `format:3` in both (source-verified), the PostgreSQL-mode block
  is byte-identical, and 2.3.232-created files — including real fixtures under
  Stirling's exact URL params — open and write under 2.4.240 with no warnings,
  bidirectionally. 2.4.240 also carries the compaction data-loss fix for a 2.3.232
  restart-corruption regression. Throughput experiment: parity within noise. The pin
  stays (Quarkus' BOM wants 2.5.252, unreviewed); the DB filename
  (`stirling-pdf-DB-2.3.232`) is a label, deliberately unchanged.
- **First-use font scans off the request path.** PDFBox builds its system-font cache on
  the JVM's first font lookup (~3.0 s cold / ~0.9 s warm-cache per fresh JVM,
  standalone experiment) and AWT font-manager init measured ~1.6–2.7 s on first
  `getFamily()`. `OfficeToPdfService`'s daemon warm-up thread now also constructs a
  Standard-14 font and touches `Font.getFamily()` (best-effort; a failed warm-up just
  means the first real lookup pays, as before).
- **Boot trims.** VeraPDF foundry initialisation in both services deferred from
  `@PostConstruct` to first validation call (double-checked, attempted once).
  `TempFileCleanupService`'s startup sweep runs on a daemon thread in non-container
  mode (the 24 h age guard protects files current requests create); container mode
  (`maxAge=0`) stays synchronous. `KeyPairCleanupService`'s boot `@PostConstruct` prune
  dropped; the 24 h scheduled run remains.
- **Static serving: single resolve + ETags.** `StaticResourceRouting` resolved every
  hit twice (exists + handle: duplicate decode, handler-pattern scans, jar opens and
  stats). One `resolve()` now returns a `Found` carrying handler + validator, and jar
  lookups merged to a single connection. Validators: strong CRC+size ETags for jar
  entries, weak mtime+size for files; `If-None-Match` takes precedence over
  `If-Modified-Since`. Deliberate deviation from the design sketch: one dummy stream
  open+close per jar connection is kept — with `useCaches(false)` dropping it leaks the
  JarFile handle per lookup.
- **`SseEmitter` race + retention.** `complete()` before `toMulti()` scheduled a
  30-minute timer pinning the emitter; a throwing timeout callback skipped
  `complete()`; callback lists were never cleared. Fixed, with `SseEmitterTest`.
- **Settled without change:** Jackson Blackbird retest ≈1.11× mean but under load that
  swung ±35% per block (not adopted, same verdict as round 3); gzip level 6 is the knee
  (L9 buys 6.6% size for ~7–10× time); `transferTo`/`FileChannel` copy beats an 8 KB
  manual loop ~13× (round-3 256 KB buffers already capture this); SHA-256 ≈2.9 GB/s
  (AArch64 SHA intrinsics) vs CRC32C ≈11 GB/s (no hot SHA3 sites to convert);
  ScopedValues stay ThreadLocal (no STS inheritance on Stirling's executor paths);
  structured concurrency is still preview (revisit `CustomPDFDocumentFactory` when
  final); pgjdbc prepared-statement defaults are already effective (Quarkus 4.0.2 has
  no JDBC prepared-statement-cache property); Lettuce/Valkey is a true per-node
  singleton (Bucket4j CAS is inherently 2 RTT per limited-role POST); zero same-GA
  duplicate dependencies in the resolved classpath; configuration cache remains
  blocked by env reads at configuration time (only worth fixing together with CI
  cache-restore wiring); Gradle 10 readiness = implicit parent-property lookups
  (145 warnings) + one `exceptionFormat "full"` line, scheduled separately.
- **Audited, follow-up (not implemented):** subprocess thread caps — no external tool
  caps its threads and `ProcessExecutor` cannot set per-tool env, so OCRmyPDF is ≥2×
  oversubscribed at 4 cores with unbounded nesting (workers × tesseract-OpenMP ×
  Ghostscript, invisible to the executor); OfficeConvert's Admission slots (`2×cores`
  auto) and JobQueue permits (`1×cores`) are independent gates (sync conversions, the
  default path, bypass JobQueue entirely); AuditWebFilter's six MDC keys are consumed
  by nothing in the default formats (removal deferred — operators may reference them
  from custom formats); rolling file/console logging is fully synchronous (async
  handlers available behind config, not enabled here).

## Round 5: subprocess thread caps, admission alignment, async logging

- **Subprocess thread caps.** `ProcessExecutor` gained an env-aware overload (children
  inherit to anything they spawn) and `threadBudget()` = cores ÷ permits (minimum 1), so
  permits × threads ≤ cores by construction. Applied: OCRmyPDF `--jobs <budget>` (permit
  default 2 → cores/2 workers) plus `OMP_THREAD_LIMIT=1`/`OMP_NUM_THREADS=1` env pinning
  each worker's tesseract to one OpenMP thread (the Errno-38 retry still appends `--jobs 1`,
  which wins as the last argparse occurrence); Ghostscript `-dNumRenderingThreads=<budget>`
  at all seven `gs` call sites; BLAS/OpenMP env = 1 for the Python webp path. Residuals:
  Ghostscript invoked *by* OCRmyPDF keeps its own argv (no env knob exists) though its
  rendering is largely serial; FFmpeg's endpoint is commented out upstream; qpdf is
  single-threaded; direct tesseract's permit of 1 already bounds it to one core's worth.
- **Admission/JobQueue alignment.** `OfficeToPdfService` auto mode (setting 0) now passes
  `JobQueue.configuredPermits()` (new stateless accessor; `start()` uses it too) as
  Admission's `maxConcurrent`, instead of the library's `2×cores` auto slots. Sync
  conversions still bypass JobQueue permits entirely — acquiring them on request threads
  risks servlet-pool starvation — so the residual worst case is sync-office (cores) +
  async-other (cores) = 2×cores, down from 3×.
- **Async logging.** `quarkus.log.file.async.enabled` and
  `quarkus.log.console.async.enabled` on; request threads no longer format+write+rotate
  inline. `AUTHLOG`/`AUTHCONSOLE` stay synchronous: auth-failure records are low-volume
  and must not be dropped. Accepted trade-off: main-handler records queued at crash/kill
  can be lost.

## Round 6: boot and per-request trims

- **`AuditWebFilter` deleted** (with its test). Its six MDC keys (userAgent, referer,
  acceptLanguage, contentType, userRoles, queryParams) are consumed by no code and no
  default log format (grep-verified); the filter cost four header reads, two
  string joins, a `getParameterMap()` parse and six MDC put/removes on every request.
  Operators with custom formats referencing those `%X` keys lose them.
- **CertificateValidationService lazy trust store.** Mozilla/system/OS trust parsing
  moved from `@PostConstruct` to first use (`buildAndValidatePath`,
  `getSigningTrustStore`), double-checked; a preset store counts as initialised, and a
  failed load resets to null so the next call retries cleanly instead of using partial
  anchors. Signature-validation latency now pays the parse once instead of every boot.
- **ExternalAppDepConfig lazy probes.** Tool probing (five binaries + python chain,
  ≤8 s worst case) runs once on first `isDependenciesChecked()` (the app-config path)
  instead of at boot; attempt-once semantics are pool-safe (the pool shuts down in
  `finally`, so no retry path exists). Residual: endpoints can show enabled until the
  first config read triggers probes — the frontend loads app-config at startup, so the
  window is one request.
- **ReactRoutingController lazy caches.** `init()` is now idempotent first-use from the
  handler funnels (`rootPage`, `serveIndexHtml`, mobile handlers, tauri callback,
  `servePrerenderedOrIndex`); boot no longer scans classpath prerendered routes or reads
  index/mobile HTML. `CleanUrlInterceptorMvcTest` updated (init before presetting caches).

## Round 7: configuration cache

All configuration-time environment reads converted to tracked providers
(`gradle.providers.environmentVariable/systemProperty/gradleProperty` in
`settings.gradle`'s flavor lookup + plugin repositories, `providers.*` in root
`isSecurityDisabled`/`getEnv`/Maven credentials/SwaggerHub owner+token), so flavor
selection and credentials are configuration-cache inputs instead of untracked reads.
Also: `taskGraph.whenReady` spotless disabling replaced with config-time live matching;
`generateOpenApiDocs` allocates its free port at execution time (was a config-time
`ServerSocket` baked into the graph) and captures providers instead of `layout`;
`writeVersion`/`printVersion` capture the version string; `copyJacocoAgent` captures
the `jacocoAgent` collection instead of the project. Verified: `help`,
`printVersion` (store + reuse) and `:common:compileJava` (incl. spotlessApply) all pass
with `--configuration-cache` in strict (problems-as-errors) mode, and
`STIRLING_FLAVOR=saas help` configures cleanly. Enabled in `gradle.properties` with
`problems=warn`: clean graphs reuse the cache; graphs still blocked by plugin tasks
(SwaggerHub/license/sonar, script-closure tasks such as `stageJpdfiumNatives`) warn
instead of failing CI and simply don't reuse. Full enablement remains future work.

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
- Round 3 targeted tests pass: `:common` (ProcessExecutor, factory,
  TempFile, JobExecutor/JobQueue, ToolIORegistry, BCrypt), `:stirling-pdf`
  (Stamp, ReactRouting, ToolIO), `:proprietary` (SAML, McpCallObserver,
  ToolUsageSignal, DatabaseConfigSource), `:saas` (LegalConsent via
  `STIRLING_FLAVOR=saas`). Live smoke on the round-3 jar: OpenAPI gzip +
  ETag/304 verified by curl, group docs serve JSON with and without
  `Accept: application/json`, code-cache peak measured at 24% of cap.
- Round 4 targeted tests pass: `:common` (`SseEmitterTest`, new), `:stirling-pdf`
  (`WebMvcConfigTest` single-resolve/ETag parity, `OfficeToPdfServiceTest`),
  `:proprietary` (`KeyPairCleanupServiceTest`, `DatabaseConfigTest`); spotless clean
  on all three modules, no churn outside the touched files. Live smoke on the
  round-4 jar (host load ~88, wall times indicative only): `started in 49.4s` wall /
  23.4 s CPU / 321 MB RSS, rotate ×2 HTTP 200 with valid `%PDF` output (0.48 s / 0.01 s
  wall; +0.9 s process CPU across both). `/q/health` 404s in this build (health
  endpoint not exposed on the main port) — rotate 200 is the liveness evidence.
- Rounds 5–6: full `task backend:check` (format + `:common`/`:stirling-pdf`/
  `:proprietary` suites). First run exposed 18 test failures from the new env overload
  and thread caps (mock stubs on the 1-arg overload, command-index assertions) plus the
  async-sweep assertion and four eager-trust-store assumptions — each fixed in the test
  (3-arg stubs, index shifts, poll-for-async, lazy-getter expectations) and rerun green,
  including a solo rerun of `ToolUsagePostgresConcurrencyTest` whose first failure was a
  Testcontainers startup timeout at load ~170. With those reruns, every test in the
  suite passes (4,998 in `:proprietary` alone).
- Round 7: `--configuration-cache` strict-mode passes for `help`, `printVersion`
  (second run reuses the stored entry) and `:common:compileJava`;
  `STIRLING_FLAVOR=saas help` configures cleanly after the env-provider conversion.
  Gradle 10 implicit-lookup warnings verified at 0 via
  `./gradlew help --warning-mode all`.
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
- Font warm-up scans system fonts in a background thread at every boot (CPU-seconds off
  the request path; on a fontless container the PDFBox scan is near-empty and the AWT
  touch fails soft to a debug log — the first real lookup retries as before).
- The H2 filename still says 2.3.232 while the jar is 2.4.240 — a label kept so
  existing DB files are found; renaming it needs an explicit file-move migration.
- Thread caps trade idle-machine peak throughput for a bounded worst case
  (permits × threads ≤ cores); Ghostscript pdfwrite is largely serial in interpretation,
  so the rendering-thread cap costs little there.
- Async log handlers can drop queued main-handler records on crash/kill -9 (accepted;
  `AUTHLOG` stays synchronous so audit-failure records are not at risk).
- Lazy dependency probes: the first app-config request pays probe latency (≥8 s only
  with a broken PATH; ~100 ms typical), and tool endpoints can briefly show enabled
  before probes run.

## Round 8: fleet P0 follow-through (Dec 2026)

Implemented from the fleet backlog, each batch verified with its targeted suite before
commit:

- Ghostscript hardening (`cb42f737f0`): pin 10.08.1; explicit `-dSAFER` at all seven
  direct `gs` sites (safety previously rested on the >=9.50 default-on); dead bare-directory
  `--permit-file-read/write` grants fixed to `/*` at the PDF/X and font-embed sites (a bare
  dir matched nothing — coverage came from CLI auto-permit); `ProcessExecutor.validateCommand`
  rejects `-dNOSAFER`/`-dDELAYSAFER`.
- **API keys cannot manage API keys** (`0b820b6836`): `PrincipalPolicy.isHumanUser` excludes
  `ApiKeyAuthenticationToken` (legacy key reveal/rotate endpoints), and
  `ApiKeyManagementService.requireCaller` returns 403 for API-key principals — covering the
  SaaS flavor too, whose `EntitlementGuard` only blocked anonymous callers.
- **IndexedDB quota governance** (`333370f6c7`): persistent storage requested once per
  session; stores preflight against `StorageManager.estimate` and reclaim orphaned
  superseded versions (never live leaves) when short; a quota refusal during the write gets
  one reclaim-and-retry, then fails as a typed `StorageQuotaError` with a single alert.
  `fileActions` no longer swallows quota failures behind a resolved `addFiles` — they are
  rethrown after all chunk writes settle. `getStorageStats` subtracts origin-wide usage when
  reported. Frontend vitest 7 files / 45 tests + core typecheck green.
- **`maxParallelForks`** (`17c9aa9f0f`): the setting sat on the root project (no tests —
  a silent no-op); moved into `subprojects`, capped at 4 forks.
- **JobQueue Phase 1** (`661a20eff5`): the shared execution semaphore is fair (slots granted
  in arrival order); all three acquire sites (queued, async, and now synchronous — previously
  the one ungated path) use a bounded `tryAcquire` against `max-wait-time-ms`. Sync slot
  timeout fails fast with 503; pre-start (null permits) behaviour unchanged.
- **VeraPDF spool** (`673083002f`): `validatePDF` no longer slurps the document with
  `readAllBytes` — veraPDF parses it up to three times, so inputs above 64 MB spool to a
  temp file (streamed copy), each parse opens a fresh `FileInputStream`, `hasOversizedXmp`
  gains a `Path` overload, and the spool is deleted in a `finally`. Test asserts the verdict
  on a >64 MB document and zero temp-file residue.

**Verification:** full `task backend:check` green after Round 8 (format:check + all
module tests, 1m57s test phase with parallel forks actually active). The first attempt
failed at configuration-cache store: root `:compileJava` could not resolve version-less
`io.quarkus:*` api deps consumed from subprojects (their platform is not published to
consumers; root is NO-SOURCE so execution never noticed). Fixed by declaring the same
`quarkus-bom` platform on root (`dd9f2c8ef8`); `:compileJava` CC store verified twice
before the full rerun. This also retroactively validates the round-7 CC advisory
rollout against the `./gradlew test` graph, which had not been run since.

**Upstream sync (Dec 2026):** merged `upstream/main` (57 commits, 567 files) into this
branch (`ae88ccf89d`), 19 conflicted paths resolved by porting upstream logic into the
Quarkus shapes: CSV/Excel via Office Convert 0.6.0, desktop-only analytics endpoint,
firewall C1/C0 semantics from #9267, SIEM audit streaming ported to CDI (logback-only
encoder/cleaner/postprocessor dropped; Quarkus JSON-logging equivalent is follow-up).
Full `backend:check` + frontend install/typecheck/vitest green after the merge.

### Deferred backlog (fleet items not yet implemented)

Tier 2 — needs an API-shape change, do as one deliberate pass each:

- Streaming response family: `OfficeToPdfService.convertHtml` output, `AttachmentService`
  ZIP `BAOS` (whole-archive heap copy), `PdfSigningServiceImpl` input/output buffers. All
  sit behind `byte[]` controller boundaries; fix by threading temp-file/`Resource` returns
  through the three convert controllers and the cert-sign session flow.
- Thumbnail worker pool + `Blob` returns in `thumbnailGenerationService`.
- Webhook outbound outbox/retry + inbound timestamp/dedup.
- API-key P0-2: legacy plaintext keys to hash-at-rest, and remove `InternalApiClient`
  impersonation. Scoping (Dec 2026): portal keys are already hashed (`api_keys.keyHash`);
  the plaintext surface is the legacy `users.apiKey` column — generated raw in
  `UserService.generateApiKey`, revealed by `getApiKeyForUser`/`UserController.getApiKey`,
  validated by `findByApiKey` in three places, plus user-chosen custom keys stored raw.
  `migrateLegacyKey` already shadows the legacy key into a hashed row on portal listing but
  deliberately leaves the plaintext. The clean sequence is: null the column right after a
  successful shadow insert (auth continues via the hash row), make rotation mint `api_keys`
  rows shown once instead of refilling the legacy column, and retire the reveal endpoints
  (frontend settings must stop expecting reveal-on-demand). Needs the frontend settings
  change in the same pass — do not null the column without it, or reveal silently rotates
  to a fresh plaintext key via `getApiKeyForUser`'s generate-on-null path.

Tier 3 — decisions recorded by the fleet, not scheduled:

- Flyway (heal-then-baseline) over Liquibase; Tika ingress-only; hand-rolled MCP stays;
  HTTP/JSON to the Python engine stays; Valkey stays (no Infinispan); custom audit stays
  (no Envers); Quartz only selectively for multinode-Postgres timers.
- Leyden `aot-jar` cache as the desktop packaging default (measured round 3: boot -47%,
  RSS -21%, +213 MB cache) — packaging decision, not code.
- Native image finish: harvest `SunHints$Key` onward into `native-image.properties`, enable
  extensions in the desktop task, link, container-smoke with production H2 URL.

## Round 9: fleet #2 synthesis, strict configuration cache, quick wins (Dec 2026)

A second fleet (~100 agents, areas the first fleet did not cover, cross-checked against
Keycloak/Quarkus/PDFBox and other Java projects) was synthesized into the verdicts below.
Implemented this round from its confirmed list; the rest is recorded as backlog, not
scheduled work.

**Strict configuration cache** (`problems=fail` in `gradle.properties`, was `warn`):

- `stageJpdfiumNatives` was broken outright (not just on reuse): its `doLast` reached the
  `jpdfiumVersion` ext property through the task, and captured `Configuration` objects.
  Fixed by capturing the version string and resolved file lists as locals in the register
  closure (the `printVersion` pattern), adding the xz classpath as a declared input, and
  the same eager-`singleFile` capture for `jpdfiumLicensesJar-*`. Verified: store, reuse,
  and execution-from-reused-cache (outputs deleted between runs) all pass, checksums intact.
- License-report tasks are execution-incompatible with the cache in any mode (confirmed:
  53 serialization problems under strict, all `Project` references inside the jk1 plugin's
  tasks). `.taskfiles/backend.yml` license commands now pass `--no-configuration-cache`
  (keeping `--no-parallel`); the tasks themselves pass (29s).
- SwaggerHub plugin 1.3.2 removed (its `UploadTask.isPrivate Boolean` is the build's sole
  Gradle 10 deprecation; 1.3.2 is the latest upstream). The workflow now curls the same
  request the plugin's own client made — verified against the plugin sources:
  `POST /apis/{owner}/Stirling-PDF?version=…&isPrivate=false&oas=3.0.0`, `Authorization`
  header, JSON body from `SwaggerDoc.json`, `--fail-with-body` for error parity. The now
  unused "Install Task" step went with it.
- `writeVersion` timestamp poison fixed: `comment = "${new Date()}"` made the task
  out-of-date every run, rewriting `version.properties` into the source tree and
  invalidating the configuration cache for every graph touching `:common`. Static comment
  now; `generateOpenApiDocs` store→reuse→execute-from-reuse verified after the fix.
- SonarQube plugin 7.5.0.8588 → 7.6.0.18749 (portal-verified to exist).
- Full `task backend:check` green under strict (format + all module tests).

**Quick wins implemented:**

- Rhino 1.9.1 → 1.9.3 (two Criticals; 1.9.3 verified on Maven Central).
- Proprietary veraPDF pin 1.30.2 → 1.30.4, aligning with core (Gradle already resolved
  1.30.4; this makes the pin honest).
- Dead `preflightFormat` excised from `ConvertPDFToPDFA.PdfaProfile` (field, constructor
  parameter, getter had zero callers; `Format.PDF_A1B` constants and the import went too).
  Reflection-based profile tests (`getPart`/`getDisplayName`) unaffected and green.
- Single-flight token fetch: `ApiTokenCache` now uses Caffeine's atomic
  `Cache.get(key, loader)` (checked `IOException` unwrapped from `UncheckedIOException`;
  failures cache nothing). `ExpiringTokenCache.get` uses `ConcurrentHashMap.compute`
  (atomic per key; a throwing fetch leaves any stale entry untouched). Both previously did
  check-then-fetch-then-put, so concurrent first uses stampeded the vendor token endpoint.
- Bound-port plumbing: `SPDFApplication.onHttpStart` publishes the real bound port as the
  `local.server.port` system property (the Spring-era key `ConfigController` reads; the
  desktop's ephemeral-port QR/share URLs previously resolved to `:0`), `ConfigController`
  falls back to that system property when the config lookup misses, and
  `ClusterNodeBootstrap` now injects `quarkus.http.port` instead of `server.port` (the
  former adds nothing when set via `server.port`, and also honours `QUARKUS_HTTP_PORT`-only
  deployments, which the old injection missed entirely).
- `quarkus.scheduler.metrics.enabled=true` (per-job metrics on the Prometheus scrape;
  config key verified present in the 4.0.2 scheduler extension jar).
- Frontend R6: Add Password default key length 128 → 256 (backend `AddPasswordRequest`
  already defaults to 256; 128-bit AES becomes opt-in), including the suggested-automation
  template; the one fallback test expectation updated.

**Verification:** `task backend:check` green under strict CC (final-state rerun);
targeted suites for every touched class green (ConvertPDFToPDFA*, ConfigControllerTest,
SPDFApplicationMoreTest, ClusterNodeBootstrapTest, ExternalApiCaller token tests);
`generateOpenApiDocs` boots the packaged app and writes `SwaggerDoc.json` (3.8 MB) under
strict, store+reuse verified; licenses pass via the per-invocation opt-out and fail under
strict without it (expected, documented above); frontend targeted vitest 54/54 + core
typecheck clean; comment-lint clean.

**Known pre-existing failure (not this round):** `task frontend:check` fails at
`format:check` on `fileActions.ts` and `fileStorage.quota.test.ts` — both clean at HEAD
(verified: untouched by this round, oxfmt wants a 5-line reformat from the Round 8 quota
commit vs current oxfmt rules). Left alone deliberately; belongs with the quota work.

### Fleet #2 verdicts recorded (not yet scheduled)

Adopt (sequenced, mostly Tier 2/3): session/JWT hybrid (reuse the in-repo MCP refresh
pattern); scheduler lock-wrap for ~12 singleton jobs via existing `DistributedLock`
(ShedLock rejected, Quartz only for one dynamic-schedule site); Valkey Streams for job
lifecycle events and multi-node SSE (consumer-group dispatch deferred); strict-CC follow-up
is done above; JMH manual per-module sourceSet (P0 target: multipart CR-jump, with a
CodeSource guard asserting the copied parser classes load from our own classes dir);
Jazzer nightly JVM fuzzing of Stirling wrappers only; k6 load baseline (two workload
models, ABBA on a quiet pinned host); in-JVM PDF visual-regression pilot; oasdiff
committed-baseline gate; jqwik conditional pilot (`:common` first); Helix-Helvetica
search/FTS quality fixes before any engine change; Toxiproxy chaos for the Valkey lock
(S1–S4 scenarios); passkeys as an augment (`quarkus-security-webauthn`); breached-password
screening at the `UserService` choke points before DPoP; SIEM content pack before any
anomaly detector; local RFC 8693-profile delegation JWT replacing `InternalApiClient`
impersonation (engine verifies the signed token instead of trusting `X-User-Id`);
token-exchange and Turnstile (SaaS first); ClamAV opt-in INSTREAM gate; Presidio sidecar
only after in-Java checksum recognizers; PP-DocLayout-M spike for accessibility tagging;
auto-tagging heuristic parity before any ML; axe-core Playwright gate; GlitchTip opt-in;
JFR first, async-profiler on demand, Beyla opt-in sidecar; Sigstore keyless P1; SLSA L2
containers; self-hosted Scalar docs (retire SwaggerHub) once the curl upload bedded in;
exec-joinery: engine bulkhead + circuit breaker via SmallRye FT (no POST retry);
`@ReadOnlyTransactional` on audit reads + export streaming before any replica work.

Reject/defer (recorded so they are not re-litigated): Hibernate Reactive (no H2 driver,
REQUIRED-only transactions); Keycloak embed (Zitadel Tier-2 recipe instead); Bazel;
Kotlin DSL (defer); PF4J; JPMS authoring (drift guard only); iText/MuPDF (AGPL);
PDFBox 4.0 (unreleased — only the dead preflight field above was excised); GraphQL;
ElectricSQL (delta endpoint + invalidation hint instead); shadcn/Radix swap (stay Mantine);
Tauri mobile; Photino/JCEF; Camunda (licensing) / Temporal (defer); LangChain4j in Java
(AI stays in the Python engine); LLM gateway (FallbackModel + configure-only suffices);
Infinispan/Valkey replacement; SOPS+age as default (desktop Linux keyring gap instead);
native PGO (not on Mandrel); framework re-evaluation — stay Quarkus; the real cliff is
the Quarkus LTS window (27 Jan 2027), not the framework choice.

Still open from earlier rounds, unchanged: streaming response family (Tier 2, design
scoped in Round 8), API-key P0-2 hash-at-rest sequence, native-image finish (parse-stage
optional-dependency blocker recorded in Round 8), scheduler explicit `identity=` across
~40 sites (cosmetic churn — metrics flag above is the valuable half; identities are
already unique class+method by construction).

## Round 10: full-history audit, guard tests, native parse unblock (Dec 2026)

Audit of `perf/quarkus-402-modernization` starting from `efe7f143cd` (the pushed
origin tip at inventory time). No feature branch was merged. Each fix is its own
commit; commits were pushed to `origin/perf/quarkus-402-modernization` after the
final gates below.

### Branch inventory

Snapshot taken before any Round 10 work (tab-separated inventory kept in the bench
scratchpad, classified against the then-current `HEAD` and `upstream/main`; symbolic
`origin/HEAD` / `upstream/HEAD` excluded):

| Scope | Total | Ancestor of HEAD | Diverged | New/descendant |
|---|---:|---:|---:|---:|
| Local branches | 541 | 24 | 516 | 1 (`build/docker-slim-max`) |
| Remote refs | 1,235 | 19 | 1,206 | 10 |

`upstream/main` at snapshot was `be83ff25cf`, the merge-base of `HEAD`; `HEAD` was
48 copies ahead / 0 behind. During the audit `upstream/main` advanced by one commit
to `bc6f10b5f0` (#9265 sign-tool redesign) and a `review/pr-7878` local/remote pair
appeared. At final HEAD the branch is 71 ahead / 1 behind that new upstream tip; the
one upstream commit was not merged in Round 10 (audit scope; no feature branches were
merged). The 23 Round 10 commits are the `git log efe7f143cd..HEAD` set immediately
before this documentation commit.

### Per-round verdicts (claims checked against HEAD)

- **Round 1 (multipart patches, JPDFium ephemeral saves, mailer removal, zip buffers,
  bounded metrics): confirmed.** Both patched Quarkus parser classes and the
  `max-chunk-size`/removed-resources config are present; new
  `PatchedMultipartParserTest` covers own-class CodeSource, removed resources,
  64 KB `parseBlocking`, CR-heavy 64 MB streamed splits at every boundary, and
  CR-only header rejection. Original timing numbers are retained below (not re-run).
- **Round 2 (tree-shaking with exclusions, security/PDF/runtime trims): confirmed.**
  Tree-shake mode/exclusions and the lazy/in-process paths are unchanged; the packaged
  jar builds and boots (OpenAPI generation exercises the full boot path). No new
  benchmark regression signal measured in this round.
- **Round 3 (jar experiments, OpenSAML 5.3, Jackson 3, temp-registry/OpenAPI/scheduler
  work): confirmed.** Config/source spot-checks pass; sourcemap exclusions, OpenSAML
  5.3 pin and `tools.jackson` usage remain; no new provable defect found.
- **Round 4 (H2 2.4.240, lazy font/trust probes, SseEmitter race/retention, static
  resolve/ETags): confirmed.** SseEmitter retains the complete-before-subscribe and
  timeout-once guards; its tests are now sleep-free and cover virtual-thread timers.
- **Round 5 (subprocess thread caps, admission alignment, async logging): confirmed.**
  All seven Ghostscript call sites are guarded by snapshot tests for `-dSAFER` and
  `-dNumRenderingThreads`; `ProcessExecutor` rejects `-dNOSAFER`/`-dDELAYSAFER`.
- **Round 6 (audit filter removal, lazy trust/probes, routing caches): confirmed.**
  Bound-port plumbing is guarded by a resolution matrix and the
  `local.server.port` publication assertion in `SPDFApplicationMoreTest`.
- **Round 7 (configuration cache): confirmed.** Strict mode (`problems=fail`) is
  active; `stageJpdfiumNatives` store/reuse/execute-after-delete, jpdfium license jar
  store/reuse, and `generateOpenApiDocs` store→reuse all pass; `help --warning-mode
  all` reports zero Gradle 10 deprecations. License tasks keep the documented
  per-invocation cache opt-out.
- **Round 8 (API-key 403, quota governance, JobQueue, VeraPDF spool, upstream sync):
  confirmed, one bug fixed.** API-key principals now have explicit 403 tests in both
  `:proprietary` and `:saas`; JobQueue fairness/slot-wait tests pass; the VeraPDF
  spool had a real leak when the spool copy threw and is fixed with a failure test;
  the frontend format drift was the only pre-existing `format:check` failure and was
  fixed in its own style commit.
- **Round 9 (strict CC, scheduler metrics, 256-bit Add Password default, token
  single-flight, bound ports, quick wins): confirmed with one correction.**
  `ExpiringTokenCache`'s `ConcurrentHashMap.compute` implementation still held a CHM
  bin lock during the blocking fetch; Round 10 replaces it with per-key
  `CompletableFuture` coordination and the colliding-key test fails with a timeout
  when reverted to `compute`. The Add Password frontend test that clicked the
  already-selected 256-bit option was stale after the default change and is fixed.

### Fixes and guard tests landed in Round 10

Reliability/concurrency fixes:

- `904e7a901d` VeraPDF spool temp file is deleted when the streamed copy fails;
  `VeraPDFServiceXmpLimitTest` covers mid-copy failure and corrupt-doc residue.
- `d26589b0bb` Thumbnail/PDF cache eviction handles timestamp ties and PDF cache
  accounting cannot loop; new cache-accounting and `useTrackThumbnails` tests.
- `3429d3453a` `ExpiringTokenCache` single-flight moved to per-key futures outside
  map bin locks; stamped/failed/stale/revert checks pass (revert log:
  colliding-key test fails with `TimeoutException`).
- `e352df1eeb` `ClusterNodeBootstrap` serialises stop with in-flight heartbeat
  registration; race test covers ordering and absence of race; removing the sync
  mutation makes it red.
- `eade0df9c0` Database import temp file cleanup in `DatabaseController`/
  `DatabaseService` on success and failure; cleanup test passes.
- `255c526599` `ConfigInitializer` deletes settings temp copies when config merge
  throws; malformed-settings restart test covers residue; mutation makes it red.
- `588808b1fc` Packaged jar no longer fails startup when `STIRLING_FLAVOR` is defined
  as an empty env var (`ActivePersistenceUnit` now injects `Optional<String>` and
  treats empty as unset; reproduced `SRCFG00040` failure before the fix and clean
  boot after).
- `bb5bb14826` Frontend format drift fixed (`fileActions.ts`,
  `fileStorage.quota.test.ts`); `b76dfd3637` oxlint assertion removed;
  `89363ea9b9` stale 128/256 Add Password settings click fixed.

Guard-test gaps filled (each added test was watched red against a mutation or a
reverted code path before restoring):

- `db2d949a58` patched multipart parser + 64 KB blocking reads + removed-resources
  config (`MultipartParser` buffer 64K→1K mutation red).
- `c54c04486c` fair FIFO JobQueue permits and bounded slot waits on queued/async/sync
  paths (fairness mutation red).
- `4c4290451a` `ApiTokenCache` single-flight/401 retry and `ExpiringTokenCache`
  single-flight/expired/stale-entry IOException (revert mutations red).
- `e344a41db2` bound-port matrix and `SPDFApplication` `local.server.port` publish
  (fallback-removal mutation red).
- `6ca9ea6fbd` Ghostscript `-dSAFER`/thread-cap snapshot across all seven call sites
  plus NOSAFER/DELAYSAFER rejection (removing PDF/X `-dSAFER` red).
- `0e409a93ed` sleep-free SseEmitter complete-before-subscribe, complete-once timeout
  and virtual-thread timer (dropping `!done` mutation red).
- `c469603d18` scheduler metrics config and unique `@Scheduled` identities in
  `:stirling-pdf` with `:saas` architecture test; ArchUnit test dependency added only
  to `:stirling-pdf` tests.
- `1b57ae38c6` API-key principals get 403 on legacy reveal/rotate and management
  service in both flavors (`PrincipalPolicy` mutation red).
- `7f01b0a9f5` IndexedDB quota estimate fallback, reclamation never evicts live
  leaves, single retry/alert, storage-stat origin math; Add Password 256 default
  end-to-end and 128 opt-in; suggested automation secure key length (accounting
  mutation red).
- `c4da249942` Add Password default 256 and explicit 128-bit opt-in through
  `PasswordController`, read back via PDFBox encryption length.
- `ac5f90fdeb` remaining test imports migrated from `com.fasterxml.jackson` to
  `tools.jackson` (all test databind/core imports now Jackson 3; annotation package
  stays `com.fasterxml.jackson.annotation`).
- `b3e135d587` Optional native classpath presence tests for simple-java-mail S/MIME,
  zstd-jni, saml-client XML parser, veraPDF WCAG and javax.el classes
  (`OptionalDependencyPresenceTest` and `SamlClientCompatibilityTest`).

### Reliability, modern-Java and security audit outcome

- Reviewed and left unchanged deliberately: `ValkeyDistributedLock` synchronises
  `release`/`renew` per handle only (serialises one handle's state transitions; no
  global/static lock across handles), `ValkeyTemplate.shared()` holds its monitor
  only while opening the first connection and does not cache failed opens,
  `ExternalApiCaller` retries 401 exactly once (existing tests), the remaining
  8 KB copy loops are bounded streaming copies, `AdminSettingsController.argsFile` is
  intentionally consumed/deleted by `RestartHelper`, and `fileStorage.createBlobUrl`
  has no in-repo callers (caller owns the returned object URL).
- **Tier-2 streaming re-scope (deferred, not partially implemented):** the three
  buffers (`OfficeToPdfService.convertHtml` output, `AttachmentService` ZIP `BAOS`,
  `PdfSigningServiceImpl` input/output) sit behind controller `byte[]`/`Resource`
  boundaries. Threading temp-file/`Resource` returns touches three convert
  controllers, the cert-sign session flow and the frontend download/blob lifecycle;
  a partial slice would add temp-file lifecycle risk and API churn without removing
  the heap copy for existing callers. Do as one deliberate API pass with abort/cleanup
  tests; API-key P0-2 (hash-at-rest + reveal retirement), webhook outbox/retry, and
  native desktop task wiring remain deferred as scoped in Rounds 8–9.
- **Modern Java/config:** 73 `@ConfigProperty` sites remain (mostly compatibility
  config holders); Spring-named config keys are intentional compatibility aliases;
  no JDK preview features or `--enable-preview` flags are used; `Arc.container()` is
  used at ~20 sites (test harness/lifecycle/static bridge seams); BouncyCastle stays
  tree-shake-excluded; 52 `@Scheduled` sites are covered by the unique class+method
  identity guard; explicit `identity=` churn remains cosmetic follow-up.
- **Security:** API-key P0-1 403 guards are covered in both flavors; `SecretMasker`
  sensitive-key patterns cover camelCase/snake_case tokens, keys and passwords and
  audit DTO streaming; `CustomAuditEventRepositoryTest` proves the SIEM stream gets
  masked data and hashed JWT principals. The legacy plaintext `users.apiKey` surface
  (`UserController` reveal/rotate, `UserService.generateApiKey`/`getApiKeyForUser`,
  `UserRepository.findByApiKey`) is unchanged and still requires the P0-2 API/frontend
  pass; no new provable fail-open path found in the reviewed targets.

### Native image status (builds 56–61)

All parse-stage blockers recorded in builds 44–55 are cleared; the build now passes
analysis and fails in Mandrel 25.0.5.1's universe builder:

| Build | Outcome | Action / evidence |
|---|---|---|
| 56 | Parse failed: `ZstdBinding.compressBound` `linkToNative` unexpected input | zstd-jni 1.5.7-29 (MR-22 FFM binding) → pin 1.5.7-4, the JNI version commons-compress 1.28.0 expects |
| 57 | Analysis reached Random-in-image-heap (`MiscUtil.randomCid10`) | run-time-init `org.simplejavamail.internal.util.MiscUtil` |
| 58 | Parse failed: unresolved `software.amazon.awssdk.crt.checksums.CRC64NVME` | add `software.amazon.awssdk.crt:aws-crt:0.48.5` runtimeOnly (23.5 MB, Apache 2.0) |
| 59 | Analysis completed: 80,363 types / 118,591 fields / 391,736 methods; 20,895 reflection types; 315 JNI types | Graal `UniverseBuilder` NPE (`DynamicHub.getHostedJavaClass` - `hub` null) with `software.amazon.awssdk.crt` runtime-init |
| 60 | Same `UniverseBuilder` NPE | removing the crt runtime-init token does not change it |
| 61 | Current HEAD after license/flavor fixes: same analysis-complete then `UniverseBuilder` NPE (1m40s, load ~14) | parse fixes validated; link still blocked by Mandrel/Graal universe-builder bug |

The parse fixes also exclude the duplicate `commons-logging` 1.4.0 jar (Quarkus's
`commons-logging-jboss-logging` `LogFactory` is the replacement), add
`org.simplejavamail:smime-module`, `org.verapdf:wcag-validation` (with its leaked
JaCoCo plugin excluded), `net.shibboleth.utilities:java-support`, and replace
CDDL+GPL `javax.el-api` with Apache-2.0 Tomcat 9 `tomcat-embed-el`. `checkLicense`
is green. No native binary linked yet; next step is isolating the universe-builder NPE
(aws-crt JNI feature vs Graal bug) and then desktop-task wiring + linux-arm64 container
smoke with H2 URL persistence.

### Verification gates (final HEAD)

- `./gradlew spotlessCheck test --rerun-tasks --no-build-cache` (task
  `backend:check` equivalent): **BUILD SUCCESSFUL**, 66 tasks executed, 1m36s,
  configuration cache stored, host load ~21.6; all module coverage targets pass;
  skipped-by-design integration tests: `SftpNetworkSourceIntegrationTest#refusesAChangedHostKey`
  and `PdfUaSampleDumpTest`.
- `task frontend:check`: **success** — typecheck, lint (0 warnings), format:check
  (5,459 files), vitest 1,053 files / 10,685 tests, test run 59.3s, host load 25.6.
- `./gradlew checkLicense generateLicenseReport --no-parallel --no-configuration-cache`:
  **BUILD SUCCESSFUL** after the `tomcat-embed-el` swap.
- `./gradlew help --warning-mode all --no-configuration-cache`: zero Gradle 10
  deprecation warnings.
- Strict configuration cache: `stageJpdfiumNatives` store → delete
  `app/common/build/jpdfium-natives` → reuse executed and re-staged 22 libs with
  checksums matching the jar manifest; `jpdfiumLicensesJar-linux-arm64`
  store/reuse-with-delete executed and recreated the 189,339 B jar;
  `generateOpenApiDocs` store→reuse wrote 3,764,163 B `SwaggerDoc.json`.
- Packaged jar: `app/core/build/libs/stirling-pdf-3.6.1.jar` is **225,527,625
  bytes** (215.1 MiB; baseline 234,180,444 B in the round-1 table; includes the
  23.5 MB `aws-crt` runtime jar). Boot smoke logs `Stirling-PDF running on port:` in
  3.435s plain and 3.224s with `STIRLING_FLAVOR=` empty. Follow-up warning cleanup:
  the reserved `management` document name was renamed to `management-api` with the
  public `/v1/api-docs/management` JSON URL preserved through an
  `OpenApiJsonDefault` alias (guarded by `OpenApiJsonDefaultTest`; all four JSON
  groups and YAML fall-through verified), and the no-op Hibernate overrides were
  removed from `application-security.properties` (Quarkus defaults keep entity L2
  caching on and statistics off). Remaining boot warnings are only the pre-existing
  `@Valid` container deprecation warnings and the X-Forwarded proxy warning; no
  startup error, no unrecognized config property or unsupported Hibernate property
  warning.
- `comment-lint:branch BASE=upstream/main`: clean (2,144 files in scope);
  codespell on all changed files with the project ignore list: clean.
- Native build 61: failed at the Graal universe-builder NPE above (not part of the
  backend gate; no native binary produced).

### Benchmarks (method and status)

The canonical timing table from Round 1 is retained; **Round 10 did not re-run
timing benchmarks** because the original harness is not retained in the repo and
host load was 20–36 during the gates. Method for the table: macOS 18 cores, login
off (`security.enableLogin=false`), `-Xmx2g`, random-noise image PDFs 267 KB / 4.9 MB
/ 47 MB, server CPU from `ps` time deltas including warmup requests, alternating
ABBA runs; treat absolute wall time as noisy.

| Variant (Round 1 method) | reject 47 MB (400) | rotate 4.7 MB @8c | rotate 4.7 MB @32c | rotate 267 KB @32c |
|---|---:|---:|---:|---:|
| 4.0.1 + CR-jump parser | 837 ms | 166 ms | 320 ms | 23 ms |
| 4.0.2 + CR-jump parser | 773 ms | 140 ms | 286 ms | 30 ms |
| 4.0.2 + both upload patches | **115 ms** | **62 ms** | **74 ms** | **6.5 ms** |
| 4.0.2 + upload-handler patch only (no max-chunk) | 335 ms | 94 ms | 186 ms | 20 ms |

Round 10 artifact measurements: jar 225,527,590 B (vs 234,180,444 B baseline),
cold boot 3.435 s / 3.224 s in the two smoke runs, OpenAPI doc 3,764,163 B; no
single-run wall-clock performance claim is made.

## Round 11: fleet-3 unexplored-area research and first implementation batch (Dec 2026)

A third 100-agent research fleet covered areas Rounds 1–10 had not examined (PDF
cryptography/signing/redaction/forms/metadata, Quarkus extension/CDI/config/test
architecture, Spring-shim retirement, auth/session/MFA/OIDC/SAML/SCIM, key management,
SSRF/subprocess/archive safety, React/PDF.js/IndexedDB/Tauri/PWA, Gradle/CI/container/
release/SBOM, static analysis, mutation/fuzzing, JobQueue/locks/caching, HTTP clients,
workflow/MCP/storage/email/serialization, architecture governance), comparing Keycloak,
Quarkus, Spring/Hibernate, PDFBox/Tika/FOP/iText/veraPDF, Micronaut, Gotenberg/
JODConverter, Paperless-ngx, OpenSearch, Standard Webhooks, Cerbos/OPA and others.
Each report is an evidence file under the bench scratchpad (`fleet3/area-01.md` …
`area-100.md`, indexed by `SYNTHESIS_INDEX.md`); this section records only what was
implemented here. Everything else remains a scoped backlog, not scheduled work.

Implemented in this batch, each with its own commit and targeted tests:

- **Metrics allowlist** (areas 32/84): `MetricsConfig` no longer denies every meter
  except `http.requests`/`stirling.mcp.*`; cluster, scheduler and JVM families are
  allowed again (scheduler metrics were enabled in Round 9 but invisible on the
  scrape), unknown meters still denied. `MetricsConfigTest` asserts registration.
- **Settings fail-closed** (18): malformed/unreadable `settings.yml` now fails startup
  instead of returning an empty config source that silently drops every setting
  (a missing file still yields an empty source, as covered by existing tests).
- **ZIP budgets everywhere** (14/48/98): one shared `ZipBombGuard.Budget` now bounds
  `ZipExtractionUtils` recursion, Markdown-ZIP extraction and CSV entry reads;
  `readAllBytes` on untrusted entries is gone from those paths.
- **Mail trust default** (97, partial): `mail.smtp.ssl.trust="*"` is no longer the
  default; the JVM truststore applies unless an operator explicitly lists a host.
  STARTTLS-required defaults and `/send-email` hardening are not in this batch.
- **TOTP replay handling** (42, partial): MFA writes are transactional, malformed
  stored replay steps fail closed, and login-path MFA writes no longer trigger a
  full H2 `SCRIPT` export. Secret-at-rest encryption and recovery codes remain.
- **Bounded XMP fallback** (08, partial): the PDF-info endpoint no longer reads an
  unbounded raw XMP packet on parse failure; oversized packets are omitted.
- **Compress qpdf dedupe** (13, partial): when qpdf compression already ran with
  normalize/linearize flags, the second qpdf finishing rewrite is skipped.
- **Static Vary/compression** (29, partial): precompressed handlers always emit
  `Vary: Accept-Encoding` (including identity/304/416), and `problem+json`/CSV/XML/
  JavaScript join the compression media types. Range/If-Range centralization and
  ProblemDetail multipart mapping remain.
- **Database import integrity** (26, partial): H2 `RUNSCRIPT` failures now propagate
  instead of being logged and reported as a successful import. Quiescing,
  PostgreSQL backup semantics and cluster+H2 rejection remain.
- **PDFBox preflight removal** (03, partial): the unused `pdfbox:preflight`
  dependencies (no production imports; veraPDF owns validation) and their trivial
  test are gone. PDF/A-4 and the unified veraPDF service remain.
- **Tibetan locale reachable** (61, partial): canonical `bo-CN` replaces the
  unreachable `zh-BO` registration (legacy inputs still map to `bo-CN`, orphaned
  folder removed); locale-folder reachability is now test-enforced.
- **CI secret range scan** (51/85, partial): `pre_commit.yml` installs the pinned
  gitleaks binary and scans the actual PR/merge-group commit range, closing the
  staged-only no-op on clean checkouts. CodeQL/Trivy/SBOM remain.

**Verification:** targeted suites pass for every touched class (`MetricsConfigTest`,
`ApplicationPropertiesDynamicYamlPropertySourceTest`, `ZipExtractionUtilsTest`,
`ExtractCSVControllerMoreTest`, `ConvertMarkdownToPdf*Test`, `MailConfigTest`,
`MfaServiceTest`, `AuthControllerMfaTest`, `GetInfoOnPDFMoreTest`,
`CompressControllerMoreTest`, `WebMvcConfigTest`, `DatabaseServiceMoreTest`,
`ConvertPDFToPDFATest`; frontend `languages`/`translation*`/`missingTranslations`
222 tests + core `tsc` clean). A full `spotlessCheck test --rerun-tasks` rerun was
attempted and aborted by host `No space left on device` from concurrent sessions
(data volume at 99%); it is not claimed green here. Gitleaks 8.30.0 range scan
verified locally (`HEAD~1..HEAD`, no leaks).

**Deferred fleet-3 backlog (not implemented):** post-redaction verifier and residue
cleanup (06), session/JWT revocation and shared login throttle (40), RFC 3161 token
verification and PAdES/DSS/LTV (02), cluster-coherent Hibernate L2 policy (24),
connect-time SSRF resolver (47/91), Tauri CSP/capability narrowing (63/68), Quarkus
extension bean pruning and `@QuarkusTest` layer (16/19), `@PreAuthorize` →
`@PermissionsAllowed` migration (36), CDI holder collapse (17), JPDFium worker
isolation (05), PDF/A-4/unified veraPDF (03), OCR language/sandbox service (04),
AcroForm XFA/Unicode appearances (07), SBOM/dependency verification/reproducibility
(50/77/78), Error Prone/NullAway/SpotBugs and PIT/Jazzer (81/82), durable JobQueue/
outbox and fencing tokens (86/87/92), and the frontend worker/IndexedDB/bundle items
(56–70). None were re-litigated where Rounds 1–10 had already decided them.
