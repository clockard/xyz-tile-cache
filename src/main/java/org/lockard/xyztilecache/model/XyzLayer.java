package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * XYZ layer: {@code https://example.com/{z}/{x}/{y}.png}-style templated URL. Holds raster tiles
 * (png/jpg/webp/gif, including raster-dem) or raw vector tiles ({@code .pbf}/{@code .mvt}), as the
 * template's extension says. {@code sourceInfo} carries optional TileJSON metadata.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record XyzLayer(
    @JsonProperty("id") String id,
    @JsonProperty("name") String name,
    @JsonProperty("urlTemplate") String urlTemplate,
    @JsonProperty("attribution") String attribution,
    @JsonProperty("maxZoom") int maxZoom,
    @JsonProperty("initZoom") int initZoom,
    @JsonProperty("tileExpirationMinutes") int tileExpirationMinutes,
    @JsonProperty("allowedUsers") List<String> allowedUsers,
    @JsonProperty("allowedGroups") List<String> allowedGroups,
    @JsonProperty("headers") Map<String, String> headers,
    @JsonProperty("timeFormat") String timeFormat,
    @JsonProperty("sourceInfo") TileSourceInfo sourceInfo,
    @JsonProperty("policy") LayerPolicy policy)
    implements Layer {
  // Every component is annotated explicitly: Jackson 3 links a record component to its
  // @JsonIgnore'd legacy alias getter in Layer (getId() etc.) and would drop it on read.

  public XyzLayer {
    policy = LayerPolicy.orNull(policy);
    // JSON API callers may omit maxZoom (primitive default 0), which would 404 every z>0 tile.
    if (maxZoom <= 0) maxZoom = 22;
    if (timeFormat == null || timeFormat.isBlank()) timeFormat = "yyyy-MM-dd'T'HH:mm:ss'Z'";
    allowedUsers = allowedUsers == null ? List.of() : List.copyOf(allowedUsers);
    allowedGroups = allowedGroups == null ? List.of() : List.copyOf(allowedGroups);
    headers = headers == null ? Map.of() : Map.copyOf(headers);
  }

  /** Layer without a {@link LayerPolicy}. */
  public XyzLayer(
      String id,
      String name,
      String urlTemplate,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      Map<String, String> headers,
      String timeFormat,
      TileSourceInfo sourceInfo) {
    this(
        id,
        name,
        urlTemplate,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        headers,
        timeFormat,
        sourceInfo,
        null);
  }

  /** Layer without TileJSON metadata (the shape used before vector XYZ sources). */
  public XyzLayer(
      String id,
      String name,
      String urlTemplate,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      Map<String, String> headers,
      String timeFormat) {
    this(
        id,
        name,
        urlTemplate,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        headers,
        timeFormat,
        null);
  }

  @Override
  public boolean isVectorTiles() {
    return "pbf".equals(tileFileExtension());
  }

  @Override
  public int effectiveMinZoom() {
    return sourceInfo != null && sourceInfo.minZoom() != null ? sourceInfo.minZoom() : 0;
  }

  @Override
  public String demEncodingName() {
    return sourceInfo == null ? null : sourceInfo.encoding();
  }

  @Override
  public ResolutionRange demSourceResolution() {
    return sourceInfo == null ? null : sourceInfo.sourceResolution();
  }

  @Override
  public SourceType sourceType() {
    return SourceType.XYZ;
  }

  @Override
  public String tileFileExtension() {
    if (sourceInfo != null && sourceInfo.format() != null) {
      return sourceInfo.format();
    }
    return UrlExtensions.fromUrl(urlTemplate);
  }

  @Override
  public XyzLayer withId(String newId) {
    return new XyzLayer(
        newId,
        name,
        urlTemplate,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        headers,
        timeFormat,
        sourceInfo,
        policy);
  }

  /** Builds the upstream tile URL by substituting z/x/y/time. {@code y} is always XYZ order. */
  public String buildUrl(int z, int x, int y, String timeString) {
    long upstreamY = sourceInfo != null && sourceInfo.isTms() ? (1L << z) - 1 - y : y;
    String url =
        urlTemplate
            .replace("{x}", String.valueOf(x))
            .replace("{y}", String.valueOf(upstreamY))
            .replace("{z}", String.valueOf(z));
    if (doesUrlHaveTime() && timeString != null) {
      url = url.replace("{time}", timeString);
    }
    return url;
  }

  /** Tile file extension implied by a URL template ({@code png} when it says nothing). */
  public static String extensionOf(String urlTemplate) {
    return UrlExtensions.fromUrl(urlTemplate);
  }

  /**
   * Shared URL-extension sniffing used by XyzLayer/LocalLayer. Public to keep both records small.
   */
  static final class UrlExtensions {
    private UrlExtensions() {}

    static String fromUrl(String url) {
      if (url == null) return "png";
      String s = url.toLowerCase(Locale.ROOT);
      int q = s.indexOf('?');
      if (q >= 0) s = s.substring(0, q);
      int dot = s.lastIndexOf('.');
      if (dot < 0) return "png";
      String ext = s.substring(dot + 1);
      return switch (ext) {
        case "jpg", "jpeg" -> "jpg";
        case "webp" -> "webp";
        case "gif" -> "gif";
        case "png" -> "png";
        case "pbf", "mvt" -> "pbf";
        default -> "png";
      };
    }
  }

  @Override
  public List<Object> sourceKey() {
    String scheme = sourceInfo == null ? null : sourceInfo.scheme();
    String format = sourceInfo == null ? null : sourceInfo.format();
    return java.util.Arrays.asList(sourceType(), urlTemplate, scheme, format);
  }
}
