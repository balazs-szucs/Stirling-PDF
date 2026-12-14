import { describe, expect, test, afterEach, beforeEach, vi } from "vitest";
import "fake-indexeddb/auto";
import { expectConsole } from "@editor/tests/failOnConsole";

/**
 * Browser storage is finite and shared: a full quota must never look like a
 * successful save. Stores preflight against StorageManager.estimate, reclaim
 * orphaned superseded versions when short, and fail with StorageQuotaError
 * (plus one user-facing alert) when the file still cannot fit.
 */

const alertMock = vi.hoisted(() => vi.fn());
vi.mock("@editor/components/toast", () => ({
  alert: (options: unknown) => alertMock(options),
}));

const nativeAdd = IDBObjectStore.prototype.add;
let addAttempts = 0;

function countAdds() {
  IDBObjectStore.prototype.add = function (
    this: IDBObjectStore,
    value: unknown,
    key?: IDBValidKey,
  ) {
    addAttempts++;
    return key === undefined
      ? nativeAdd.call(this, value)
      : nativeAdd.call(this, value, key);
  } as typeof IDBObjectStore.prototype.add;
}

/** A fresh service per test: session flags (persistence request, quota alerts)
 *  are remembered by design, so tests must not inherit them. */
async function freshFileStorage() {
  vi.resetModules();
  const [
    { fileStorage, StorageQuotaError },
    { createStirlingFile, createNewStirlingFileStub },
  ] = await Promise.all([
    import("@editor/services/fileStorage"),
    import("@editor/types/fileContext"),
  ]);
  const store = async (
    name: string,
    padBytes = 32,
    options: { isLeaf?: boolean } = {},
  ) => {
    const body = "%PDF-1.7 " + "x".repeat(padBytes);
    const file = new File([body], name, { type: "application/pdf" });
    const stub = createNewStirlingFileStub(file);
    if (options.isLeaf !== undefined) stub.isLeaf = options.isLeaf;
    await fileStorage.storeStirlingFile(
      createStirlingFile(file, stub.id),
      stub,
    );
    return { id: stub.id, size: body.length };
  };
  return { fileStorage, StorageQuotaError, store };
}

type FreshStorage = Awaited<ReturnType<typeof freshFileStorage>>["fileStorage"];

/** Estimate whose usage tracks what is actually stored, the way a real origin
 *  behaves: deleting records lowers it, so reclaim-then-retry can succeed. */
function stubDynamicStorage(
  serviceRef: { current?: FreshStorage },
  quotaRef: { current: number },
  persist: () => Promise<boolean> = async () => false,
) {
  Object.defineProperty(navigator, "storage", {
    configurable: true,
    value: {
      estimate: async () => {
        const stubs =
          (await serviceRef.current?.getAllStirlingFileStubs()) ?? [];
        return {
          usage: stubs.reduce((total, s) => total + (s.size ?? 0), 0),
          quota: quotaRef.current,
        };
      },
      persist,
    },
  });
}

beforeEach(() => {
  addAttempts = 0;
  alertMock.mockClear();
  localStorage.clear();
});

afterEach(() => {
  IDBObjectStore.prototype.add = nativeAdd;
});

describe("quota preflight", () => {
  test("fails before writing when the quota cannot cover the file, and tells the user once", async () => {
    expectConsole.error(/browser storage is full/);
    const fresh = await freshFileStorage();
    const serviceRef: { current?: FreshStorage } = {
      current: fresh.fileStorage,
    };
    const quotaRef = { current: Number.MAX_SAFE_INTEGER };
    stubDynamicStorage(serviceRef, quotaRef);
    countAdds();

    await fresh.store("seed.pdf", 60);
    const attemptsAfterSeed = addAttempts;

    // 100-byte quota, seed takes most of it: the next file cannot fit, and
    // there is no orphaned version to reclaim.
    quotaRef.current = 100;
    const tooBig = fresh.store("too-big.pdf", 80);
    await expect(tooBig).rejects.toThrow(fresh.StorageQuotaError);

    // Rejected by the preflight, so no doomed write was attempted.
    expect(addAttempts).toBe(attemptsAfterSeed);
    expect(alertMock).toHaveBeenCalledTimes(1);
    expect(alertMock.mock.calls[0][0]).toMatchObject({
      alertType: "warning",
      body: expect.stringContaining("too-big.pdf"),
    });
  });

  test("reclaims orphaned superseded versions instead of failing", async () => {
    expectConsole.warn(/reclaimed .* superseded versions/);
    const fresh = await freshFileStorage();
    const serviceRef: { current?: FreshStorage } = {
      current: fresh.fileStorage,
    };
    const quotaRef = { current: Number.MAX_SAFE_INTEGER };
    stubDynamicStorage(serviceRef, quotaRef);
    countAdds();

    // A superseded version nothing descends from: reclaimable ballast.
    const orphan = await fresh.store("old-version.pdf", 500, {
      isLeaf: false,
    });

    // Room for ~200 more bytes: not enough for the new file, enough once the
    // orphaned version is gone.
    quotaRef.current = orphan.size + 200;
    const added = await fresh.store("new-file.pdf", 400);

    expect(await fresh.fileStorage.getStirlingFile(orphan.id)).toBeNull();
    expect((await fresh.fileStorage.getStirlingFile(added.id))?.name).toBe(
      "new-file.pdf",
    );
    expect(alertMock).not.toHaveBeenCalled();
  });
});

describe("quota refusal during the write", () => {
  test("reports and throws StorageQuotaError when reclaiming cannot help", async () => {
    expectConsole.error(/browser storage is full/);
    const fresh = await freshFileStorage();
    // An engine that cannot estimate: the write attempt is the signal.
    Object.defineProperty(navigator, "storage", {
      configurable: true,
      value: {
        estimate: async () => ({ usage: 0, quota: undefined }),
        persist: async () => false,
      },
    });
    IDBObjectStore.prototype.add = function (this: IDBObjectStore) {
      addAttempts++;
      throw new DOMException("no space left", "QuotaExceededError");
    } as typeof IDBObjectStore.prototype.add;

    const error = await fresh.store("too-big.pdf").catch((e: unknown) => e);

    expect(error).toBeInstanceOf(fresh.StorageQuotaError);
    expect((error as Error).message).toContain("no space left");
    // One attempt: nothing to reclaim, so no retry.
    expect(addAttempts).toBe(1);
    expect(alertMock).toHaveBeenCalledTimes(1);
    expect(alertMock.mock.calls[0][0]).toMatchObject({
      alertType: "warning",
      body: expect.stringContaining("too-big.pdf"),
    });
  });
});

describe("persistent storage", () => {
  test("requests it once per session", async () => {
    const fresh = await freshFileStorage();
    const persist = vi.fn(async () => true);
    Object.defineProperty(navigator, "storage", {
      configurable: true,
      value: {
        estimate: async () => ({ usage: 0, quota: Number.MAX_SAFE_INTEGER }),
        persist,
      },
    });

    await fresh.store("one.pdf");
    await fresh.store("two.pdf");

    expect(persist).toHaveBeenCalledTimes(1);
  });
});

describe("estimate failures", () => {
  test.each([
    [
      "throws synchronously",
      () => {
        throw new Error("estimate broke");
      },
    ],
    [
      "rejects asynchronously",
      async () => {
        throw new Error("estimate broke");
      },
    ],
  ])(
    "falls back to the write attempt when estimate() %s",
    async (_label, estimate) => {
      const fresh = await freshFileStorage();
      await fresh.fileStorage.clearAll();
      await fresh.fileStorage.clearAll();
      Object.defineProperty(navigator, "storage", {
        configurable: true,
        value: {
          estimate,
          persist: async () => false,
        },
      });

      const added = await fresh.store("fallback.pdf");

      expect((await fresh.fileStorage.getStirlingFile(added.id))?.name).toBe(
        "fallback.pdf",
      );
      expect(alertMock).not.toHaveBeenCalled();
    },
  );
});

describe("reclaim and retry limits", () => {
  test("reclaim never evicts a live leaf even when the new file still cannot fit", async () => {
    expectConsole.error(/browser storage is full/);
    expectConsole.warn(/reclaimed .* superseded versions/);
    const fresh = await freshFileStorage();
    await fresh.fileStorage.clearAll();
    await fresh.fileStorage.clearAll();
    const serviceRef: { current?: FreshStorage } = {
      current: fresh.fileStorage,
    };
    const quotaRef = { current: Number.MAX_SAFE_INTEGER };
    stubDynamicStorage(serviceRef, quotaRef);

    const live = await fresh.store("live.pdf", 500, { isLeaf: true });
    const orphan = await fresh.store("orphan.pdf", 100, { isLeaf: false });
    quotaRef.current = live.size + orphan.size + 20;

    const error = await fresh
      .store("too-big.pdf", 400)
      .catch((e: unknown) => e);

    expect(error).toBeInstanceOf(fresh.StorageQuotaError);
    expect(await fresh.fileStorage.getStirlingFile(live.id)).not.toBeNull();
    expect(await fresh.fileStorage.getStirlingFile(orphan.id)).toBeNull();
    expect(alertMock).toHaveBeenCalledTimes(1);
  });

  test("a second quota refusal after reclaim retry throws StorageQuotaError and alerts once", async () => {
    expectConsole.error(/browser storage is full/);
    expectConsole.warn(/reclaimed .* superseded versions/);
    const fresh = await freshFileStorage();
    await fresh.fileStorage.clearAll();
    await fresh.fileStorage.clearAll();
    const serviceRef: { current?: FreshStorage } = {
      current: fresh.fileStorage,
    };
    const quotaRef = { current: Number.MAX_SAFE_INTEGER };
    stubDynamicStorage(serviceRef, quotaRef);
    const orphan = await fresh.store("orphan.pdf", 500, {
      isLeaf: false,
    });

    Object.defineProperty(navigator, "storage", {
      configurable: true,
      value: {
        estimate: async () => ({ usage: 0, quota: undefined }),
        persist: async () => false,
      },
    });
    let writes = 0;
    IDBObjectStore.prototype.add = function (this: IDBObjectStore) {
      writes++;
      throw new DOMException("no space left", "QuotaExceededError");
    } as typeof IDBObjectStore.prototype.add;

    const error = await fresh.store("retry.pdf", 100).catch((e: unknown) => e);

    expect(error).toBeInstanceOf(fresh.StorageQuotaError);
    expect(writes).toBe(2);
    expect(await fresh.fileStorage.getStirlingFile(orphan.id)).toBeNull();
    expect(alertMock).toHaveBeenCalledTimes(1);
  });
});

describe("getStorageStats", () => {
  test("computes available space from origin-wide usage, not just our file bytes", async () => {
    const fresh = await freshFileStorage();
    await fresh.fileStorage.clearAll();
    await fresh.fileStorage.clearAll();
    const first = await fresh.store("a.pdf", 40);
    const second = await fresh.store("b.pdf", 60);
    const used = first.size + second.size;
    Object.defineProperty(navigator, "storage", {
      configurable: true,
      value: {
        estimate: async () => ({ usage: 1_000, quota: 5_000 }),
        persist: async () => false,
      },
    });

    const stats = await fresh.fileStorage.getStorageStats();

    expect(stats).toEqual({
      used,
      fileCount: 2,
      available: 4_000,
      quota: 5_000,
    });
  });

  test("falls back to our own byte total when estimate reports no usage", async () => {
    const fresh = await freshFileStorage();
    await fresh.fileStorage.clearAll();
    await fresh.fileStorage.clearAll();
    const first = await fresh.store("a.pdf", 40);
    const second = await fresh.store("b.pdf", 60);
    const used = first.size + second.size;
    Object.defineProperty(navigator, "storage", {
      configurable: true,
      value: {
        estimate: async () => ({ usage: undefined, quota: 5_000 }),
        persist: async () => false,
      },
    });

    const stats = await fresh.fileStorage.getStorageStats();

    expect(stats).toEqual({
      used,
      fileCount: 2,
      available: 5_000 - used,
      quota: 5_000,
    });
  });
});
