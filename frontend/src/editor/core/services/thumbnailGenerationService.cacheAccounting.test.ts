import { afterEach, describe, expect, it, vi } from "vitest";
import { ThumbnailGenerationService } from "@editor/services/thumbnailGenerationService";

function serviceWithLimit(limit: number) {
  const service = new ThumbnailGenerationService();
  (
    service as unknown as {
      maxCacheSizeBytes: number;
    }
  ).maxCacheSizeBytes = limit;
  return service;
}

afterEach(() => {
  vi.restoreAllMocks();
});

describe("ThumbnailGenerationService cache accounting", () => {
  it("releases the replaced entry size before enforcing the budget", () => {
    let now = 1_000;
    vi.spyOn(Date, "now").mockImplementation(() => now);
    const service = serviceWithLimit(100);

    service.addThumbnailToCache("a", "x".repeat(10)); // 20 bytes
    now = 2_000;
    service.addThumbnailToCache("b", "y".repeat(15)); // 30 bytes -> total 50
    expect(service.getCacheStats()).toMatchObject({
      size: 2,
      sizeBytes: 50,
    });

    now = 3_000;
    service.addThumbnailToCache("b", "y".repeat(25)); // replaces 30 with 50

    expect(service.getCacheStats()).toMatchObject({
      size: 2,
      sizeBytes: 70,
    });
    expect(service.getThumbnailFromCache("a")).toBe("x".repeat(10));
    expect(service.getThumbnailFromCache("b")).toBe("y".repeat(25));
  });

  it("evicts the oldest entry even when entries share a timestamp", () => {
    vi.spyOn(Date, "now").mockReturnValue(1_000);
    const service = serviceWithLimit(50);

    service.addThumbnailToCache("a", "x".repeat(15)); // 30 bytes
    service.addThumbnailToCache("b", "y".repeat(15)); // 30 bytes -> 60 > 50

    expect(service.getCacheStats()).toMatchObject({
      size: 1,
      sizeBytes: 30,
    });
    expect(service.getThumbnailFromCache("a")).toBeNull();
    expect(service.getThumbnailFromCache("b")).toBe("y".repeat(15));
  });

  it("evicts the least recently used entry and keeps accounting exact", () => {
    let now = 1_000;
    vi.spyOn(Date, "now").mockImplementation(() => now);
    const service = serviceWithLimit(100);

    service.addThumbnailToCache("a", "x".repeat(20)); // 40 bytes
    now = 2_000;
    service.addThumbnailToCache("b", "y".repeat(20)); // 40 bytes
    now = 3_000;
    service.addThumbnailToCache("c", "z".repeat(15)); // 30 bytes -> evict a

    expect(service.getThumbnailFromCache("a")).toBeNull();
    expect(service.getThumbnailFromCache("b")).toBe("y".repeat(20));
    expect(service.getThumbnailFromCache("c")).toBe("z".repeat(15));
    expect(service.getCacheStats()).toMatchObject({
      size: 2,
      sizeBytes: 70,
    });
  });
});
