package org.lockard.xyztilecache.model;

public record LayerChangedEvent(String layerName, Kind kind) {

  public enum Kind {
    ADDED,
    UPDATED_SOURCE,
    UPDATED_ACL,
    REMOVED,
    /**
     * Some of the layer's cached tiles were deleted (purge): in-memory copies must go too. The
     * layer itself and its other files are unchanged.
     */
    TILES_PURGED
  }

  public LayerChangedEvent(String layerName) {
    this(layerName, Kind.UPDATED_SOURCE);
  }
}
