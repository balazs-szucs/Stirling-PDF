#!/usr/bin/env python3
"""Independent CV/OCR verification of the layout-preserving PDF translation corpus run.

Reads the JSONL emitted by CorpusValidationMain, independently recomputes raster metrics on
the sampled before/after PNG pairs with OpenCV/NumPy, runs Tesseract OCR on a stratified sample
to confirm the translated page still has legible text in the same approximate regions, and writes
a machine-readable report.
"""

from __future__ import annotations

import argparse
import base64
import concurrent.futures
import json
import math
import random
import re
import statistics
import subprocess
import sys
from collections import Counter, defaultdict
from pathlib import Path

import cv2
import numpy as np


def load_jsonl(path: Path) -> list[dict]:
    rows = []
    with path.open(encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if line:
                rows.append(json.loads(line))
    return rows


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, int(round((len(ordered) - 1) * p))))
    return float(ordered[index])


def stats(values: list[float]) -> dict:
    if not values:
        return {"count": 0}
    return {
        "count": len(values),
        "mean": round(statistics.fmean(values), 4),
        "median": round(statistics.median(values), 4),
        "p95": round(percentile(values, 0.95), 4),
        "p99": round(percentile(values, 0.99), 4),
        "max": round(max(values), 4),
    }


def corpus_of(path: str) -> str:
    for name in [
        "safedocs",
        "next10k",
        "killerpdf-regression",
        "killerpdf-standards",
        "verapdf",
        "pdfjs",
        "pdfium",
        "stirling-pdf",
        "ghent",
    ]:
        if f"/{name}/" in path or f"/{name}" == path:
            return name
    return "other"


def summarize_rows(rows: list[dict]) -> dict:
    status = Counter(row.get("status", "missing") for row in rows)
    errors = Counter(
        row.get("errorCategory", "unknown")
        for row in rows
        if row.get("status") == "failed"
    )
    corpus_counts = Counter(corpus_of(row.get("path", "")) for row in rows)
    corpus_translated = Counter()
    for row in rows:
        if row.get("pagesTranslated", 0) > 0:
            corpus_translated[corpus_of(row.get("path", ""))] += 1
    pages_selected = sum(row.get("pagesSelected", 0) for row in rows)
    pages_rasterized = sum(len(row.get("pages", [])) for row in rows)
    pages_translated = sum(row.get("pagesTranslated", 0) for row in rows)
    blocks_translated = sum(row.get("blocksTranslated", 0) for row in rows)
    blocks_skipped = sum(row.get("blocksSkipped", 0) for row in rows)
    translate_ms = [row["translateMs"] for row in rows if "translateMs" in row]
    layout_ms = [row["layoutMs"] for row in rows if "layoutMs" in row]
    model_ms = [row["modelMs"] for row in rows if "modelMs" in row]
    typeset_ms = [row["typesetMs"] for row in rows if "typesetMs" in row]
    render_ms = [row["renderMs"] for row in rows if "renderMs" in row]
    size_ratio = [
        row["sizeRatio"] for row in rows if row.get("sizeRatio") is not None
    ]
    size_delta = [
        row.get("outputBytes", 0) - row.get("inputBytes", 0)
        for row in rows
        if row.get("outputBytes") is not None and row.get("inputBytes") is not None
    ]
    changed = [row.get("avgChangedFraction", 0.0) for row in rows if "avgChangedFraction" in row]
    outside = [
        row.get("maxOutsideMaskChangedFraction", 0.0)
        for row in rows
        if "maxOutsideMaskChangedFraction" in row
    ]
    ink_ratio = [
        row.get("avgInkAfter", 0.0) / row.get("avgInkBefore", 1.0)
        for row in rows
        if row.get("avgInkBefore", 0) > 0.0001
    ]
    failures = [
        {
            "path": row.get("path"),
            "category": row.get("errorCategory"),
            "error": row.get("error"),
        }
        for row in rows
        if row.get("status") == "failed"
    ]
    anomalies = [
        {
            "path": row.get("path"),
            "reasons": row.get("anomalyReasons"),
            "outside": row.get("maxOutsideMaskChangedFraction"),
            "markerCount": row.get("markerCount"),
        }
        for row in rows
        if row.get("status") == "anomaly"
    ]
    translated_any = sum(1 for row in rows if row.get("pagesTranslated", 0) > 0)
    return {
        "total_pdfs": len(rows),
        "status": dict(status),
        "error_categories": dict(errors),
        "failures": failures,
        "anomalies": anomalies,
        "corpus_counts": dict(corpus_counts),
        "corpus_with_translation": dict(corpus_translated),
        "pdfs_with_translation": translated_any,
        "pdfs_without_translation": len(rows) - translated_any,
        "pages_selected": pages_selected,
        "pages_rasterized_pairs": pages_rasterized,
        "pages_translated": pages_translated,
        "blocks_translated": blocks_translated,
        "blocks_skipped": blocks_skipped,
        "translate_ms": stats(translate_ms),
        "layout_ms": stats(layout_ms),
        "model_ms": stats(model_ms),
        "typeset_ms": stats(typeset_ms),
        "render_ms": stats(render_ms),
        "size_ratio": stats(size_ratio),
        "size_delta_bytes": stats([float(v) for v in size_delta]),
        "avg_changed_fraction": stats(changed),
        "max_outside_mask_changed_fraction": stats(outside),
        "ink_after_over_before": stats(ink_ratio),
        "largest_output_ratio": sorted(
            (
                (row.get("sizeRatio", 0), row.get("path"), row.get("inputBytes"), row.get("outputBytes"))
                for row in rows
                if row.get("sizeRatio") is not None
            ),
            reverse=True,
        )[:8],
    }


def ssim(gray_a: np.ndarray, gray_b: np.ndarray) -> float:
    a = gray_a.astype(np.float64)
    b = gray_b.astype(np.float64)
    c1 = (0.01 * 255) ** 2
    c2 = (0.03 * 255) ** 2
    mu_a = cv2.GaussianBlur(a, (11, 11), 1.5)
    mu_b = cv2.GaussianBlur(b, (11, 11), 1.5)
    sigma_a = cv2.GaussianBlur(a * a, (11, 11), 1.5) - mu_a * mu_a
    sigma_b = cv2.GaussianBlur(b * b, (11, 11), 1.5) - mu_b * mu_b
    sigma_ab = cv2.GaussianBlur(a * b, (11, 11), 1.5) - mu_a * mu_b
    numerator = (2 * mu_a * mu_b + c1) * (2 * sigma_ab + c2)
    denominator = (mu_a * mu_a + mu_b * mu_b + c1) * (sigma_a + sigma_b + c2)
    return float(np.mean(numerator / denominator))


def pair_metrics(before_path: Path, after_path: Path) -> dict:
    before = cv2.imread(str(before_path), cv2.IMREAD_COLOR)
    after = cv2.imread(str(after_path), cv2.IMREAD_COLOR)
    if before is None or after is None:
        return {"readable": False}
    if before.shape != after.shape:
        return {
            "readable": True,
            "dimensions_equal": False,
            "before_shape": list(before.shape),
            "after_shape": list(after.shape),
        }
    gray_a = cv2.cvtColor(before, cv2.COLOR_BGR2GRAY)
    gray_b = cv2.cvtColor(after, cv2.COLOR_BGR2GRAY)
    diff = cv2.absdiff(before, after).astype(np.int32).sum(axis=2)
    changed = diff > 45
    changed_count = int(changed.sum())
    total = changed.size
    ink_a = int((before.sum(axis=2) < 690).sum())
    ink_b = int((after.sum(axis=2) < 690).sum())
    largest_component_fraction = 0.0
    if changed_count > 0:
        count, labels, stats_cc, _ = cv2.connectedComponentsWithStats(
            changed.astype(np.uint8), connectivity=8
        )
        if count > 1:
            largest_component_fraction = float(
                stats_cc[1:, cv2.CC_STAT_AREA].max() / total
            )
    return {
        "readable": True,
        "dimensions_equal": True,
        "width": before.shape[1],
        "height": before.shape[0],
        "ink_before": round(ink_a / total, 6),
        "ink_after": round(ink_b / total, 6),
        "changed_fraction": round(changed_count / total, 6),
        "changed_pixels": changed_count,
        "largest_changed_component_fraction": round(largest_component_fraction, 6),
        "ssim": round(ssim(gray_a, gray_b), 4),
    }


def run_ocr(png: Path) -> str:
    try:
        result = subprocess.run(
            ["tesseract", str(png), "-", "--psm", "6"],
            capture_output=True,
            text=True,
            timeout=45,
        )
        return result.stdout
    except Exception as exc:  # noqa: BLE001
        return f"__OCR_ERROR__ {exc}"


TOKEN_RE = re.compile(r"[A-Za-zÀ-ÿ0-9]+")


def tokens(text: str) -> set[str]:
    return {match.group(0).lower() for match in TOKEN_RE.finditer(text) if len(match.group(0)) > 1}


def ocr_pair(args: tuple[int, Path, Path]) -> dict:
    index, before_path, after_path = args
    before_text = run_ocr(before_path)
    after_text = run_ocr(after_path)
    before_tokens = tokens(before_text)
    after_tokens = tokens(after_text)
    union = before_tokens | after_tokens
    overlap = len(before_tokens & after_tokens) / len(union) if union else 1.0
    marker_seen = ("T" in after_tokens and "T" not in before_tokens) or "«T»" in after_text
    return {
        "index": index,
        "before_chars": len(before_text.strip()),
        "after_chars": len(after_text.strip()),
        "token_jaccard": round(overlap, 4),
        "marker_seen": marker_seen,
        "before_preview": before_text.strip()[:160],
        "after_preview": after_text.strip()[:160],
    }


def analyze_images(
    images_dir: Path,
    results_by_index: dict[int, dict],
    ocr_sample: int,
    seed: int,
) -> dict:
    pairs = []
    for before_path in sorted(images_dir.glob("*-before.png")):
        index = int(before_path.name.split("-")[0])
        after_path = images_dir / before_path.name.replace("-before.png", "-after.png")
        if after_path.exists():
            pairs.append((index, before_path, after_path))
    if not pairs:
        return {"pairs": 0}
    metrics = []
    flagged = []
    for index, before_path, after_path in pairs:
        result = pair_metrics(before_path, after_path)
        result["index"] = index
        result["path"] = results_by_index.get(index, {}).get("path")
        metrics.append(result)
        if not result.get("dimensions_equal", False):
            flagged.append({"index": index, "reason": "dimensions"})
        elif result.get("ink_before", 0) > 0.002 and result.get("ink_after", 0) == 0:
            flagged.append({"index": index, "reason": "blank_after"})
        elif result.get("largest_changed_component_fraction", 0) > 0.25:
            flagged.append(
                {
                    "index": index,
                    "reason": "large_changed_component",
                    "value": result["largest_changed_component_fraction"],
                }
            )
        elif result.get("changed_fraction", 0) > 0.65:
            flagged.append(
                {
                    "index": index,
                    "reason": "too_much_page_changed",
                    "value": result["changed_fraction"],
                }
            )
        elif result.get("ink_before", 0) > 0.005:
            ratio = result["ink_after"] / max(result["ink_before"], 1e-9)
            if ratio < 0.25 or ratio > 4.0:
                flagged.append(
                    {"index": index, "reason": "ink_ratio", "value": round(ratio, 3)}
                )
    ocr_results = []
    if ocr_sample > 0:
        random.seed(seed)
        safedoc_pairs = [
            item for item in pairs if corpus_of(results_by_index.get(item[0], {}).get("path", "")) == "safedocs"
        ]
        other_pairs = [item for item in pairs if item not in safedoc_pairs]
        chosen = safedoc_pairs[: max(1, ocr_sample // 3)]
        remaining = ocr_sample - len(chosen)
        if remaining > 0 and other_pairs:
            chosen += random.sample(other_pairs, min(remaining, len(other_pairs)))
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            ocr_results = list(pool.map(ocr_pair, chosen))
    ocr_low = [
        item
        for item in ocr_results
        if item["before_chars"] > 25
        and (item["after_chars"] < 10 or item["token_jaccard"] < 0.2)
    ]
    readable = [m for m in metrics if m.get("readable")]
    return {
        "pairs": len(pairs),
        "readable": len(readable),
        "dimensions_equal": sum(1 for m in metrics if m.get("dimensions_equal")),
        "changed_fraction": stats([m.get("changed_fraction", 0) for m in readable]),
        "ssim": stats([m.get("ssim", 0) for m in readable]),
        "ink_before": stats([m.get("ink_before", 0) for m in readable]),
        "ink_after": stats([m.get("ink_after", 0) for m in readable]),
        "flag_count": len(flagged),
        "flagged": flagged[:30],
        "ocr_pairs": len(ocr_results),
        "ocr_token_jaccard": stats(
            [item["token_jaccard"] for item in ocr_results]
        ),
        "ocr_marker_seen": sum(1 for item in ocr_results if item["marker_seen"]),
        "ocr_flagged": ocr_low[:30],
        "ocr_samples": ocr_results[:10],
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--results", required=True, type=Path)
    parser.add_argument("--images", type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--ocr-sample", type=int, default=100)
    parser.add_argument("--seed", type=int, default=7)
    args = parser.parse_args()

    rows = load_jsonl(args.results)
    report = {
        "results_file": str(args.results),
        "summary": summarize_rows(rows),
    }
    if args.images and args.images.exists():
        report["image_cv"] = analyze_images(
            args.images,
            {row.get("index"): row for row in rows},
            args.ocr_sample,
            args.seed,
        )
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(report, indent=2), encoding="utf-8")
    s = report["summary"]
    print("PDFs tested:", s["total_pdfs"])
    print("status:", s["status"])
    print("error categories:", s["error_categories"])
    print(
        "PDFs with translation:",
        s["pdfs_with_translation"],
        "pages translated:",
        s["pages_translated"],
        "blocks translated:",
        s["blocks_translated"],
        "skipped:",
        s["blocks_skipped"],
    )
    print("pages selected:", s["pages_selected"], "raster pairs:", s["pages_rasterized_pairs"])
    print("translate ms:", s["translate_ms"])
    print("layout_ms:", s.get("layout_ms"))
    print("model_ms:", s.get("model_ms"))
    print("typeset_ms:", s.get("typeset_ms"))
    print("render ms:", s["render_ms"])
    print("size ratio:", s["size_ratio"])
    print("outside mask:", s["max_outside_mask_changed_fraction"])
    if "image_cv" in report:
        c = report["image_cv"]
        print(
            "CV pairs:",
            c.get("pairs"),
            "flagged:",
            c.get("flag_count"),
            "OCR pairs:",
            c.get("ocr_pairs"),
            "OCR jaccard:",
            c.get("ocr_token_jaccard"),
            "OCR flagged:",
            len(c.get("ocr_flagged", [])),
        )
        if c.get("flagged"):
            print("CV flagged:", c["flagged"][:5])
        if c.get("ocr_flagged"):
            print("OCR flagged:", c["ocr_flagged"][:5])
    return 0


if __name__ == "__main__":
    sys.exit(main())
