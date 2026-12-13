package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Ground resolution of the data behind an elevation layer, in metres per pixel: the finest and
 * coarsest source resolution it is built from. {@code min == max} for uniform data (e.g. one
 * uploaded DEM); a range for mosaics such as AWS Terrain Tiles (3DEP lidar to SRTM).
 */
public record ResolutionRange(@JsonProperty("min") double min, @JsonProperty("max") double max) {

  /** Throws IllegalArgumentException unless 0 < min <= max and both are finite. */
  public void validate() {
    if (!(min > 0) || !(max >= min) || Double.isInfinite(max)) {
      throw new IllegalArgumentException(
          "sourceResolution needs 0 < min <= max (metres), got min=" + min + ", max=" + max + ".");
    }
  }

  /** A single native resolution, rounded to centimetres. */
  public static ResolutionRange of(double metres) {
    double r = Math.round(metres * 100.0) / 100.0;
    return new ResolutionRange(r, r);
  }
}
