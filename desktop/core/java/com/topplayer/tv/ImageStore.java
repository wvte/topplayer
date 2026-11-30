package com.topplayer.tv;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Gives the web interface its images from a disk cache instead of loading each one from the provider every time.
 * What it adds on top of the WebView's own loading:
 * - an image is downloaded and shrunk once, later (and after restarts) it comes from the disk cache at once;
 * - the next rows can be loaded ahead of time ({@link #prefetch});
 * - the same image requested twice at the same time is downloaded once;
 * - dead links are remembered for ten minutes, so thousands of broken logos do not slow every scroll.
 * Pure Java: the download ({@link Source}) and the shrinking ({@link Resizer}) are plugged in.
 */
final class ImageStore {
  static final class Fetched {
    final byte[] data;
    final String contentType;

    Fetched(byte[] data, String contentType) {
      this.data = data;
      this.contentType = contentType;
    }
  }

  interface Source {
    Fetched fetch(String url, String userAgent) throws IOException;
  }

  interface Resizer {
    /** Returns smaller image bytes, or the same bytes when there is nothing to gain. May throw. */
    byte[] process(byte[] data) throws Exception;
  }

  static final class Hit {
    final File file;
    final String mime;

    Hit(File file) {
      this.file = file;
      this.mime = DiskCache.mimeForExt(DiskCache.extOf(file));
    }
  }

  private static final long FAILED_TTL_MS = 10 * 60 * 1000;

  private final DiskCache cache;
  private final Source source;
  private final Resizer resizer;
  private final Semaphore liveSlots;
  private final Semaphore prefetchSlots;
  private final ThreadPoolExecutor prefetcher;
  private final ConcurrentHashMap<String, Long> failedAt = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
  volatile String defaultUserAgent = "Mozilla/5.0";

  ImageStore(DiskCache cache, Source source, Resizer resizer, int liveSlots, int prefetchSlots) {
    this.cache = cache;
    this.source = source;
    this.resizer = resizer;
    this.liveSlots = new Semaphore(liveSlots);
    this.prefetchSlots = new Semaphore(prefetchSlots);
    // Small queue that forgets the oldest requests: the user has scrolled on, those rows are no longer interesting.
    this.prefetcher = new ThreadPoolExecutor(prefetchSlots, prefetchSlots, 30, TimeUnit.SECONDS,
        new ArrayBlockingQueue<Runnable>(300), new ThreadFactory() {
          @Override
          public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "image-prefetch");
            t.setDaemon(true);
            return t;
          }
        }, new ThreadPoolExecutor.DiscardOldestPolicy());
  }

  /** For an image the screen is waiting for. Blocks while it downloads. Null when it cannot be had. */
  Hit get(String url, String userAgent) {
    return load(url, userAgent, liveSlots);
  }

  /** Loads images in the background so they are ready when the rows scroll into view. */
  void prefetch(final List<String> urls) {
    for (final String url : urls) {
      if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) continue;
      try {
        prefetcher.execute(new Runnable() {
          @Override
          public void run() {
            load(url, defaultUserAgent, prefetchSlots);
          }
        });
      } catch (RuntimeException ignored) {
        // shut down
      }
    }
  }

  void shutdown() {
    prefetcher.shutdownNow();
  }

  private Hit load(String url, String userAgent, Semaphore slots) {
    String key = DiskCache.keyFor(url);
    File f = cache.find(key);
    if (f != null) return new Hit(f);
    Long failed = failedAt.get(url);
    if (failed != null && System.currentTimeMillis() - failed < FAILED_TTL_MS) return null;

    Object lock = locks.computeIfAbsent(key, new java.util.function.Function<String, Object>() {
      @Override
      public Object apply(String k) {
        return new Object();
      }
    });
    synchronized (lock) {
      f = cache.find(key); // somebody else may have just stored it
      if (f != null) return new Hit(f);
      try {
        slots.acquire();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return null;
      }
      try {
        Fetched got = source.fetch(url, userAgent == null ? defaultUserAgent : userAgent);
        if (got == null || got.data == null || got.data.length == 0) return fail(url);
        // An error page with status 200 is not an image.
        boolean looksLikeImage = !DiskCache.sniffExt(got.data).equals("img")
            || (got.contentType != null && got.contentType.toLowerCase().startsWith("image/"));
        if (!looksLikeImage) return fail(url);
        byte[] data = got.data;
        try {
          byte[] small = resizer.process(data);
          if (small != null && small.length > 0) data = small;
        } catch (Throwable t) {
          // keep the original
        }
        return new Hit(cache.put(key, data));
      } catch (IOException | RuntimeException e) {
        return fail(url);
      } finally {
        slots.release();
        locks.remove(key);
      }
    }
  }

  private Hit fail(String url) {
    if (failedAt.size() > 5000) failedAt.clear();
    failedAt.put(url, System.currentTimeMillis());
    return null;
  }
}
