import LayerParseWorker from "@editor/workers/layerParseWorker?worker";
import {
  PdfFileReader,
  PdfStructureError,
  appendIncrementalUpdate,
  serializeDict,
  type ObjectUpdate,
  type PdfRef,
  type PdfValue,
} from "@editor/utils/pdfObjectReader";
import type {
  LayerInfo,
  LayerParseRequest,
  LayerParseResponse,
} from "@editor/components/viewer/layerParser";

export type { LayerInfo } from "@editor/components/viewer/layerParser";

/**
 * Reads OCG layer info for the layers panel. The parse runs in a worker so a
 * large document cannot tie up the main thread, and the worker reads the blob
 * itself, so opening the panel never pulls the parse or a copy of the bytes
 * onto the main thread.
 */
export async function readPdfLayers(
  file: Blob,
  signal?: AbortSignal,
): Promise<LayerInfo[]> {
  return await new Promise<LayerInfo[]>((resolve, reject) => {
    const worker = new LayerParseWorker();
    let settled = false;
    function settle(finish: () => void) {
      if (settled) return;
      settled = true;
      signal?.removeEventListener("abort", onAbort);
      worker.terminate();
      finish();
    }
    function onAbort() {
      settle(() => reject(new DOMException("Aborted", "AbortError")));
    }
    if (signal?.aborted) {
      onAbort();
      return;
    }
    signal?.addEventListener("abort", onAbort, { once: true });
    worker.onmessage = (event: MessageEvent<LayerParseResponse>) => {
      const message = event.data;
      if ("error" in message) {
        settle(() => reject(new Error(message.error)));
        return;
      }
      settle(() => resolve(message.layers));
    };
    worker.onerror = (event) => {
      settle(() =>
        reject(new Error(event.message || "Layer parse worker failed")),
      );
    };
    worker.postMessage({ blob: file } satisfies LayerParseRequest);
  });
}

function refId(ref: PdfRef): string {
  return `${ref.num} ${ref.gen} R`;
}

function dictOf(value: PdfValue | undefined): Map<string, PdfValue> | null {
  return value?.kind === "dict" ? value.map : null;
}

/**
 * Modifies OCG visibility by appending an incremental update. /BaseState is
 * set to /OFF with every visible layer in /ON and hidden ones in /OFF; /AS is
 * dropped because auto-state can override explicit visibility.
 *
 * Rewritten dicts keep their original object number so encrypted strings in
 * untouched entries stay valid. Only a direct config moved into a new object
 * loses its strings (see serializeDict).
 */
export async function applyOCGVisibilityToPdf(
  pdfBytes: ArrayBuffer | Uint8Array,
  layerVisibility: Record<string, boolean>,
): Promise<Uint8Array> {
  const reader = await PdfFileReader.open(
    pdfBytes instanceof Uint8Array ? pdfBytes : new Uint8Array(pdfBytes),
  );
  if (!reader.root) throw new PdfStructureError("PDF catalog is missing");
  const catalog = dictOf(
    await reader.resolveValue({ kind: "ref", ref: reader.root }),
  );
  if (!catalog) throw new PdfStructureError("PDF catalog is missing");
  const ocPropertiesEntry = catalog.get("OCProperties");
  const ocProperties = dictOf(await reader.resolveValue(ocPropertiesEntry));
  if (!ocProperties) return reader.bytes;
  const ocgs = await reader.resolveValue(ocProperties.get("OCGs"));
  if (ocgs?.kind !== "array") return reader.bytes;

  const onRefs: string[] = [];
  const offRefs: string[] = [];
  for (const item of ocgs.items) {
    if (item.kind !== "ref") continue;
    const ocg = dictOf(await reader.resolveValue(item));
    if (!ocg) continue;
    const name = (await reader.text(ocg.get("Name"))) ?? "";
    ((layerVisibility[name] ?? true) ? onRefs : offRefs).push(refId(item.ref));
  }

  const edits = new Map<string, string | null>([
    ["BaseState", "/OFF"],
    ["ON", onRefs.length > 0 ? `[${onRefs.join(" ")}]` : null],
    ["OFF", offRefs.length > 0 ? `[${offRefs.join(" ")}]` : null],
    ["AS", null],
  ]);

  const updates: ObjectUpdate[] = [];
  const addUpdate = (
    ref: PdfRef,
    source: Map<string, PdfValue>,
    changed: Map<string, string | null>,
    newObject = false,
  ) => {
    updates.push({
      num: ref.num,
      gen: ref.gen,
      body: serializeDict(source, changed, reader.encrypted, newObject),
    });
  };

  const defaultEntry = ocProperties.get("D");
  if (defaultEntry?.kind === "ref") {
    const defaultDict = dictOf(await reader.resolveValue(defaultEntry));
    if (!defaultDict) return reader.bytes;
    addUpdate(defaultEntry.ref, defaultDict, edits);
  } else {
    const newDefault = reader.maxObjectNum + 1;
    addUpdate(
      { num: newDefault, gen: 0 },
      dictOf(await reader.resolveValue(defaultEntry)) ??
        new Map<string, PdfValue>(),
      edits,
      true,
    );
    const pointAtDefault = new Map<string, string | null>([
      ["D", `${newDefault} 0 R`],
    ]);
    if (ocPropertiesEntry?.kind === "ref") {
      addUpdate(ocPropertiesEntry.ref, ocProperties, pointAtDefault);
    } else {
      const newOcProperties = newDefault + 1;
      addUpdate(
        { num: newOcProperties, gen: 0 },
        ocProperties,
        pointAtDefault,
        true,
      );
      addUpdate(
        reader.root,
        catalog,
        new Map([["OCProperties", `${newOcProperties} 0 R`]]),
      );
    }
  }

  const size =
    Math.max(reader.maxObjectNum, ...updates.map((update) => update.num)) + 1;
  return appendIncrementalUpdate(reader.bytes, updates, {
    size,
    root: reader.root,
    prev: reader.startxrefOffset,
    id: reader.trailerId,
    info: reader.info,
    encrypt: reader.encryptValue,
  });
}

/**
 * Collects all leaf-level layer IDs (those that are actual OCGs, not synthetic groups).
 */
export function collectLeafIds(layers: LayerInfo[]): string[] {
  const ids: string[] = [];
  for (const layer of layers) {
    if (layer.children && layer.children.length > 0) {
      ids.push(...collectLeafIds(layer.children));
    } else {
      ids.push(layer.id);
    }
  }
  return ids;
}
