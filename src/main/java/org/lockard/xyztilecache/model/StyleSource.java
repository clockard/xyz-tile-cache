package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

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
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StyleSource(
    @JsonProperty("dir") String dir,
    @JsonProperty("urlTemplate") String urlTemplate,
    @JsonProperty("attribution") String attribution,
    @JsonProperty("maxZoom") int maxZoom,
    @JsonProperty("sourceInfo") TileSourceInfo sourceInfo) {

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

  /** This source as an XYZ layer for the tile pipeline, carrying the parent's ACL. */
  public XyzLayer toTileLayer(StyleLayer parent) {
    return new XyzLayer(
        compositeId(parent.effectiveId(), dir),
        (parent.name() != null ? parent.name() : parent.effectiveId()) + " · " + dir,
        urlTemplate,
        attribution,
        maxZoom,
        0,
        0,
        parent.allowedUsers(),
        parent.allowedGroups(),
        Map.of(),
        null,
        sourceInfo);
  }
}
