# Layout-preserving PDF translation validation

The translator lives in `app/core/src/main/java/stirling/software/SPDF/service/translate/` and the
endpoint is `POST /api/v1/misc/translate-pdf` (multipart: `fileInput` plus optional
`sourceLanguage`, `targetLanguage`, `outputMode`, `pageRanges`, `preserveFormulas`).

## How it works

`PdfTranslationService.translate(byte[], TranslateOptions)` tries the PDFium object-model engine
first and falls back to the PDFBox rewrite path for documents it declines or fails on.

1. `PdfiumLayoutTranslator` reads PDFium page objects, groups text objects into lines, columns and
   paragraphs (preserving original baselines, line spacing, colour, alignment and matrix scale),
   and skips formula/code/protected-font/non-linguistic lines. It wraps translated text into the
   original line slots, uses bundled Liberation/Noto subset fonts (style-matched to the source
   face), and only regenerates edited pages. It hands the document back to the PDFBox path when a
   page contains text inside a Form XObject, hundreds of inline-image objects, a text character
   PDFium cannot map to Unicode, a target script that needs complex shaping, or any PDFium native
   error. Documents with no translated paragraphs are returned byte-for-byte unchanged.
2. The PDFBox fallback (`PdfLayoutExtractor` → `PageLayoutAnalyzer` → `PdfTypesetter` →
   `PdfContentRewriter`) records show operators and glyph geometry, groups lines and paragraphs,
   removes only owned show operators, and typesets with style-matched Times/Helvetica/Courier or
   bundled Liberation/Noto subsets while preserving the original baselines and line spacing.
   Relative `TJ`/`Td` advances after removed operators are kept intact.
3. `PdfTranslationService` de-duplicates text and batches it through `LlmTranslationClient` (JDK
   `HttpClient` speaking the OpenAI-compatible or Anthropic wire format; no client dependency),
   and retries missing segments. Provider/model/key/base URL come from `translation.*` or inherit
   `aiEngine.models.*`.
4. `compare_solutions.py` rasterizes before/after pages with PyMuPDF and compares changed-pixel
   fraction, SSIM, ink ratio, changes outside the original text mask and token/character recall
   across methods. Oversized pages (>20M pt² or tiling patterns with sub-0.05pt steps that make
   MuPDF render indefinitely) are skipped in reports.

## Corpus validation harness

`app/core/src/test/java/stirling/software/SPDF/service/translate/CorpusValidationMain.java` runs
the real pipeline over a newline-delimited PDF list with a deterministic marker translator
(`«T» ` prefix, `译 ` for CJK targets), rasterizes selected pages before and after with PDFBox
(falling back to JPDFium for shading/JBIG2 cases), extracts translated text and compares pixels.

```bash
# One-time test classpath (used by the commands below)
cat > /tmp/spdf-cp.gradle <<'EOF'
allprojects { plugins.withId('java') { tasks.register('printTestClasspath') { doLast {
  println 'CLASSPATH_START'; println sourceSets.test.runtimeClasspath.asPath; println 'CLASSPATH_END'
}}}}
EOF
export JAVA_HOME=/Users/brios/Library/Java/JavaVirtualMachines/temurin-25.0.5.1/Contents/Home
./gradlew :stirling-pdf:compileTestJava -q
./gradlew -I /tmp/spdf-cp.gradle :stirling-pdf:printTestClasspath -q \
  | awk '/CLASSPATH_START/{f=1;next}/CLASSPATH_END/{f=0}f' > /tmp/spdf-test.cp

# Run the 10k corpus (max 3 pages per PDF, 72 DPI raster pairs, CPU workers = 12)
java --enable-native-access=ALL-UNNAMED -Xmx8g -cp "$(cat /tmp/spdf-test.cp)" \
  stirling.software.SPDF.service.translate.CorpusValidationMain \
  --list tools/translate-validation/corpus10k.list \
  --out /tmp/translate-validation/results10k.jsonl \
  --images /tmp/translate-validation/images --image-every 20 \
  --workers 12 --max-pages 3 --dpi 72 --timeout 120
```

`corpus10k.list` selected 10,000 PDFs from:

- all 250 `JPDFium-corpus-extra/safedocs` + 23 `public-corpora/killerpdf-standards/safedocs`
- stratified deterministic samples of `killerpdf-regression` (2,600), `verapdf` (900),
  `pdfjs` (900), `pdfium` (700), `killerpdf-standards` (450), `stirling-pdf` (350),
  `ghent` (98) and small `pdf20examples`/`pdf-issues`/`killerpdf-fuzz` (10)
- remaining `jpdfium-corpus/next10k` sample (3,719)

Files over 50 MB and macOS `._*` resource forks were excluded; all PDFs are under 50 MB.

## Independent CV / OCR and AI checks

```bash
python3 tools/translate-validation/cv_verify.py \
  --results /tmp/translate-validation/results10k.jsonl \
  --images /tmp/translate-validation/images \
  --out /tmp/translate-validation/cv_report.json --ocr-sample 120

# Requires local Ollama (defaults: qwen2.5vl:3b for page images, qwen2.5:0.5b for OCR text)
python3 tools/translate-validation/ai_verify.py \
  --results /tmp/translate-validation/results10k.jsonl \
  --images /tmp/translate-validation/images \
  --out /tmp/translate-validation/ai_report.json
```

`cv_verify.py` recomputes pixel diffs, SSIM, connected-component checks and ink ratios on the
saved before/after PNG pairs, and runs Tesseract OCR on a stratified sample to verify page text
is still legible and matches the original tokens (the marker translator preserves the words).
`ai_verify.py` asks a local vision model to inspect side-by-side before/after page renders and a
local text model to review OCR pairs, both looking for layout damage, missing graphics, blank
pages or garbled text. No document leaves the machine.

The earlier 1,000-file stratified subset numbers below come from `corpus10k.list` (`pdfs[0::10]`,
first 3 pages, marker translator), before the later KillerPDF + SafeDocs 10,000-PDF comparison run.


## Multi-method comparison

`compare_solutions.py` takes one or more method directories containing `pdfs/<index>.pdf`
(numbered by the list index) and reports aggregate metrics plus per-document outliers:

```bash
python -m pip install --user pymupdf numpy pillow scikit-image  # or use an existing venv
python tools/translate-validation/compare_solutions.py \
  --list tools/translate-validation/corpus10k.list \
  --method pdfbox=/tmp/out/pdfbox \
  --method pdfium=/tmp/out/jpdfium \
  --method pdf2zh=/tmp/out/pdf2zh \
  --out /tmp/compare.jsonl --workers 12
```

On the 1,000-file stratified subset (`pdfs[0::10]` of the 10k list, first 3 pages, marker
translator), the production path (PDFium-first with PDFBox fallback) produced 980 readable
outputs, matching PDFBox, and improved mean SSIM from 0.892 to 0.912, mean changed-pixel fraction
from 5.13% to 4.50%, outside-text-mask change from 0.065% to 0.044%, token recall from 0.969 to
0.978 and character recall from 0.9966 to 0.9974; it was closer to the source on 559 documents
versus 421 for PDFBox. Median per-document time was 5 ms (p95 78 ms), about 22 s for the whole
1,000-document single-process run. The WASM text-editor comparison is not directly comparable on
the marker benchmark because its partial-edit path only inserts the marker prefix and leaves the
rest of each paragraph untouched.

## PDFium text-editing findings

The existing frontend text editor (`pdfTextEditor`) and native JPDFium both sit on PDFium. Two
PDFium behaviours drove the design above:

- Regenerating a page rewrites every inline image as its own XObject. On `PDFBOX-2187-1.pdf`
  (641 KB, ~24k inline images) the frontend WASM editor produced 7.8 MB in 189 s and native
  JPDFium 7.2 MB in 55 s; on `000_000344.pdf` (2.6 MB, ~31k inline images) they took 305 s/9.5 MB
  and 110 s/8.8 MB. The PDFium path therefore rejects pages with more than 400 image objects and
  lets PDFBox keep those streams intact (~0.5-1 s and near-identical output size).
- `FPDFPageObj_NewTextObj` base-14 emits create a separate font object per emitted run: one
  document with 8,837 edited runs produced 8,818 Helvetica font objects and 5 MB from a 1 MB
  input. The native writer instead loads one pre-subset TrueType programme per family/style
  (`FontLib.subset` + `FPDFText_SetText` on `FPDFPageObj_CreateTextObj`), keeping normal outputs
  around 46-70 KB.
- Raw `FPDFText_SetText` on the source text object corrupts fonts with custom/subset encodings
  (spaces became `„` on the LaTeX sample). `FPDFText_HasUnicodeMapError` catches documents whose
  PDFium Unicode mapping is incomplete (e.g. veraPDF CMap tests) and falls back to PDFBox instead
  of translating mojibake.
- The marker benchmark overstates the frontend editor's fidelity because its diff-based partial
  edit only inserts `«T» ` before unchanged text. With a full ROT13-style rewrite the sample
  fidelity falls to the same range as the native engine.
