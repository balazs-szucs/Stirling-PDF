import {
  PdfFileReader,
  type PdfRef,
  type PdfValue,
} from "@editor/utils/pdfObjectReader";

export interface LayerInfo {
  id: string;
  name: string;
  visible: boolean;
  children?: LayerInfo[];
}

interface OcGroup {
  name?: string;
  visible?: boolean;
}

// Bounds recursion into /Order trees whose arrays nest deeply or reach
// themselves again through an object stream.
const MAX_ORDER_DEPTH = 64;
// Shared refs form a DAG that expands exponentially without a total cap.
const MAX_ORDER_NODES = 10_000;

export interface LayerParseRequest {
  blob: Blob;
}

export type LayerParseResponse = { layers: LayerInfo[] } | { error: string };

function refId(ref: PdfRef): string {
  return `${ref.num} ${ref.gen} R`;
}

interface OrderContext {
  reader: PdfFileReader;
  groups: Map<string, OcGroup>;
  visited: Set<string>;
  remainingNodes: { count: number };
}

/**
 * Walks /D/Order into a layer tree. Entries are OCG refs, nested arrays,
 * dicts with /Name and /Order, or labeled arrays whose first element is the
 * group's text label (`[(Maps) 5 0 R ...]`).
 */
async function collectLayers(
  ctx: OrderContext,
  value: PdfValue | undefined,
  depth: number,
  path: ReadonlySet<number>,
): Promise<LayerInfo[]> {
  if (depth > MAX_ORDER_DEPTH || ctx.remainingNodes.count <= 0) return [];
  ctx.remainingNodes.count -= 1;
  const resolved = await ctx.reader.resolveValue(value);
  if (resolved?.kind !== "array") return [];

  let label: string | undefined;
  let start = 0;
  if (resolved.items.length > 0) {
    const first = await ctx.reader.resolveValue(resolved.items[0]);
    if (first?.kind === "string") {
      label = await ctx.reader.stringText(first);
      start = 1;
    }
  }

  const children: LayerInfo[] = [];
  for (let i = start; i < resolved.items.length; i++) {
    const entry = resolved.items[i];
    if (entry.kind === "ref" && path.has(entry.ref.num)) continue;
    const nextPath =
      entry.kind === "ref" ? new Set(path).add(entry.ref.num) : path;
    const target = await ctx.reader.resolveValue(entry);

    if (target?.kind === "array") {
      children.push(...(await collectLayers(ctx, target, depth + 1, nextPath)));
    } else if (
      target?.kind === "dict" &&
      (entry.kind !== "ref" || target.map.has("Order"))
    ) {
      const name = await ctx.reader.text(target.map.get("Name"));
      const sub = await collectLayers(
        ctx,
        target.map.get("Order"),
        depth + 1,
        nextPath,
      );
      if (name && sub.length > 0) {
        children.push({
          id: `group-${name}`,
          name,
          visible: sub.every((child) => child.visible),
          children: sub,
        });
      } else {
        children.push(...sub);
      }
    } else if (entry.kind === "ref") {
      const id = refId(entry.ref);
      if (ctx.visited.has(id)) continue;
      ctx.visited.add(id);
      const group = ctx.groups.get(id);
      if (group) {
        children.push({
          id,
          name: group.name ?? id,
          visible: group.visible ?? true,
        });
      }
    }
  }

  if (label !== undefined) {
    return children.length > 0
      ? [
          {
            id: `group-${label}`,
            name: label,
            visible: children.every((child) => child.visible),
            children,
          },
        ]
      : [];
  }
  return children;
}

async function refIdSet(
  reader: PdfFileReader,
  value: PdfValue | undefined,
): Promise<Set<string>> {
  const result = new Set<string>();
  const resolved = await reader.resolveValue(value);
  if (resolved?.kind === "array") {
    for (const item of resolved.items) {
      if (item.kind === "ref") result.add(refId(item.ref));
    }
  }
  return result;
}

/**
 * Reads OCG layer info by walking /OCProperties. Runs inside the layer parse
 * worker: parsing a large document costs real CPU, so the main thread never
 * does it. Unlike a byte scan, the reader resolves catalogs stored in object
 * streams and decrypts owner-password-only files.
 */
export async function extractLayers(
  bytes: ArrayBuffer | Uint8Array,
): Promise<LayerInfo[]> {
  const reader = await PdfFileReader.open(
    bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes),
  );
  const catalog = await reader.resolveValue(
    reader.root ? { kind: "ref", ref: reader.root } : undefined,
  );
  if (catalog?.kind !== "dict") return [];
  const ocProperties = await reader.resolveValue(
    catalog.map.get("OCProperties"),
  );
  if (ocProperties?.kind !== "dict") return [];
  const ocgs = await reader.resolveValue(ocProperties.map.get("OCGs"));
  if (ocgs?.kind !== "array") return [];

  const groups = new Map<string, OcGroup>();
  const ids: string[] = [];
  for (const item of ocgs.items) {
    if (item.kind !== "ref") continue;
    const id = refId(item.ref);
    if (groups.has(id)) continue;
    const dict = await reader.resolveValue(item);
    if (dict?.kind !== "dict") continue;
    groups.set(id, { name: await reader.text(dict.map.get("Name")) });
    ids.push(id);
  }
  if (ids.length === 0) return [];

  const defaultConfig = await reader.resolveValue(ocProperties.map.get("D"));
  const defaultDict =
    defaultConfig?.kind === "dict" ? defaultConfig.map : undefined;
  const onIds = await refIdSet(reader, defaultDict?.get("ON"));
  const offIds = await refIdSet(reader, defaultDict?.get("OFF"));
  const baseState = defaultDict
    ? await reader.text(defaultDict.get("BaseState"))
    : undefined;
  for (const id of ids) {
    const group = groups.get(id);
    if (!group) continue;
    // /OFF wins over /ON when a layer is listed in both, matching pdf.js.
    if (offIds.has(id)) group.visible = false;
    else if (onIds.has(id)) group.visible = true;
    else group.visible = baseState !== "OFF";
  }

  const order = await reader.resolveValue(defaultDict?.get("Order"));
  if (order?.kind === "array" && order.items.length > 0) {
    return await collectLayers(
      {
        reader,
        groups,
        visited: new Set(),
        remainingNodes: { count: MAX_ORDER_NODES },
      },
      order,
      0,
      new Set(),
    );
  }

  return ids.map((id) => ({
    id,
    name: groups.get(id)?.name ?? id,
    visible: groups.get(id)?.visible ?? true,
  }));
}
