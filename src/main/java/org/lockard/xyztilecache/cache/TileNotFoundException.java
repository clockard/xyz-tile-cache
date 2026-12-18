package org.lockard.xyztilecache.cache;

/**
 * There is no such tile: the source answered 404 or an empty body, the layer is disk-only, or
 * offline mode has only what is on disk. Answers 404 on raster tile endpoints. A source that failed
 * is {@link TileSourceException} instead.
 */
public class TileNotFoundException extends RuntimeException {
  public TileNotFoundException() {}

  public TileNotFoundException(String message) {
    super(message);
  }
}
