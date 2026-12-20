#!/usr/bin/env python3
"""Pixel-to-pixel comparison of layout-preserving PDF translation approaches.

Reads a corpus list and saved output PDFs for one or more methods, rasterizes
the same pages before and after with PyMuPDF, and records changed-pixel,
SSIM, outside-original-text-box and text-retention metrics. Run with a Python
that has PyMuPDF, NumPy, Pillow and scikit-image (for example the pdf2zh venv).
"""

from __future__ import annotations

import argparse
import collections
import json
import multiprocessing as mp
import math
import os
import re
import signal
import statistics
import sys
from pathlib import Path

import fitz
import numpy as np
from PIL import Image
from skimage.metrics import structural_similarity as ssim

TOKEN_RE = re.compile(r"[\w\u0080-\uffff]+", re.UNICODE)
# Huge poster/plot pages (12608 x 16806 pt) would need hundreds of millions of pixels at 72 dpi.
MAX_RENDER_PIXELS = 2_000_000
DOC_TIMEOUT_SECONDS = 30


def load_list(path: Path) -> list[str]:
    return [
        line.strip()
        for line in path.read_text(encoding="utf-8").splitlines()
        if line.strip() and not line.startswith("#")
    ]


def parse_methods(values: list[str]) -> dict[str, Path]:
    methods: dict[str, Path] = {}
    for value in values:
        name, sep, directory = value.partition("=")
        if not sep or not name or not directory:
            raise SystemExit(f"bad --method {value!r}; expected name=dir")
        methods[name] = Path(directory)
    return methods


def render(page: fitz.Page, scale: float = 1.0) -> np.ndarray:
    matrix = fitz.Matrix(scale, scale)
    pix = page.get_pixmap(matrix=matrix, colorspace=fitz.csRGB, alpha=False)
    arr = np.frombuffer(pix.samples, dtype=np.uint8)
    return arr.reshape(pix.height, pix.width, 3)


def text_mask(page: fitz.Page, width: int, height: int, scale: float = 1.0) -> np.ndarray:
    mask = np.zeros((height, width), dtype=bool)
    rotation = page.rotation % 360
    rotation_matrix = page.rotation_matrix if rotation else None
    try:
        blocks = page.get_text("blocks")
    except Exception:
        return mask
    padding = max(2, int(round(3 * scale)))
    for block in blocks:
        if len(block) < 7 or block[6] != 0:
            continue
        x0, y0, x1, y1 = (float(v) for v in block[:4])
        if rotation_matrix is not None:
            points = [
                fitz.Point(x0, y0) * rotation_matrix,
                fitz.Point(x1, y0) * rotation_matrix,
                fitz.Point(x1, y1) * rotation_matrix,
                fitz.Point(x0, y1) * rotation_matrix,
            ]
            x0 = min(p.x for p in points)
            x1 = max(p.x for p in points)
            y0 = min(p.y for p in points)
            y1 = max(p.y for p in points)
        left = max(0, int(np.floor(x0 * scale)) - padding)
        top = max(0, int(np.floor(y0 * scale)) - padding)
        right = min(width, int(np.ceil(x1 * scale)) + padding)
        bottom = min(height, int(np.ceil(y1 * scale)) + padding)
        if right > left and bottom > top:
            mask[top:bottom, left:right] = True
    return mask


def page_text(page: fitz.Page) -> str:
    try:
        return page.get_text("text")
    except Exception:
        return ""


def compare_page(
    before: np.ndarray,
    after: np.ndarray,
    mask: np.ndarray,
) -> dict:
    if before.shape != after.shape:
        return {"dimensions_equal": False}
    a = before.astype(np.int16)
    b = after.astype(np.int16)
    diff = np.abs(a - b).sum(axis=2) > 45
    total = diff.size
    changed = int(diff.sum())
    outside = diff & ~mask
    outside_count = int(outside.sum())
    inside_mask = int(mask.sum())
    gray_before = before.mean(axis=2).astype(np.uint8)
    gray_after = after.mean(axis=2).astype(np.uint8)
    try:
        ssim_value = float(
            ssim(gray_before, gray_after, data_range=255)
        )
    except Exception:
        ssim_value = None
    ink_before = float((before.sum(axis=2) < 690).mean())
    ink_after = float((after.sum(axis=2) < 690).mean())
    return {
        "dimensions_equal": True,
        "changed_fraction": changed / max(1, total),
        "outside_fraction_of_page": outside_count / max(1, total),
        "inside_fraction_of_mask": (
            int((diff & mask).sum()) / inside_mask if inside_mask else 0.0
        ),
        "ssim": ssim_value,
        "ink_before": ink_before,
        "ink_after": ink_after,
        "ink_ratio": ink_after / ink_before if ink_before > 0 else 1.0,
        "changed_pixels": changed,
        "outside_pixels": outside_count,
    }


def token_recall(original: str, result: str) -> float:
    source = collections.Counter(TOKEN_RE.findall(original.lower()))
    if not source:
        return 1.0
    target = collections.Counter(TOKEN_RE.findall(result.lower()))
    matched = sum(min(count, target[token]) for token, count in source.items())
    return matched / max(1, sum(source.values()))


def char_recall(original: str, result: str) -> float:
    source = collections.Counter(re.sub(r"\s+", "", original.lower()))
    if not source:
        return 1.0
    cleaned = re.sub(r"\s+", "", result.lower()).replace("«t»", "")
    target = collections.Counter(cleaned)
    matched = sum(min(count, target[char]) for char, count in source.items())
    return matched / max(1, sum(source.values()))



def has_pathological_pattern(doc: fitz.Document) -> bool:
    """Detect tiling patterns with near-zero steps that make MuPDF render forever."""
    seen: set[int] = set()
    queue: list[int] = []
    for page_index in range(min(len(doc), 3)):
        try:
            page = doc[page_index]
            kind, value = doc.xref_get_key(page.xref, "Resources")
            if kind == "dict":
                for match in re.finditer(r"/([^\s/<>\[\]()%{}]+)\s+(\d+)\s+0\s+R", value):
                    queue.append(int(match.group(2)))
        except Exception:
            continue
    steps = []
    while queue and len(seen) < 200:
        xref = queue.pop()
        if xref in seen:
            continue
        seen.add(xref)
        try:
            text = doc.xref_object(xref, compressed=False)
        except Exception:
            continue
        if "/PatternType" in text and "1" in text:
            for key in ("XStep", "YStep"):
                kind, value = doc.xref_get_key(xref, key)
                if kind == "int":
                    steps.append(float(value))
                elif kind == "real":
                    steps.append(float(value))
                else:
                    match = re.search(r"/" + key + r"\s+(-?[\d.]+)", text)
                    if match:
                        steps.append(float(match.group(1)))
        for match in re.finditer(r"/(?:Pattern|XObject|Resources|ExtGState|Shading)[^\n]{0,400}?(\d+)\s+0\s+R", text):
            queue.append(int(match.group(1)))
    return any(0 < abs(step) < 0.05 for step in steps)

def process_index(args: tuple) -> list[dict]:
    index, path, max_pages, methods = args
    rows: list[dict] = []
    if re.search(r"(cycle|loop)", Path(path).stem, re.IGNORECASE):
        for method in methods:
            rows.append(
                {
                    "index": index,
                    "path": path,
                    "method": method,
                    "status": "skipped",
                    "errorCategory": "cyclicFixture",
                }
            )
        return rows
    try:
        source_doc = fitz.open(path)
    except Exception as exc:
        for method in methods:
            rows.append(
                {
                    "index": index,
                    "path": path,
                    "method": method,
                    "status": "source_failed",
                    "error": str(exc)[:300],
                }
            )
        return rows
    try:
        skip_reason = None
        try:
            page_count = len(source_doc)
        except Exception:
            page_count = 0
            skip_reason = "unreadable"
        if skip_reason is None and has_pathological_pattern(source_doc):
            skip_reason = "pathologicalPattern"
        if skip_reason is None:
            for page_index in range(min(page_count, max_pages)):
                try:
                    rect = source_doc[page_index].rect
                    if rect.width * rect.height > 20_000_000:
                        skip_reason = "oversizedPage"
                        break
                except Exception:
                    continue
        if skip_reason:
            for method in methods:
                rows.append(
                    {
                        "index": index,
                        "path": path,
                        "method": method,
                        "status": "skipped",
                        "errorCategory": skip_reason,
                    }
                )
            return rows
        pages = list(range(min(page_count, max_pages)))
        if not pages:
            for method in methods:
                rows.append(
                    {
                        "index": index,
                        "path": path,
                        "method": method,
                        "status": "skipped",
                        "errorCategory": "zeroPages",
                    }
                )
            return rows
        before_pages = []
        source_text_parts = []
        page_scales = []
        try:
            for page_index in pages:
                page = source_doc[page_index]
                rect = page.rect
                area = max(1.0, float(rect.width * rect.height))
                scale = min(1.0, math.sqrt(MAX_RENDER_PIXELS / area))
                page_scales.append(scale)
                image = render(page, scale)
                mask = text_mask(page, image.shape[1], image.shape[0], scale)
                before_pages.append((image, mask))
                source_text_parts.append(page_text(page))
        except Exception as exc:
            for method in methods:
                rows.append(
                    {
                        "index": index,
                        "path": path,
                        "method": method,
                        "status": "source_failed",
                        "error": str(exc)[:300],
                    }
                )
            return rows
        source_text = "\n".join(source_text_parts)
    finally:
        source_doc.close()

    for method in methods:
        output_path = Path(methods[method]) / "pdfs" / f"{index}.pdf"
        row: dict = {
            "index": index,
            "path": path,
            "method": method,
            "source_page_count": page_count,
            "pages_selected": len(pages),
        }
        if not output_path.exists():
            row.update({"status": "missing"})
            rows.append(row)
            continue
        try:
            output_doc = fitz.open(output_path)
        except Exception as exc:
            row.update({"status": "failed", "error": str(exc)[:300]})
            rows.append(row)
            continue
        try:
            output_page_count = len(output_doc)
            row["output_page_count"] = output_page_count
            row["page_count_equal"] = output_page_count == page_count
            metrics = []
            result_text_parts = []
            for page_index in pages:
                if page_index >= output_page_count:
                    metrics.append({"dimensions_equal": False, "missing": True})
                    continue
                page = output_doc[page_index]
                after = render(page, page_scales[page_index])
                before, mask = before_pages[page_index]
                metrics.append(compare_page(before, after, mask))
                result_text_parts.append(page_text(page))
            row["pages"] = metrics
            valid = [m for m in metrics if m.get("dimensions_equal")]
            row["status"] = (
                "ok"
                if row["page_count_equal"]
                and len(valid) == len(pages)
                else "failed"
            )
            if row["status"] == "failed":
                row["errorCategory"] = "pageMismatch"
            if valid:
                row["changed_fraction"] = float(
                    np.mean([m["changed_fraction"] for m in valid])
                )
                row["outside_fraction_of_page"] = float(
                    np.mean([m["outside_fraction_of_page"] for m in valid])
                )
                row["inside_fraction_of_mask"] = float(
                    np.mean([m["inside_fraction_of_mask"] for m in valid])
                )
                ssims = [m["ssim"] for m in valid if m["ssim"] is not None]
                row["ssim"] = float(np.mean(ssims)) if ssims else None
                row["ink_ratio"] = float(
                    np.mean([m["ink_ratio"] for m in valid])
                )
            result_text = "\n".join(result_text_parts)
            row["token_recall"] = token_recall(source_text, result_text)
            row["char_recall"] = char_recall(source_text, result_text)
            row["marker_count"] = result_text.count("«T»")
            source_chars = len(re.sub(r"\s+", "", source_text))
            row["source_chars"] = source_chars
            row["markers_per_1k_chars"] = (
                1000.0 * row["marker_count"] / max(1, source_chars)
            )
            row["result_chars"] = len(re.sub(r"\s+", "", result_text))
            row["output_bytes"] = output_path.stat().st_size
        except Exception as exc:
            row.update({"status": "failed", "error": str(exc)[:300]})
        finally:
            output_doc.close()
        rows.append(row)
    return rows


def stats(values: list[float]) -> dict:
    if not values:
        return {"count": 0}
    ordered = sorted(values)

    def percentile(p: float) -> float:
        return float(ordered[min(len(ordered) - 1, int(round(p * (len(ordered) - 1))))])

    return {
        "count": len(values),
        "mean": round(float(np.mean(values)), 6),
        "median": round(float(statistics.median(values)), 6),
        "p95": round(percentile(0.95), 6),
        "p99": round(percentile(0.99), 6),
        "max": round(float(max(values)), 6),
    }


def summarize(rows: list[dict], methods: list[str]) -> dict:
    summary: dict = {"methods": {}, "comparison_on_common_ok": {}}
    by_method: dict[str, list[dict]] = collections.defaultdict(list)
    for row in rows:
        by_method[row["method"]].append(row)
    for method in methods:
        method_rows = by_method.get(method, [])
        ok_rows = [r for r in method_rows if r.get("status") == "ok"]
        summary["methods"][method] = {
            "total": len(method_rows),
            "status": dict(collections.Counter(r.get("status") for r in method_rows)),
            "errors": dict(
                collections.Counter(
                    r.get("errorCategory") or r.get("error")
                    for r in method_rows
                    if r.get("status") not in ("ok", "unchanged")
                )
            ),
            "ok_count": len(ok_rows),
            "changed_fraction": stats([r["changed_fraction"] for r in ok_rows]),
            "outside_fraction_of_page": stats(
                [r["outside_fraction_of_page"] for r in ok_rows]
            ),
            "inside_fraction_of_mask": stats(
                [r["inside_fraction_of_mask"] for r in ok_rows]
            ),
            "ssim": stats([r["ssim"] for r in ok_rows if r.get("ssim") is not None]),
            "ink_ratio": stats([r["ink_ratio"] for r in ok_rows]),
            "token_recall": stats([r["token_recall"] for r in ok_rows]),
            "char_recall": stats([r["char_recall"] for r in ok_rows]),
            "marker_count": stats([r["marker_count"] for r in ok_rows]),
            "markers_per_1k_chars": stats(
                [r["markers_per_1k_chars"] for r in ok_rows]
            ),
        }
    ok_by_index: dict[int, dict[str, dict]] = collections.defaultdict(dict)
    for row in rows:
        if row.get("status") == "ok":
            ok_by_index[row["index"]][row["method"]] = row
    common = [
        by_method_name
        for by_method_name in ok_by_index.values()
        if all(method in by_method_name for method in methods)
    ]
    summary["common_ok_count"] = len(common)
    for method in methods:
        summary["comparison_on_common_ok"][method] = summary["methods"][method].copy()
    if common:
        for method in methods:
            summary["comparison_on_common_ok"][method] = {
                "changed_fraction": stats(
                    [entry[method]["changed_fraction"] for entry in common]
                ),
                "outside_fraction_of_page": stats(
                    [entry[method]["outside_fraction_of_page"] for entry in common]
                ),
                "inside_fraction_of_mask": stats(
                    [entry[method]["inside_fraction_of_mask"] for entry in common]
                ),
                "ssim": stats(
                    [
                        entry[method]["ssim"]
                        for entry in common
                        if entry[method].get("ssim") is not None
                    ]
                ),
                "token_recall": stats(
                    [entry[method]["token_recall"] for entry in common]
                ),
                "char_recall": stats(
                    [entry[method]["char_recall"] for entry in common]
                ),
                "markers_per_1k_chars": stats(
                    [entry[method]["markers_per_1k_chars"] for entry in common]
                ),
            }
        def score(method: str) -> tuple:
            return (
                entry[method]["changed_fraction"],
                entry[method]["outside_fraction_of_page"],
                -(entry[method]["ssim"] or 0),
            )

        wins = collections.Counter()
        for entry in common:
            ranked = sorted(methods, key=score)
            if len(ranked) > 1 and score(ranked[0]) == score(ranked[1]):
                wins["tie"] += 1
            else:
                wins[ranked[0]] += 1
        summary["closest_to_original_on_common_ok"] = dict(wins)

        both_translated = [
            entry for entry in common if all(entry[m].get("marker_count", 0) > 0 for m in methods)
        ]
        summary["both_translated_count"] = len(both_translated)
        if both_translated:
            bt_wins = collections.Counter()
            for entry in both_translated:
                ranked = sorted(methods, key=score)
                if len(ranked) > 1 and score(ranked[0]) == score(ranked[1]):
                    bt_wins["tie"] += 1
                else:
                    bt_wins[ranked[0]] += 1
            summary["closest_to_original_on_both_translated"] = dict(bt_wins)
            summary["comparison_on_both_translated"] = {
                method: {
                    "changed_fraction": stats(
                        [entry[method]["changed_fraction"] for entry in both_translated]
                    ),
                    "outside_fraction_of_page": stats(
                        [entry[method]["outside_fraction_of_page"] for entry in both_translated]
                    ),
                    "ssim": stats(
                        [
                            entry[method]["ssim"]
                            for entry in both_translated
                            if entry[method].get("ssim") is not None
                        ]
                    ),
                    "token_recall": stats(
                        [entry[method]["token_recall"] for entry in both_translated]
                    ),
                    "char_recall": stats(
                        [entry[method]["char_recall"] for entry in both_translated]
                    ),
                }
                for method in methods
            }
    return summary


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--list", required=True, type=Path)
    parser.add_argument("--method", action="append", required=True)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--max-pages", type=int, default=3)
    parser.add_argument("--workers", type=int, default=max(1, min(12, os.cpu_count() or 4)))
    parser.add_argument("--limit", type=int, default=0)
    args = parser.parse_args()
    methods = parse_methods(args.method)
    paths = load_list(args.list)
    if args.limit > 0:
        paths = paths[: args.limit]
    args.out.parent.mkdir(parents=True, exist_ok=True)
    tasks = [
        (index, path, args.max_pages, {name: str(directory) for name, directory in methods.items()})
        for index, path in enumerate(paths)
    ]
    rows: list[dict] = []
    pool = mp.Pool(args.workers)
    try:
        for done, result in enumerate(pool.imap_unordered(process_index, tasks, chunksize=4), 1):
            rows.extend(result)
            if done % 250 == 0:
                print(f"progress {done}/{len(tasks)}", file=sys.stderr, flush=True)
    finally:
        pool.close()
        pool.join()
    rows.sort(key=lambda row: (row["index"], row["method"]))
    with args.out.open("w", encoding="utf-8") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False) + "\n")
    summary = summarize(rows, list(methods))
    summary_path = args.out.with_suffix(args.out.suffix + ".summary.json")
    summary_path.write_text(json.dumps(summary, indent=2), encoding="utf-8")
    print(json.dumps(summary, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
