import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useSyncExternalStore,
} from "react";
import { useFileSelectors } from "@editor/contexts/FileContext";
import { useThumbnailGeneration } from "@editor/hooks/useThumbnailGeneration";
import {
  SourceTrackPage,
  TrackPage,
  isSourcePage,
  sourcePageKey,
} from "@editor/components/pageTracks/types";
import { isPageImage } from "@editor/components/pageTracks/trackFileKind";
import { generateImageThumbnail } from "@editor/utils/thumbnailUtils";

/** Pre-load a screen's worth either side so sideways scrolling stays smooth. */
const ROOT_MARGIN = "300px";
const MAX_IN_FLIGHT = 12;
const NOTIFY_MS = 60;
/** Longest side of an image page's tile, in pixels: near the 842px a PDF A4
 *  page renders its tile at, so an image is as sharp as its neighbours. */
const IMAGE_PAGE_THUMBNAIL_SIZE = 1024;
/** PDF render scale for tiles (~136x184 CSS px at zoom 1): 0.45 gives ~2x
 *  retina headroom on an A4 page without rasterizing 5x the pixels of scale 1. */
const DEFAULT_TRACK_THUMBNAIL_SCALE = 0.45;
/** Bound on locally resolved thumbnails; the service cache (1GB LRU) remains
 *  the backing store, this map only mirrors recently served tiles. */
const RESOLVED_CACHE_LIMIT = 256;

export interface TrackThumbnailStore {
  subscribe: (listener: () => void) => () => void;
  get: (key: string) => string | null;
  /** Ref callback for a page tile, driving lazy loading via intersection.
   *  A blank page has nothing to render and is not observed. */
  observe: (page: TrackPage) => (element: HTMLElement | null) => void;
}

/**
 * Renders page thumbnails on demand, keyed by source page rather than by track
 * position, so a page keeps its image when it is moved, reordered or undone.
 *
 * Results live outside React state: a track can hold thousands of pages, and
 * pushing each arriving thumbnail through a prop would re-render every tile in
 * the track. Tiles subscribe individually via {@link useTrackThumbnail}.
 */
export function useTrackThumbnails(
  thumbnailScale = DEFAULT_TRACK_THUMBNAIL_SCALE,
): TrackThumbnailStore {
  const selectors = useFileSelectors();
  const { requestThumbnail, getThumbnailFromCache, addThumbnailToCache } =
    useThumbnailGeneration();

  const resolvedRef = useRef(new Map<string, string>());
  const listenersRef = useRef(new Set<() => void>());
  const inFlightRef = useRef(new Set<string>());
  const queuedKeysRef = useRef(new Set<string>());
  const queueRef = useRef<SourceTrackPage[]>([]);
  const notifyTimerRef = useRef<number | null>(null);
  const observerRef = useRef<IntersectionObserver | null>(null);
  const pageByElementRef = useRef(new Map<Element, SourceTrackPage>());
  const elementByKeyRef = useRef(new Map<string, Element>());

  const scheduleNotify = useCallback(() => {
    if (notifyTimerRef.current != null) return;
    notifyTimerRef.current = window.setTimeout(() => {
      notifyTimerRef.current = null;
      listenersRef.current.forEach((listener) => listener());
    }, NOTIFY_MS);
  }, []);

  const setResolved = useCallback((key: string, thumbnail: string) => {
    const resolved = resolvedRef.current;
    resolved.delete(key);
    resolved.set(key, thumbnail);
    while (resolved.size > RESOLVED_CACHE_LIMIT) {
      const oldest = resolved.keys().next().value;
      if (oldest === undefined) break;
      resolved.delete(oldest);
    }
  }, []);

  const pump = useCallback(() => {
    while (
      inFlightRef.current.size < MAX_IN_FLIGHT &&
      queueRef.current.length > 0
    ) {
      const page = queueRef.current.shift();
      if (!page) break;
      const key = sourcePageKey(page);
      queuedKeysRef.current.delete(key);
      if (resolvedRef.current.has(key) || inFlightRef.current.has(key))
        continue;

      const cached = getThumbnailFromCache(key);
      if (cached) {
        setResolved(key, cached);
        scheduleNotify();
        continue;
      }

      const file = selectors.getFile(page.sourceFileId);
      if (!file) continue;

      inFlightRef.current.add(key);
      const rendering = isPageImage(file)
        ? generateImageThumbnail(
            file,
            Math.round(IMAGE_PAGE_THUMBNAIL_SIZE * thumbnailScale),
          ).then((thumbnail) => {
            addThumbnailToCache(key, thumbnail, page.sourceFileId);
            return thumbnail;
          })
        : requestThumbnail(key, file, page.sourcePageNumber, thumbnailScale);
      rendering
        .then((thumbnail) => {
          if (thumbnail) {
            setResolved(key, thumbnail);
            scheduleNotify();
          }
        })
        .catch((error) => {
          console.error("[PageTracks] thumbnail failed", error);
        })
        .finally(() => {
          inFlightRef.current.delete(key);
          pump();
        });
    }
  }, [
    addThumbnailToCache,
    getThumbnailFromCache,
    requestThumbnail,
    scheduleNotify,
    selectors,
    setResolved,
    thumbnailScale,
  ]);

  const enqueue = useCallback(
    (page: SourceTrackPage) => {
      const key = sourcePageKey(page);
      if (resolvedRef.current.has(key) || inFlightRef.current.has(key)) return;
      if (queuedKeysRef.current.has(key)) return;
      queuedKeysRef.current.add(key);
      queueRef.current.push(page);
      pump();
    },
    [pump],
  );

  useEffect(() => {
    const observer = new IntersectionObserver(
      (entries) => {
        entries.forEach((entry) => {
          if (!entry.isIntersecting) return;
          const page = pageByElementRef.current.get(entry.target);
          if (page) enqueue(page);
        });
      },
      { rootMargin: ROOT_MARGIN },
    );
    observerRef.current = observer;
    return () => {
      observer.disconnect();
      observerRef.current = null;
      pageByElementRef.current.clear();
      elementByKeyRef.current.clear();
      if (notifyTimerRef.current != null) {
        window.clearTimeout(notifyTimerRef.current);
        notifyTimerRef.current = null;
      }
    };
  }, [enqueue]);

  return useMemo<TrackThumbnailStore>(
    () => ({
      subscribe: (listener) => {
        listenersRef.current.add(listener);
        return () => listenersRef.current.delete(listener);
      },
      get: (key) => resolvedRef.current.get(key) ?? null,
      observe: (page) => (element) => {
        if (!isSourcePage(page)) return;
        const observer = observerRef.current;
        const key = sourcePageKey(page);
        const previous = elementByKeyRef.current.get(key);
        if (previous && previous !== element) {
          observer?.unobserve(previous);
          pageByElementRef.current.delete(previous);
          elementByKeyRef.current.delete(key);
        }
        if (!element) return;
        elementByKeyRef.current.set(key, element);
        pageByElementRef.current.set(element, page);
        observer?.observe(element);
      },
    }),
    [],
  );
}

/** Subscribes a single tile to its own page's thumbnail. */
export function useTrackThumbnail(
  store: TrackThumbnailStore,
  page: TrackPage,
): string | null {
  const key = isSourcePage(page) ? sourcePageKey(page) : null;
  return useSyncExternalStore(
    store.subscribe,
    () => (key == null ? null : store.get(key)),
    () => null,
  );
}
