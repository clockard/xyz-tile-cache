package org.lockard.xyztilecache.cache;

import java.io.IOException;

/**
 * A tile source failed (HTTP error, timeout, unusable URL): answers 502. A source that answered
 * that it has no tile is {@link TileNotFoundException}; a blocked or throttled one is {@link
 * UpstreamUnavailableException}.
 */
public class TileSourceException extends IOException {
  public TileSourceException(String message, Throwable cause) {
    super(message, cause);
  }
}
