import { getPdfiumModule } from "@editor/services/pdfiumService";

export interface ReadAloudTextItem {
  str: string;
  transform: number[];
  width: number;
  height: number;
  viewportTransform: number[];
}

/**
 * PageViewport-compatible transform from PDF user space to viewer CSS space,
 * including /Rotate. `width`/`height` are the unrotated view-box dims and
 * `originX`/`originY` its lower-left corner.
 */
export function readAloudViewportTransform(
  quarters: number,
  width: number,
  height: number,
  zoom: number,
  originX = 0,
  originY = 0,
): number[] {
  let base: number[];
  switch (quarters & 3) {
    case 1:
      base = [0, zoom, zoom, 0, 0, 0];
      break;
    case 2:
      base = [-zoom, 0, 0, zoom, width * zoom, 0];
      break;
    case 3:
      base = [0, -zoom, -zoom, 0, height * zoom, width * zoom];
      break;
    default:
      base = [zoom, 0, 0, -zoom, 0, height * zoom];
  }
  const [a, b, c, d, e, f] = base;
  return [
    a,
    b,
    c,
    d,
    e - (a * originX + c * originY),
    f - (b * originX + d * originY),
  ];
}

function visualTopLeft(item: ReadAloudTextItem): {
  top: number;
  left: number;
} {
  const t = item.viewportTransform;
  if (!t) {
    return {
      top: -((item.transform[5] ?? 0) + item.height),
      left: item.transform[4] ?? 0,
    };
  }
  const [a = 1, b = 0, c = 0, d = 1, e = 0, f = 0] = t;
  const x0 = item.transform[4] ?? 0;
  const y0 = item.transform[5] ?? 0;
  const xs = [x0, x0 + item.width];
  const ys = [y0, y0 + item.height];
  let top = Number.POSITIVE_INFINITY;
  let left = Number.POSITIVE_INFINITY;
  for (const x of xs) {
    for (const y of ys) {
      top = Math.min(top, b * x + d * y + f);
      left = Math.min(left, a * x + c * y + e);
    }
  }
  return { top, left };
}

/**
 * Visual reading order: top-to-bottom (5 px same-line band), then
 * left-to-right. Corners go through viewportTransform so rotated pages read
 * from their visual top.
 */
export function sortReadAloudItems(
  items: ReadAloudTextItem[],
): ReadAloudTextItem[] {
  const SAME_LINE_PX = 5;
  return [...items].sort((a, b) => {
    const pa = visualTopLeft(a);
    const pb = visualTopLeft(b);
    const vertical = pa.top - pb.top;
    if (Math.abs(vertical) > SAME_LINE_PX) return vertical;
    return pa.left - pb.left;
  });
}

/**
 * Page extraction against an already-open document handle; the caller owns
 * the handle and closes it with closeRawDocument.
 */
export async function extractPageTextItemsForReadAloudFromDoc(
  docPtr: number,
  pageIndex: number,
  zoom: number,
): Promise<ReadAloudTextItem[]> {
  const m = await getPdfiumModule();
  const rectMem = m.pdfium.wasmExports.malloc(32);
  const bboxMem = m.pdfium.wasmExports.malloc(16);
  let pagePtr: number | null = null;
  let textPagePtr: number | null = null;

  try {
    pagePtr = m.FPDF_LoadPage(docPtr, pageIndex);
    if (!pagePtr) return [];

    // FPDF_GetPageWidthF/HeightF include /Rotate; recover the unrotated dims.
    const pageWidth =
      typeof m.FPDF_GetPageWidthF === "function"
        ? m.FPDF_GetPageWidthF(pagePtr)
        : m.FPDF_GetPageWidth(pagePtr);
    const pageHeight =
      typeof m.FPDF_GetPageHeightF === "function"
        ? m.FPDF_GetPageHeightF(pagePtr)
        : m.FPDF_GetPageHeight(pagePtr);
    const quarters = (m.FPDFPage_GetRotation(pagePtr) | 0) & 3;
    const width = quarters & 1 ? pageHeight : pageWidth;
    const height = quarters & 1 ? pageWidth : pageHeight;

    // FS_RECTF is left, top, right, bottom; the box origin shifts every
    // viewport-space text position.
    let originX = 0;
    let originY = 0;
    if (
      typeof m.FPDF_GetPageBoundingBox === "function" &&
      m.FPDF_GetPageBoundingBox(pagePtr, bboxMem)
    ) {
      originX = m.pdfium.getValue(bboxMem, "float");
      originY = m.pdfium.getValue(bboxMem + 12, "float");
    }

    textPagePtr = m.FPDFText_LoadPage(pagePtr);
    if (!textPagePtr) return [];
    const charCount = m.FPDFText_CountChars(textPagePtr);
    if (charCount <= 0) return [];

    const viewportTransform = readAloudViewportTransform(
      quarters,
      width,
      height,
      zoom,
      originX,
      originY,
    );
    const items: ReadAloudTextItem[] = [];
    const l = rectMem;
    const r = rectMem + 8;
    const b = rectMem + 16;
    const t = rectMem + 24;
    let chars: string[] = [];
    let minLeft = Infinity;
    let maxRight = -Infinity;
    let minBottom = Infinity;
    let maxTop = -Infinity;

    const flushWord = () => {
      if (chars.length === 0) return;
      const wordWidth = maxRight - minLeft;
      const wordHeight = maxTop - minBottom;
      if (wordWidth > 0 && wordHeight > 0) {
        items.push({
          str: chars.join(""),
          transform: [1, 0, 0, 1, minLeft, minBottom],
          width: wordWidth,
          height: wordHeight,
          viewportTransform,
        });
      }
      chars = [];
      minLeft = Infinity;
      maxRight = -Infinity;
      minBottom = Infinity;
      maxTop = -Infinity;
    };

    for (let i = 0; i < charCount; i++) {
      const code = m.FPDFText_GetUnicode(textPagePtr, i);
      // 0 and the two noncharacters mark glyphs with no Unicode mapping.
      if (code <= 0 || code === 0xfffe || code === 0xffff) continue;
      const char = String.fromCodePoint(code);
      if (char === "\n" || char === "\r" || char === " " || char === "\t") {
        flushWord();
        continue;
      }
      if (!m.FPDFText_GetCharBox(textPagePtr, i, l, r, b, t)) continue;
      const left = m.pdfium.getValue(l, "double");
      const right = m.pdfium.getValue(r, "double");
      const bottom = m.pdfium.getValue(b, "double");
      const top = m.pdfium.getValue(t, "double");
      if (
        !Number.isFinite(left) ||
        !Number.isFinite(right) ||
        !Number.isFinite(bottom) ||
        !Number.isFinite(top)
      ) {
        continue;
      }
      chars.push(char);
      minLeft = Math.min(minLeft, left);
      maxRight = Math.max(maxRight, right);
      minBottom = Math.min(minBottom, bottom);
      maxTop = Math.max(maxTop, top);
    }
    flushWord();
    return sortReadAloudItems(items);
  } finally {
    m.pdfium.wasmExports.free(bboxMem);
    m.pdfium.wasmExports.free(rectMem);
    if (textPagePtr) m.FPDFText_ClosePage(textPagePtr);
    if (pagePtr) m.FPDF_ClosePage(pagePtr);
  }
}
