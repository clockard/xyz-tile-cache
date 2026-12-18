package org.lockard.xyztilecache.style;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerPolicy;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileSourceInfo;
import org.lockard.xyztilecache.model.XyzLayer;

/**
 * One tile source of a STYLE layer. Its tiles are cached under {@code
 * {layerId}/sources/{dir}/{z}/{x}/{y}.{ext}} through the normal tile pipeline, using the composite
 * tile-layer id {@code {layerId}/sources/{dir}} (see {@link #compositeId}).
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

  /** The configured layer that owns a tile-layer id: the STYLE layer for a sub-source. */
  public static String ownerId(String tileLayerId) {
    return parseCompositeId(tileLayerId).map(p -> p[0]).orElse(tileLayerId);
  }

  /** Separator between the STYLE layer id and the sub-source directory in a composite id. */
  public static final String SEPARATOR = "/sources/";

  /** Path-safe directory names (never empty, no dots-only names). */
  public static final Pattern SAFE_DIR = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

  public static String compositeId(String layerId, String dir) {
    return layerId + SEPARATOR + dir;
  }

  /** {@code [layerId, dir]} for a composite id; empty for a plain layer id. */
  public static Optional<String[]> parseCompositeId(String id) {
    if (id == null) return Optional.empty();
    int i = id.indexOf(SEPARATOR);
    if (i <= 0) return Optional.empty();
    String dir = id.substring(i + SEPARATOR.length());
    return SAFE_DIR.matcher(dir).matches()
        ? Optional.of(new String[] {id.substring(0, i), dir})
        : Optional.empty();
  }

  /**
   * This source as a layer for the tile pipeline, carrying the parent's ACL and tile expiration: a
   * {@link PmtilesLayer} (served by {@code PmtilesManager}: local archives in its directory, cached
   * tiles, then the remote archive) or an {@link XyzLayer} (served by the XYZ tile cache).
   */
  public Layer toTileLayer(StyleLayer parent) {
    String id = compositeId(parent.effectiveId(), dir);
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
