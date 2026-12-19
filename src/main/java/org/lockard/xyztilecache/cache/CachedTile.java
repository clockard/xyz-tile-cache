package org.lockard.xyztilecache.cache;

/**
 * A tile in the memory cache. {@code stale} marks expired disk bytes served because the source
 * failed or is blocked: {@link org.lockard.xyztilecache.handler.RasterTileHandler} serves them once
 * and drops the entry, so the next request asks the source again.
 */
public record CachedTile(byte[] data, boolean stale) {

  static CachedTile fresh(byte[] data) {
    return new CachedTile(data, false);
  }

  static CachedTile stale(byte[] data) {
    return new CachedTile(data, true);
  }
}
