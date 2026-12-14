package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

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
 * @param styles named variants of the style, picked per tile request with {@code ?style=name}: name
 *     → style URL, absolute or relative to {@code urlTemplate} (e.g. {@code "?view=topo"}).
 *     Variants share the layer's cached tile sources, fonts and sprites where they are the same.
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
    @JsonProperty("excludedLayers") List<String> excludedLayers,
    @JsonProperty("styles") @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> styles,
    @JsonProperty("policy") LayerPolicy policy)
    implements Layer {
  // Every component is annotated explicitly: Jackson 3 links a record component to its
  // @JsonIgnore'd legacy alias getter in Layer (getId() etc.) and would drop it on read.

  private static final Set<String> FORMATS = Set.of("png", "webp", "jpg");
  private static final Pattern STYLE_NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");

  /** True when {@code name} may name a style variant (or a PMTiles flavor) in {@code ?style=}. */
  public static boolean isValidStyleName(String name) {
    return name != null && STYLE_NAME.matcher(name).matches();
  }

  public StyleLayer {
    policy = LayerPolicy.orNull(policy);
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
    if (styles == null) styles = Map.of();
    for (var e : styles.entrySet()) {
      if (!isValidStyleName(e.getKey()) || e.getKey().equals("default")) {
        throw new IllegalArgumentException(
            "Style name '"
                + e.getKey()
                + "' must be 1-32 lowercase letters, digits, '-' or '_' and not 'default'.");
      }
      if (e.getValue() == null || e.getValue().isBlank()) {
        throw new IllegalArgumentException("Style '" + e.getKey() + "' needs a URL.");
      }
    }
    styles = Collections.unmodifiableMap(new TreeMap<>(styles));
  }

  /** Layer without a {@link LayerPolicy}. */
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
      List<String> excludedSources,
      List<String> excludedLayers,
      Map<String, String> styles) {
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
        excludedLayers,
        styles,
        null);
  }

  /** As the canonical constructor, without named styles. */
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
      List<String> excludedSources,
      List<String> excludedLayers) {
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
        excludedLayers,
        null);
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
            .equals(new java.util.HashSet<>(other.excludedSources))
        && styles.equals(other.styles);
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
        excludedLayers,
        styles,
        policy);
  }
}
