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

## Tree-shaking experiment (measured, NOT enabled by default)

`quarkus.package.jar.tree-shake.mode=classes` on the uber-jar:
235,144,191 → 193,754,510 bytes compressed (−42 MB, −18%), files
119,775 → 95,228. Boot/rotate/bench on the shaken jar were fine and smoke
passed (health, all OpenAPI groups, merge→200/2 pages, split→200, rotate,
rejected upload). **Not enabled**: reflection-heavy paths (SAML login, POI
Office conversion, Batik SVG, veraPDF) were not exercised, full API suites
not run. To enable later: add the safe-first
`quarkus.package.jar.tree-shake.excluded-artifacts` list (BouncyCastle ×3,
POI/XMLBeans, Batik bridge/transcoder, OpenSAML ×4 + Santuario, SnakeYAML —
see research notes) and run the behave/playwright suites against the shaken
jar first. Boot-time effect could not be measured (host saturated by other
workloads during the session).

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
bound, zip buffering. Next by expected value (not yet done):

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
