package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/**
 * Optional TileJSON-style metadata about an XYZ source: what a MapLibre client needs to use the
 * cached tiles as a {@code vector} or {@code raster-dem} source. Filled from the upstream TileJSON
 * when a layer is created by a style import; every field may be null.
 *
 * @param minZoom lowest zoom the source has tiles for; requests below it return 404
 * @param tileSize tile edge in pixels (256 or 512)
 * @param encoding raster-dem encoding ({@code terrarium} or {@code mapbox})
 * @param scheme {@code xyz} (default) or {@code tms} (y axis flipped upstream)
 * @param bounds {@code [west, south, east, north]} in degrees
 * @param vectorLayers TileJSON {@code vector_layers}, passed through as-is
 * @param format tile file extension to use when the URL template has none that says so, e.g. {@code
 *     pbf} for a vector source at {@code https://host/{z}/{x}/{y}}
 * @param sourceResolution for an elevation source, the resolution range of the data behind it
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TileSourceInfo(
    @JsonProperty("minZoom") Integer minZoom,
    @JsonProperty("tileSize") Integer tileSize,
    @JsonProperty("encoding") String encoding,
    @JsonProperty("scheme") String scheme,
    @JsonProperty("bounds") List<Double> bounds,
    @JsonProperty("vectorLayers") List<Map<String, Object>> vectorLayers,
    @JsonProperty("format") String format,
    @JsonProperty("sourceResolution") ResolutionRange sourceResolution) {

  public TileSourceInfo {
    bounds = bounds == null ? null : List.copyOf(bounds);
    vectorLayers = vectorLayers == null ? null : List.copyOf(vectorLayers);
  }

  public TileSourceInfo(
      Integer minZoom,
      Integer tileSize,
      String encoding,
      String scheme,
      List<Double> bounds,
      List<Map<String, Object>> vectorLayers) {
    this(minZoom, tileSize, encoding, scheme, bounds, vectorLayers, null);
  }

  public TileSourceInfo(
      Integer minZoom,
      Integer tileSize,
      String encoding,
      String scheme,
      List<Double> bounds,
      List<Map<String, Object>> vectorLayers,
      String format) {
    this(minZoom, tileSize, encoding, scheme, bounds, vectorLayers, format, null);
  }

  @JsonIgnore
  public boolean isTms() {
    return "tms".equalsIgnoreCase(scheme);
  }

  /** Null when every field is null, so layers without metadata keep their old JSON shape. */
  public static TileSourceInfo orNull(
      Integer minZoom,
      Integer tileSize,
      String encoding,
      String scheme,
      List<Double> bounds,
      List<Map<String, Object>> vectorLayers) {
    return orNull(minZoom, tileSize, encoding, scheme, bounds, vectorLayers, null);
  }

  /** Null when every field is null, so layers without metadata keep their old JSON shape. */
  public static TileSourceInfo orNull(
      Integer minZoom,
      Integer tileSize,
      String encoding,
      String scheme,
      List<Double> bounds,
      List<Map<String, Object>> vectorLayers,
      String format) {
    return orNull(minZoom, tileSize, encoding, scheme, bounds, vectorLayers, format, null);
  }

  /** Null when every field is null, so layers without metadata keep their old JSON shape. */
  public static TileSourceInfo orNull(
      Integer minZoom,
      Integer tileSize,
      String encoding,
      String scheme,
      List<Double> bounds,
      List<Map<String, Object>> vectorLayers,
      String format,
      ResolutionRange sourceResolution) {
    if (minZoom == null
        && tileSize == null
        && encoding == null
        && scheme == null
        && bounds == null
        && vectorLayers == null
        && format == null
        && sourceResolution == null) {
      return null;
    }
    return new TileSourceInfo(
        minZoom, tileSize, encoding, scheme, bounds, vectorLayers, format, sourceResolution);
  }
}
