package org.lockard.xyztilecache.elevation;

import java.util.Locale;

/** How a height is read between DEM pixel centres (OpenTopoData {@code interpolation}). */
public enum Interpolation {
  NEAREST,
  BILINEAR,
  /** Catmull-Rom bicubic over the surrounding 4x4 pixels. */
  CUBIC;

  public static Interpolation parse(String value) {
    if (value == null || value.isBlank()) {
      return BILINEAR;
    }
    return switch (value.trim().toLowerCase(Locale.ROOT)) {
      case "nearest" -> NEAREST;
      case "bilinear" -> BILINEAR;
      case "cubic" -> CUBIC;
      default ->
          throw new ElevationRequestException(
              "Invalid interpolation method '" + value + "'. Use nearest, bilinear or cubic.");
    };
  }
}
