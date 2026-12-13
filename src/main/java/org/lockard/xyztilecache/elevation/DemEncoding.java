package org.lockard.xyztilecache.elevation;

import java.util.Locale;
import java.util.Optional;

/**
 * How elevation is packed into the RGB channels of a raster-dem tile. The names match the {@code
 * encoding} values of MapLibre's {@code raster-dem} source and TileJSON.
 *
 * <p>Pure black ({@code 0,0,0}) and fully transparent pixels decode to {@link Float#NaN} (no data):
 * neither encoding uses black for a real height on Earth (-32768 m / -10000 m), so {@link #encode}
 * writes it for NoData.
 */
public enum DemEncoding {
  /** Mapzen / AWS Terrain Tiles: {@code h = R*256 + G + B/256 - 32768}, 1/256 m steps. */
  TERRARIUM("terrarium") {
    @Override
    float decodeRgb(int r, int g, int b) {
      return (float) (r * 256.0 + g + b / 256.0 - 32768.0);
    }

    @Override
    int encodeRgb(double h) {
      double v = Math.clamp(h + 32768.0, 0.0, 65535.99609375);
      int whole = (int) Math.floor(v);
      int frac = (int) Math.floor((v - whole) * 256.0);
      int rgb = ((whole >> 8) << 16) | ((whole & 0xff) << 8) | frac;
      return rgb == 0 ? 1 : rgb;
    }
  },
  /** Mapbox Terrain-RGB: {@code h = -10000 + (R*65536 + G*256 + B) * 0.1}, 0.1 m steps. */
  MAPBOX("mapbox") {
    @Override
    float decodeRgb(int r, int g, int b) {
      return (float) (-10000.0 + ((r << 16) + (g << 8) + b) * 0.1);
    }

    @Override
    int encodeRgb(double h) {
      long v = Math.round((h + 10000.0) * 10.0);
      int rgb = (int) Math.clamp(v, 0L, 0xffffffL);
      return rgb == 0 ? 1 : rgb;
    }
  };

  private final String id;

  DemEncoding(String id) {
    this.id = id;
  }

  /** The lower-case name used in layer config, TileJSON and MapLibre styles. */
  public String id() {
    return id;
  }

  abstract float decodeRgb(int r, int g, int b);

  abstract int encodeRgb(double h);

  /** Decodes one ARGB pixel; {@link Float#NaN} for NoData (black or transparent). */
  public float decode(int argb) {
    if ((argb >>> 24) == 0 || (argb & 0xffffff) == 0) {
      return Float.NaN;
    }
    return decodeRgb((argb >> 16) & 0xff, (argb >> 8) & 0xff, argb & 0xff);
  }

  /** Encodes a height as opaque ARGB; NaN becomes the NoData pixel (opaque black). */
  public int encode(double h) {
    if (Double.isNaN(h)) {
      return 0xff000000;
    }
    return 0xff000000 | encodeRgb(h);
  }

  /** Parses a config value (case-insensitive); empty for null/blank/unknown. */
  public static Optional<DemEncoding> parse(String value) {
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    String v = value.trim().toLowerCase(Locale.ROOT);
    for (DemEncoding e : values()) {
      if (e.id.equals(v)) {
        return Optional.of(e);
      }
    }
    return Optional.empty();
  }

  /** True when {@code value} is null/blank or a known encoding name. */
  public static boolean isValid(String value) {
    return value == null || value.isBlank() || parse(value).isPresent();
  }
}
