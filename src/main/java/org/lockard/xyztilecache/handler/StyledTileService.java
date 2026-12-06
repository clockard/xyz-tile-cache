package org.lockard.xyztilecache.handler;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.service.ProtomapsFlavors;
import org.springframework.stereotype.Service;

/**
 * Tiles drawn in a named style ({@code ?style=}): a STYLE layer's own style or one of its variants,
 * or a Protomaps flavor of a PMTiles basemap layer. Both are rendered on demand by {@link
 * TileRenderer} and never stored.
 */
@Service
public class StyledTileService {

  /** Zoom levels a rendered PMTiles style is drawn at, overzooming the archive's deepest tiles. */
  public static final int MAX_RENDER_ZOOM = 22;

  private static final int PMTILES_TILE_SIZE = 256;

  private final StyleTileHandler styleTileHandler;
  private final ProtomapsFlavors flavors;
  private final TileRenderer renderer;

  public StyledTileService(
      StyleTileHandler styleTileHandler, ProtomapsFlavors flavors, TileRenderer renderer) {
    this.styleTileHandler = styleTileHandler;
    this.flavors = flavors;
    this.renderer = renderer;
  }

  /** The styles a tile of {@code layer} can be requested in ({@code ?style=}); empty for none. */
  public List<String> styleNames(Layer layer) {
    if (layer instanceof StyleLayer style) return StyleTileHandler.styleNames(style);
    return flavors.flavors(layer);
  }

  /** The style a plain request (no {@code ?style=}) gets: {@code default} or {@code vector}. */
  public static String defaultStyle(Layer layer) {
    return layer instanceof StyleLayer ? "default" : "vector";
  }

  /**
   * @param style the requested style; {@code null} only for a STYLE layer's own style
   * @param ext the request's file extension; {@code png}, {@code webp} or {@code jpg} pick the
   *     image format, anything else keeps the layer's (or png)
   * @throws UnknownStyleException when the layer has no such style
   */
  public Optional<TileResult> getTile(Layer layer, String style, String ext, int z, int x, int y)
      throws IOException {
    String format = TileRenderer.formatOf(ext);
    if (layer instanceof StyleLayer) {
      return styleTileHandler.getTile(layer, style, format, z, x, y);
    }
    List<String> available = flavors.flavors(layer);
    if (style == null || !available.contains(style)) {
      throw new UnknownStyleException(layer.effectiveId(), style, available);
    }
    TileRenderer.Request request =
        new TileRenderer.Request(
            style,
            format == null ? "png" : format,
            PMTILES_TILE_SIZE,
            1,
            Integer.toHexString(
                java.util.Objects.hash(layer.urlTemplate(), layer.maxZoom(), style)));
    return renderer.render(layer, request, z, x, y);
  }
}
