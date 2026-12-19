package org.lockard.xyztilecache.style;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerPolicy;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.model.TileSourceInfo;
import org.lockard.xyztilecache.model.XyzLayer;

/**
 * One tile source of a STYLE layer. Its tiles are cached under {@code
 * {layerId}/sources/{dir}/{z}/{x}/{y}.{ext}} through the normal tile pipeline, using the composite
 * tile-layer id {@link TileLayerId}{@code (layerId, dir)}.
 *
 * @param dir directory name under {@code sources/}: the style source name, made path-safe
 * @param urlTemplate upstream XYZ template
 * @param attribution upstream attribution
 * @param maxZoom highest zoom the upstream has tiles for (clients overzoom above it)
 * @param sourceInfo TileJSON metadata (min zoom, tile size, encoding, bounds, vector_layers, ...)
 * @param type {@code pmtiles} for a PMTiles archive ({@code urlTemplate} is the archive URL); null
 *     for an XYZ tile URL
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StyleSource(
    @JsonProperty("dir") String dir,
    @JsonProperty("urlTemplate") String urlTemplate,
    @JsonProperty("attribution") String attribution,
    @JsonProperty("maxZoom") int maxZoom,
    @JsonProperty("sourceInfo") TileSourceInfo sourceInfo,
    @JsonProperty("type") String type) {

  public static final String PMTILES = "pmtiles";

  /** An XYZ source. */
  public StyleSource(
      String dir, String urlTemplate, String attribution, int maxZoom, TileSourceInfo sourceInfo) {
    this(dir, urlTemplate, attribution, maxZoom, sourceInfo, null);
  }

  @JsonIgnore
  public boolean isPmtiles() {
    return PMTILES.equals(type);
  }

  /**
   * This source as a layer for the tile pipeline, carrying the parent's ACL and tile expiration: a
   * {@link PmtilesLayer} (served by {@code PmtilesManager}: local archives in its directory, cached
   * tiles, then the remote archive) or an {@link XyzLayer} (served by the XYZ tile cache).
   */
  public Layer toTileLayer(StyleLayer parent) {
    String id = TileLayerId.of(parent.effectiveId(), dir).toString();
    String name = (parent.name() != null ? parent.name() : parent.effectiveId()) + " · " + dir;
    if (isPmtiles()) {
      return new PmtilesLayer(
          id,
          name,
          urlTemplate,
          attribution,
          maxZoom,
          0,
          parent.tileExpirationMinutes(),
          parent.allowedUsers(),
          parent.allowedGroups(),
          null,
          null);
    }
    return new XyzLayer(
        id,
        name,
        urlTemplate,
        attribution,
        maxZoom,
        0,
        parent.tileExpirationMinutes(),
        parent.allowedUsers(),
        parent.allowedGroups(),
        Map.of(),
        null,
        sourceInfo,
        subSourcePolicy(parent.policy()));
  }

  /**
   * A sub-source keeps its style's upstream limits; disk quotas stay with the style layer, which
   * owns the {@code sources/} directories.
   */
  private static LayerPolicy subSourcePolicy(LayerPolicy policy) {
    return policy == null ? null : LayerPolicy.orNull(policy.withMaxCacheBytes(null));
  }
}
