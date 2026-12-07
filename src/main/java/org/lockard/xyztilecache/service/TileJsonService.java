package org.lockard.xyztilecache.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileSourceInfo;
import org.lockard.xyztilecache.model.XyzLayer;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.springframework.stereotype.Service;

/**
 * Builds TileJSON 3.0 documents for layers. Used by {@code GET /layers/{id}/tilejson} and by the
 * style rewriter, which inlines the same tile URL and zoom range into served MapLibre styles.
 */
@Service
public class TileJsonService {

  private static final double WEB_MERCATOR_LAT = 85.0511287798066;

  private final PmtilesManager pmtilesManager;

  public TileJsonService(PmtilesManager pmtilesManager) {
    this.pmtilesManager = pmtilesManager;
  }

  /** Extension of the tiles this layer serves; a PMTiles layer's comes from its archive header. */
  public String extension(Layer layer) {
    if (layer.sourceType() == Layer.SourceType.PMTILES) {
      return pmtilesType(layer).extension();
    }
    return layer.tileFileExtension();
  }

  public boolean isVector(Layer layer) {
    if (layer.sourceType() == Layer.SourceType.PMTILES) {
      return pmtilesType(layer).isVector();
    }
    return layer.isVectorTiles();
  }

  /**
   * TileJSON for {@code layer}, with tile URLs under {@code baseUrl} (scheme, host and context
   * path, no trailing slash).
   */
  public Map<String, Object> build(Layer layer, String baseUrl) {
    String id = layer.effectiveId();
    String ext = extension(layer);
    boolean vector = isVector(layer);
    TileSourceInfo info = layer instanceof XyzLayer xyz ? xyz.sourceInfo() : null;

    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("tilejson", "3.0.0");
    doc.put("tiles", List.of(baseUrl + "/tilesZXY/" + id + "/{z}/{x}/{y}." + ext));
    doc.put("name", layer.name() != null ? layer.name() : id);
    if (layer.attribution() != null && !layer.attribution().isBlank()) {
      doc.put("attribution", layer.attribution());
    }
    doc.put("scheme", "xyz");
    // Accurate zoom range matters to MapLibre clients (and the renderer): above maxzoom they
    // overzoom the last level instead of requesting tiles that do not exist.
    doc.put("minzoom", layer.effectiveMinZoom());
    doc.put("maxzoom", layer.maxZoom());
    doc.put(
        "bounds",
        info != null && info.bounds() != null && info.bounds().size() == 4
            ? info.bounds()
            : List.of(-180.0, -WEB_MERCATOR_LAT, 180.0, WEB_MERCATOR_LAT));
    doc.put("center", List.of(0.0, 0.0, 0));
    doc.put("format", ext);
    if (info != null && info.tileSize() != null) {
      doc.put("tileSize", info.tileSize());
    } else if (layer instanceof StyleLayer style) {
      doc.put("tileSize", style.tileSize());
    }
    if (info != null && info.encoding() != null) {
      // Not part of TileJSON, but some clients read it; MapLibre needs it on the style source.
      doc.put("encoding", info.encoding());
    }
    if (vector) {
      // TileJSON 3.0 requires vector_layers for vector sources. Use the upstream list when the
      // layer came from a style import; PMTiles metadata may not be readable for remote sources,
      // so otherwise emit an empty array so clients that strictly validate still accept the doc.
      doc.put(
          "vector_layers",
          info != null && info.vectorLayers() != null ? info.vectorLayers() : List.of());
    }
    return doc;
  }

  private PmtilesTileType pmtilesType(Layer layer) {
    return pmtilesManager.tileType(layer.effectiveId()).orElse(PmtilesTileType.MVT);
  }
}
