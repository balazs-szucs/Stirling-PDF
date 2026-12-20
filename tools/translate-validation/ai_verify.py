#!/usr/bin/env python3
"""AI review of sampled before/after PDF page renders using a local Ollama model.

Uses a local vision model (qwen2.5vl:3b) on side-by-side before/after page images and a small
text model (qwen2.5:0.5b) on OCR text pairs. This complements cv_verify.py's deterministic
pixel/OCR checks: the AI is asked to spot layout mismatches, missing graphics, blank pages and
garbled text. Only localhost Ollama is contacted; no document leaves the machine.
"""

from __future__ import annotations

import argparse
import base64
import io
import json
import random
import re
import subprocess
import sys
import urllib.request
from collections import defaultdict
from pathlib import Path

from PIL import Image, ImageDraw


def load_jsonl(path: Path) -> list[dict]:
    rows = []
    with path.open(encoding="utf-8") as handle:
        for line in handle:
            if line.strip():
                rows.append(json.loads(line))
    return rows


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
        if f"/{name}/" in path:
            return name
    return "other"


def ollama_generate(
    host: str,
    model: str,
    prompt: str,
    images: list[str] | None = None,
    num_predict: int = 256,
    timeout: int = 180,
) -> str:
    payload: dict = {
        "model": model,
        "prompt": prompt,
        "stream": False,
        "options": {"temperature": 0, "num_predict": num_predict},
    }
    if images:
        payload["images"] = images
    request = urllib.request.Request(
        host.rstrip("/") + "/api/generate",
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=timeout) as response:
        body = json.loads(response.read().decode("utf-8"))
    return str(body.get("response", ""))


def parse_verdict(text: str) -> tuple[bool | None, str]:
    match = re.search(r"\{.*\}", text, re.DOTALL)
    if match:
        try:
            data = json.loads(match.group(0))
            smooth = data.get("smooth")
            if isinstance(smooth, bool):
                return smooth, str(data.get("issues", ""))
            if isinstance(smooth, str):
                return smooth.strip().lower() in {"true", "yes", "ok", "pass"}, str(
                    data.get("issues", "")
                )
        except json.JSONDecodeError:
            pass
    lower = text.lower()
    if "true" in lower or "smooth" in lower and "false" not in lower:
        return True, text.strip()[:200]
    if "false" in lower:
        return False, text.strip()[:200]
    return None, text.strip()[:200]


def make_pair_image(before_path: Path, after_path: Path, out_path: Path) -> Path:
    before = Image.open(before_path).convert("RGB")
    after = Image.open(after_path).convert("RGB")
    max_width = 760
    if before.width > max_width or after.width > max_width:
        scale = max_width / max(before.width, after.width)
    else:
        scale = 1.0
    resized = []
    for image in (before, after):
        if scale < 1.0:
            image = image.resize(
                (max(1, int(image.width * scale)), max(1, int(image.height * scale))),
                Image.Resampling.LANCZOS,
            )
        resized.append(image)
    header = 30
    gap = 16
    width = resized[0].width + gap + resized[1].width
    height = header + max(resized[0].height, resized[1].height)
    canvas = Image.new("RGB", (width, height), (255, 255, 255))
    draw = ImageDraw.Draw(canvas)
    draw.text((8, 8), "BEFORE (original page)", fill=(0, 0, 0))
    draw.text((resized[0].width + gap + 8, 8), "AFTER (translated page)", fill=(0, 0, 0))
    canvas.paste(resized[0], (0, header))
    canvas.paste(resized[1], (resized[0].width + gap, header))
    canvas.save(out_path)
    return out_path


def run_ocr(path: Path) -> str:
    try:
        result = subprocess.run(
            ["tesseract", str(path), "-", "--psm", "6"],
            capture_output=True,
            text=True,
            timeout=45,
        )
        return result.stdout
    except Exception as exc:  # noqa: BLE001
        return f"__OCR_ERROR__ {exc}"


def choose_stratified(
    pairs: list[tuple[int, Path, Path]],
    rows_by_index: dict[int, dict],
    count: int,
    seed: int,
) -> list[tuple[int, Path, Path]]:
    by_corpus: dict[str, list[tuple[int, Path, Path]]] = defaultdict(list)
    for pair in pairs:
        row = rows_by_index.get(pair[0], {})
        if row.get("pagesTranslated", 0) <= 0:
            continue
        by_corpus[corpus_of(row.get("path", ""))].append(pair)
    random.seed(seed)
    for values in by_corpus.values():
        random.shuffle(values)
    chosen: list[tuple[int, Path, Path]] = []
    names = sorted(by_corpus)
    while len(chosen) < count and names:
        next_names = []
        for name in names:
            if by_corpus[name] and len(chosen) < count:
                chosen.append(by_corpus[name].pop())
            if by_corpus[name]:
                next_names.append(name)
        names = next_names
    return chosen


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--results", required=True, type=Path)
    parser.add_argument("--images", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--ollama", default="http://127.0.0.1:11434")
    parser.add_argument("--vision-model", default="qwen2.5vl:3b")
    parser.add_argument("--text-model", default="qwen2.5:0.5b")
    parser.add_argument("--vision-samples", type=int, default=10)
    parser.add_argument("--text-samples", type=int, default=20)
    parser.add_argument("--seed", type=int, default=11)
    args = parser.parse_args()

    rows = load_jsonl(args.results)
    rows_by_index = {row.get("index"): row for row in rows}
    pairs = []
    for before_path in sorted(args.images.glob("*-before.png")):
        index = int(before_path.name.split("-")[0])
        after_path = args.images / before_path.name.replace("-before.png", "-after.png")
        if after_path.exists():
            pairs.append((index, before_path, after_path))

    args.out.parent.mkdir(parents=True, exist_ok=True)
    sample_dir = args.out.parent / "ai_samples"
    sample_dir.mkdir(parents=True, exist_ok=True)

    vision_results = []
    for order, (index, before_path, after_path) in enumerate(
        choose_stratified(pairs, rows_by_index, args.vision_samples, args.seed)
    ):
        row = rows_by_index.get(index, {})
        composite = make_pair_image(
            before_path, after_path, sample_dir / f"{index:06d}-pair.png"
        )
        image_b64 = base64.b64encode(composite.read_bytes()).decode("ascii")
        prompt = (
            "You are verifying a layout-preserving PDF translation. The image is a side-by-side "
            "comparison: LEFT is the original page, RIGHT is the translated page. A test "
            "translator prefixes translated text with the marker «T» and keeps the remaining "
            "words, so the right page should have visible, readable text with «T» markers in the "
            "same layout boxes while images, vector graphics, formulas and backgrounds stay "
            "unchanged. Check: (1) page size, margins and layout match; (2) pictures, lines, "
            "shapes and formula regions are preserved; (3) right-page text is legible, not blank, "
            "not garbled, and stays in its blocks; (4) there are no large black/corrupted/missing "
            "areas. Reply with ONLY JSON: {\"smooth\": true or false, \"issues\": \"short\"}."
        )
        try:
            response = ollama_generate(
                args.ollama,
                args.vision_model,
                prompt,
                images=[image_b64],
                num_predict=220,
                timeout=240,
            )
            smooth, issues = parse_verdict(response)
            error = None
        except Exception as exc:  # noqa: BLE001
            response = ""
            smooth, issues, error = None, str(exc), str(exc)
        vision_results.append(
            {
                "index": index,
                "path": row.get("path"),
                "corpus": corpus_of(row.get("path", "")),
                "smooth": smooth,
                "issues": issues,
                "response": response[:1500],
                "error": error,
                "composite": str(composite),
            }
        )
        print(
            f"vision {order + 1}/{args.vision_samples} index={index} smooth={smooth} "
            f"issues={issues[:100]!r}",
            flush=True,
        )

    text_results = []
    for order, (index, before_path, after_path) in enumerate(
        choose_stratified(pairs, rows_by_index, args.text_samples, args.seed + 1)
    ):
        row = rows_by_index.get(index, {})
        before_text = " ".join(run_ocr(before_path).split())[:900]
        after_text = " ".join(run_ocr(after_path).split())[:900]
        prompt = (
            "You are checking OCR text from a PDF page before and after layout-preserving "
            "translation. The translator prefixes each translated block with «T» and keeps the "
            "same words, so AFTER should contain mostly the same words as BEFORE plus «T» "
            "markers, remain readable, and not be empty or badly garbled. "
            f"BEFORE: {before_text}\nAFTER: {after_text}\n"
            "Reply with ONLY JSON: {\"smooth\": true or false, \"issues\": \"short\"}."
        )
        try:
            response = ollama_generate(
                args.ollama,
                args.text_model,
                prompt,
                num_predict=180,
                timeout=120,
            )
            smooth, issues = parse_verdict(response)
            error = None
        except Exception as exc:  # noqa: BLE001
            response = ""
            smooth, issues, error = None, str(exc), str(exc)
        text_results.append(
            {
                "index": index,
                "path": row.get("path"),
                "corpus": corpus_of(row.get("path", "")),
                "smooth": smooth,
                "issues": issues,
                "response": response[:1000],
                "error": error,
                "before_preview": before_text[:160],
                "after_preview": after_text[:160],
            }
        )
        print(
            f"text {order + 1}/{args.text_samples} index={index} smooth={smooth} "
            f"issues={issues[:100]!r}",
            flush=True,
        )

    report = {
        "models": {"vision": args.vision_model, "text": args.text_model},
        "vision_samples": len(vision_results),
        "vision_smooth_true": sum(1 for r in vision_results if r["smooth"] is True),
        "vision_smooth_false": sum(1 for r in vision_results if r["smooth"] is False),
        "vision_errors": sum(1 for r in vision_results if r["error"]),
        "vision": vision_results,
        "text_samples": len(text_results),
        "text_smooth_true": sum(1 for r in text_results if r["smooth"] is True),
        "text_smooth_false": sum(1 for r in text_results if r["smooth"] is False),
        "text_errors": sum(1 for r in text_results if r["error"]),
        "text": text_results,
    }
    args.out.write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(
        "vision:",
        report["vision_smooth_true"],
        "true /",
        report["vision_smooth_false"],
        "false /",
        report["vision_errors"],
        "errors; text:",
        report["text_smooth_true"],
        "true /",
        report["text_smooth_false"],
        "false /",
        report["text_errors"],
        "errors",
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
