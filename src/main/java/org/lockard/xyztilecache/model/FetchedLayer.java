package org.lockard.xyztilecache.model;

/**
 * A layer whose tiles are fetched from an upstream source and cached: XYZ, WMTS (REST and KVP) and
 * WMS. Each type knows how to address one tile at its source.
 */
public sealed interface FetchedLayer extends TileFileLayer
    permits XyzLayer, WmtsRestLayer, WmtsKvpLayer, WmsLayer {

  /**
   * The upstream URL of tile {@code z/x/y}.
   *
   * @param timeString the {@code {time}} substitution, or null when the URL has none
   */
  String buildUrl(int z, int x, int y, String timeString);
}
