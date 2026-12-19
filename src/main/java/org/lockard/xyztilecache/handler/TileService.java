package org.lockard.xyztilecache.handler;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.lockard.xyztilecache.cache.UpstreamThrottle;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileFileLayer;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.lockard.xyztilecache.pmtilessource.PmtilesManager;
import org.lockard.xyztilecache.style.ProtomapsFlavors;
import org.lockard.xyztilecache.style.StyleTileHandler;
import org.lockard.xyztilecache.style.TileRenderer;
import org.lockard.xyztilecache.style.UnknownStyleException;
import org.springframework.stereotype.Service;

/**
 * The one way to get a tile of any layer:
 *
 * <ul>
 *   <li>XYZ, WMTS, WMS and LOCAL layers: the tile cache ({@link RasterTileHandler}), fetching from
 *       the source on a miss;
 *   <li>PMTiles layers: their archives, cached tiles and remote archive ({@link PmtilesManager});
 *   <li>STYLE layers: rendered from their style ({@link StyleTileHandler}).
 * </ul>
 *
 * Tiles in a named style ({@code ?style=}: a STYLE layer's variant or a Protomaps flavor of a
 * PMTiles basemap) are rendered by {@link TileRenderer} and never stored.
 */
@Service
public class TileService implements TileSourceHandler {

  /** Zoom levels a rendered PMTiles style is drawn at, overzooming the archive's deepest tiles. */
  public static final int MAX_RENDER_ZOOM = 22;

  private static final int PMTILES_TILE_SIZE = 256;

  private final RasterTileHandler raster;
  private final PmtilesManager pmtiles;
  private final StyleTileHandler styles;
  private final ProtomapsFlavors flavors;
  private final TileRenderer renderer;

  public TileService(
      RasterTileHandler raster,
      PmtilesManager pmtiles,
      StyleTileHandler styles,
      ProtomapsFlavors flavors,
      TileRenderer renderer) {
    this.raster = raster;
    this.pmtiles = pmtiles;
    this.styles = styles;
    this.flavors = flavors;
    this.renderer = renderer;
  }

  @Override
  public Optional<TileResult> getTile(Layer layer, int z, int x, int y) throws IOException {
    return switch (layer) {
      case TileFileLayer files -> raster.getTile(files, z, x, y);
      case PmtilesLayer archive -> pmtiles.getTile(archive.tileLayerId(), z, x, y);
      case StyleLayer style -> styles.getTile(style, null, null, z, x, y);
    };
  }

  /**
   * Fetches a tile as bulk work, so that it is cached: where the source is rate limited the call
   * waits for its turn instead of failing as a map request would.
   */
  public void fetchForPreload(Layer layer, int z, int x, int y) throws IOException {
    try {
      // The mark is the calling thread's, and the tile is loaded on the calling thread.
      UpstreamThrottle.bulk(() -> getTile(layer, z, x, y));
    } catch (IOException | RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IOException(e);
    }
  }

  /**
   * A tile in a named style.
   *
   * @param style the requested style; {@code null} only for a STYLE layer's own style
   * @param ext the request's file extension; {@code png}, {@code webp} or {@code jpg} pick the
   *     image format, anything else keeps the layer's (or png)
   * @throws UnknownStyleException when the layer has no such style
   */
  public Optional<TileResult> getTile(Layer layer, String style, String ext, int z, int x, int y)
      throws IOException {
    String format = TileRenderer.formatOf(ext);
    if (layer instanceof StyleLayer) {
      return styles.getTile(layer, style, format, z, x, y);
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
            Integer.toHexString(Objects.hash(layer.urlTemplate(), layer.maxZoom(), style)));
    return renderer.render(layer, request, z, x, y);
  }

  /**
   * Extension of the tiles {@code layer} serves: a PMTiles layer's comes from its archive header, a
   * STYLE layer's is its render format.
   */
  public String extension(Layer layer) {
    return switch (layer) {
      case TileFileLayer files -> files.tileFileExtension();
      case PmtilesLayer archive -> pmtilesType(archive).extension();
      case StyleLayer style -> style.format();
    };
  }

  @Override
  public boolean isVector(Layer layer) {
    return switch (layer) {
      case TileFileLayer files -> files.isVectorTiles();
      case PmtilesLayer archive -> pmtilesType(archive).isVector();
      case StyleLayer style -> false;
    };
  }

  /** An archive's tile type; vector until an archive of the layer has been opened. */
  private PmtilesTileType pmtilesType(PmtilesLayer layer) {
    return pmtiles.tileType(layer.tileLayerId()).orElse(PmtilesTileType.MVT);
  }

  /** The styles a tile of {@code layer} can be requested in ({@code ?style=}); empty for none. */
  public List<String> styleNames(Layer layer) {
    if (layer instanceof StyleLayer style) return StyleTileHandler.styleNames(style);
    return flavors.flavors(layer);
  }

  /** The name of a PMTiles layer's own tiles, unrendered, among its styles. */
  public static final String RAW_STYLE = "vector";

  /** The style a plain request (no {@code ?style=}) gets: {@code default} or {@code vector}. */
  public static String defaultStyle(Layer layer) {
    return layer instanceof StyleLayer ? StyleLayer.DEFAULT_STYLE : RAW_STYLE;
  }

  /**
   * The style a request names, as everything below the controllers takes it: {@code null} for the
   * layer's own (none given, blank, or {@link #defaultStyle}), else the name as given.
   */
  public static String requestedStyle(Layer layer, String style) {
    return style == null || style.isBlank() || style.equals(defaultStyle(layer)) ? null : style;
  }
}
