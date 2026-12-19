package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * An area in WGS84 degrees, with the deepest zoom a job over it goes to. A box read without {@code
 * maxZoom} (configuration, stored preloads, requests) has {@value #DEFAULT_MAX_ZOOM}.
 */
public record BoundingBox(
    @JsonProperty("west") double west,
    @JsonProperty("south") double south,
    @JsonProperty("east") double east,
    @JsonProperty("north") double north,
    @JsonProperty("maxZoom") Integer maxZoom) {

  public static final int DEFAULT_MAX_ZOOM = 17;

  public BoundingBox {
    if (maxZoom == null) maxZoom = DEFAULT_MAX_ZOOM;
  }

  /** A box with the default {@code maxZoom}. */
  public static BoundingBox of(double west, double south, double east, double north) {
    return new BoundingBox(west, south, east, north, null);
  }

  public BoundingBox withMaxZoom(int maxZoom) {
    return new BoundingBox(west, south, east, north, maxZoom);
  }
}
