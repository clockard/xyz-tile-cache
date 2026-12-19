package org.lockard.xyztilecache.pmtiles;

import java.util.Optional;
import org.lockard.xyztilecache.model.TileFormat;

/**
 * What a PMTiles archive holds, from the {@code tile_type} byte in its v3 header.
 *
 * <p>An archive declares exactly one tile type for all of its tiles, so this is a property of the
 * file rather than of any individual tile — which is what lets a layer settle on a single type and
 * reject archives that disagree.
 *
 * <p>Extensions and content types are {@link TileFormat}'s; {@link #UNKNOWN} has no format and is
 * served as opaque bytes.
 */
public enum PmtilesTileType {
  UNKNOWN(0, null),
  MVT(1, TileFormat.MVT),
  PNG(2, TileFormat.PNG),
  JPEG(3, TileFormat.JPEG),
  WEBP(4, TileFormat.WEBP),
  AVIF(5, TileFormat.AVIF);

  /** Content type of tiles of an unknown type. */
  public static final String UNKNOWN_CONTENT_TYPE = "application/octet-stream";

  private final int headerValue;
  private final TileFormat format;

  PmtilesTileType(int headerValue, TileFormat format) {
    this.headerValue = headerValue;
    this.format = format;
  }

  public int headerValue() {
    return headerValue;
  }

  /** The format of tiles of this kind; empty for {@link #UNKNOWN}. */
  public Optional<TileFormat> format() {
    return Optional.ofNullable(format);
  }

  /** Content type to serve tiles of this kind under. */
  public String contentType() {
    return format == null ? UNKNOWN_CONTENT_TYPE : format.contentType();
  }

  /** Extension of individually cached tiles of this kind ({@code bin} for {@link #UNKNOWN}). */
  public String extension() {
    return format == null ? "bin" : format.extension();
  }

  /** The type that holds tiles of {@code format}; {@link #UNKNOWN} for one PMTiles cannot. */
  public static PmtilesTileType of(TileFormat format) {
    for (PmtilesTileType type : values()) {
      if (type.format == format) return type;
    }
    return UNKNOWN;
  }

  public boolean isVector() {
    return this == MVT;
  }

  /**
   * Maps a header {@code tile_type} byte. An unrecognised value — a type added to the spec after
   * this was written — reads as {@link #UNKNOWN} rather than failing, so the archive still serves;
   * its tiles just go out as opaque bytes.
   */
  public static PmtilesTileType fromHeaderValue(int value) {
    for (PmtilesTileType type : values()) {
      if (type.headerValue == value) {
        return type;
      }
    }
    return UNKNOWN;
  }
}
