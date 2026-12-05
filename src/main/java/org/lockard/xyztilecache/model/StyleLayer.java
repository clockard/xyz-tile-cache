package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Set;

/**
 * A MapLibre style, served as raster tiles. {@code urlTemplate} is the style's URL (variants go in
 * its query, e.g. {@code ...style.json?view=topo}). On creation the style, its glyphs, sprites and
 * data are stored in the layer's directory and every tile source of the style becomes a sub-source
 * cached under {@code {layerId}/sources/{source}/}. Each tile request is drawn on demand by the
 * renderer sidecar from those cached files; the rendered images themselves are never stored.
 *
 * @param format rendered tile format: {@code png} (default), {@code webp} or {@code jpg}
 * @param tileSize rendered tile edge in CSS pixels, 256 (default) or 512
 * @param scale pixel ratio, 1 (default) or 2 for high-DPI tiles
 * @param excludedSources style source names left out of this layer: dropped on import together with
 *     every style layer that draws from them, so they are neither fetched nor drawn
 * @param excludedLayers style layer ids left out when the style is served (and rendered), e.g. a
 *     {@code background} or land fill to leave land transparent; changing it needs no re-import
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StyleLayer(
    @JsonProperty("id") String id,
    @JsonProperty("name") String name,
    @JsonProperty("urlTemplate") String urlTemplate,
    @JsonProperty("format") String format,
    @JsonProperty("tileSize") int tileSize,
    @JsonProperty("scale") int scale,
    @JsonProperty("attribution") String attribution,
    @JsonProperty("maxZoom") int maxZoom,
    @JsonProperty("initZoom") int initZoom,
    @JsonProperty("tileExpirationMinutes") int tileExpirationMinutes,
    @JsonProperty("allowedUsers") List<String> allowedUsers,
    @JsonProperty("allowedGroups") List<String> allowedGroups,
    @JsonProperty("excludedSources") List<String> excludedSources,
    @JsonProperty("excludedLayers") List<String> excludedLayers)
    implements Layer {
  // Every component is annotated explicitly: Jackson 3 links a record component to its
  // @JsonIgnore'd legacy alias getter in Layer (getId() etc.) and would drop it on read.

  private static final Set<String> FORMATS = Set.of("png", "webp", "jpg");

  public StyleLayer {
    if (format == null || format.isBlank()) format = "png";
    if (format.equals("jpeg")) format = "jpg";
    if (!FORMATS.contains(format)) {
      throw new IllegalArgumentException("Style layer format must be png, webp or jpg.");
    }
    if (tileSize <= 0) tileSize = 256;
    if (tileSize != 256 && tileSize != 512) {
      throw new IllegalArgumentException("Style layer tileSize must be 256 or 512.");
    }
    if (scale <= 0) scale = 1;
    if (scale > 2) {
      throw new IllegalArgumentException("Style layer scale must be 1 or 2.");
    }
    if (maxZoom <= 0) maxZoom = 22;
    allowedUsers = allowedUsers == null ? List.of() : List.copyOf(allowedUsers);
    allowedGroups = allowedGroups == null ? List.of() : List.copyOf(allowedGroups);
    excludedSources = excludedSources == null ? List.of() : List.copyOf(excludedSources);
    excludedLayers = excludedLayers == null ? List.of() : List.copyOf(excludedLayers);
  }

  /** A layer that excludes the given sources and no style layers. */
  public StyleLayer(
      String id,
      String name,
      String urlTemplate,
      String format,
      int tileSize,
      int scale,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      List<String> excludedSources) {
    this(
        id,
        name,
        urlTemplate,
        format,
        tileSize,
        scale,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        excludedSources,
        null);
  }

  /** A layer that includes every source of its style. */
  public StyleLayer(
      String id,
      String name,
      String urlTemplate,
      String format,
      int tileSize,
      int scale,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups) {
    this(
        id,
        name,
        urlTemplate,
        format,
        tileSize,
        scale,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        null,
        null);
  }

  /** True when this layer's style must be re-imported to become {@code other}. */
  public boolean sameStyleAs(StyleLayer other) {
    return java.util.Objects.equals(urlTemplate, other.urlTemplate)
        && new java.util.HashSet<>(excludedSources)
            .equals(new java.util.HashSet<>(other.excludedSources));
  }

  @Override
  public SourceType sourceType() {
    return SourceType.STYLE;
  }

  @Override
  public String tileFileExtension() {
    return format;
  }

  @Override
  public StyleLayer withId(String newId) {
    return new StyleLayer(
        newId,
        name,
        urlTemplate,
        format,
        tileSize,
        scale,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        excludedSources,
        excludedLayers);
  }
}
