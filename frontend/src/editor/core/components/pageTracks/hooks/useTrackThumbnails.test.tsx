import { cleanup, renderHook, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { FileId } from "@editor/types/file";
import type { SourceTrackPage } from "@editor/components/pageTracks/types";
import { useTrackThumbnails } from "@editor/components/pageTracks/hooks/useTrackThumbnails";

const thumbs = vi.hoisted(() => ({
  requestThumbnail: vi.fn(),
  getThumbnailFromCache: vi.fn(),
  addThumbnailToCache: vi.fn(),
}));
const selectors = vi.hoisted(() => ({ getFile: vi.fn() }));
const generateImageThumbnail = vi.hoisted(() => vi.fn());

vi.mock("@editor/hooks/useThumbnailGeneration", () => ({
  useThumbnailGeneration: () => thumbs,
}));
vi.mock("@editor/contexts/FileContext", () => ({
  useFileSelectors: () => selectors,
}));
vi.mock("@editor/utils/thumbnailUtils", () => ({
  generateImageThumbnail,
}));

class MockIntersectionObserver {
  static instances: MockIntersectionObserver[] = [];
  readonly root = null;
  readonly rootMargin = "300px";
  readonly thresholds: readonly number[] = [0];
  private readonly callback: IntersectionObserverCallback;
  private readonly observed = new Set<Element>();

  constructor(callback: IntersectionObserverCallback) {
    this.callback = callback;
    MockIntersectionObserver.instances.push(this);
  }

  observe(element: Element) {
    this.observed.add(element);
  }

  unobserve(element: Element) {
    this.observed.delete(element);
  }

  disconnect() {
    this.observed.clear();
  }

  takeRecords(): IntersectionObserverEntry[] {
    return [];
  }

  trigger(entries: Array<{ target: Element; isIntersecting: boolean }>) {
    this.callback(
      entries.map(
        (entry) =>
          ({
            ...entry,
            intersectionRatio: entry.isIntersecting ? 1 : 0,
            boundingClientRect: {} as DOMRectReadOnly,
            intersectionRect: {} as DOMRectReadOnly,
            rootBounds: null,
            time: 0,
          }) as IntersectionObserverEntry,
      ),
      this as unknown as IntersectionObserver,
    );
  }
}

const originalObserver = globalThis.IntersectionObserver;

function page(pageNumber: number): SourceTrackPage {
  return {
    kind: "source",
    id: `p${pageNumber}`,
    rotation: 0,
    width: 600,
    height: 800,
    sourceFileId: "f" as FileId,
    sourcePageNumber: pageNumber,
    sourceContentKey: "c",
  };
}

function triggerVisible(
  store: ReturnType<typeof useTrackThumbnails>,
  pages: SourceTrackPage[],
) {
  const elements = pages.map(() => document.createElement("div"));
  pages.forEach((p, index) => store.observe(p)(elements[index]));
  const observer = MockIntersectionObserver.instances.at(-1);
  if (!observer) throw new Error("IntersectionObserver was not created");
  observer.trigger(
    elements.map((target) => ({ target, isIntersecting: true })),
  );
  return elements;
}

beforeEach(() => {
  MockIntersectionObserver.instances = [];
  globalThis.IntersectionObserver =
    MockIntersectionObserver as unknown as typeof IntersectionObserver;
  thumbs.requestThumbnail.mockReset();
  thumbs.getThumbnailFromCache.mockReset();
  thumbs.addThumbnailToCache.mockReset();
  selectors.getFile.mockReset();
  generateImageThumbnail.mockReset();
});

afterEach(() => {
  cleanup();
  globalThis.IntersectionObserver = originalObserver;
  vi.restoreAllMocks();
});

describe("useTrackThumbnails", () => {
  it("bounds the locally resolved map at 256 entries", () => {
    thumbs.getThumbnailFromCache.mockImplementation(
      (key: string) => `thumb:${key}`,
    );
    const { result } = renderHook(() => useTrackThumbnails());
    const pages = Array.from({ length: 257 }, (_, index) => page(index + 1));

    triggerVisible(result.current, pages);

    expect(result.current.get("f@c#1")).toBeNull();
    for (let n = 2; n <= 257; n++) {
      expect(result.current.get(`f@c#${n}`)).toBe(`thumb:f@c#${n}`);
    }
  });

  it("threads the adaptive 0.45 PDF scale into requestThumbnail", () => {
    thumbs.getThumbnailFromCache.mockReturnValue(null);
    const file = new File(["%PDF"], "doc.pdf", {
      type: "application/pdf",
    });
    selectors.getFile.mockReturnValue(file);
    thumbs.requestThumbnail.mockResolvedValue("data:pdf");
    const { result } = renderHook(() => useTrackThumbnails());

    triggerVisible(result.current, [page(1)]);

    expect(thumbs.requestThumbnail).toHaveBeenCalledWith(
      "f@c#1",
      file,
      1,
      0.45,
    );
  });

  it("passes an explicit thumbnailScale through and scales image page tiles", async () => {
    thumbs.getThumbnailFromCache.mockReturnValue(null);
    const file = new File(["img"], "scan.png", { type: "image/png" });
    selectors.getFile.mockReturnValue(file);
    generateImageThumbnail.mockResolvedValue("data:image");
    const { result } = renderHook(() => useTrackThumbnails(0.25));

    triggerVisible(result.current, [page(1)]);

    expect(generateImageThumbnail).toHaveBeenCalledWith(
      file,
      Math.round(1024 * 0.25),
    );
    await waitFor(() => expect(result.current.get("f@c#1")).toBe("data:image"));
    expect(thumbs.addThumbnailToCache).toHaveBeenCalledWith(
      "f@c#1",
      "data:image",
      "f",
    );
  });
});
