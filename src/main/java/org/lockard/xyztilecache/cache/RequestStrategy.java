package org.lockard.xyztilecache.cache;

/** What a layer's breaker ({@link LayerRuntimeState}) lets the next upstream request do. */
public enum RequestStrategy {
  PROCEED,
  RETRY,
  BLOCK
}
