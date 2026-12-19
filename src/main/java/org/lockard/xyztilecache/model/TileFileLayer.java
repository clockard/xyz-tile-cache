package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * A layer whose tiles are kept one file each, {@code {z}/{x}/{y}.{ext}} under its directory: the
 * fetched layers and LOCAL. Only these know their tile format without asking anything else; for any
 * layer ask {@code TileService.extension} / {@code isVector}.
 */
public sealed interface TileFileLayer extends Layer permits FetchedLayer, LocalLayer {

  /** File-system extension (without dot) for tiles stored under this layer's directory. */
  @JsonIgnore
  String tileFileExtension();

  /** True when this layer's tiles are raw vector tiles (MVT) rather than images. */
  @JsonIgnore
  default boolean isVectorTiles() {
    return false;
  }
}
