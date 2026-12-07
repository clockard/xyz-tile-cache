package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * What a MapLibre style contains, for choosing which of its sources a STYLE layer includes.
 *
 * @param name the style's own name
 * @param sources every source of the style, in style order
 * @param layers every style layer, in drawing order
 */
public record StylePreview(
    @JsonProperty("name") String name,
    @JsonProperty("sources") List<Source> sources,
    @JsonProperty("layers") List<StyleLayerInfo> layers) {

  /**
   * One style layer (what {@code excludedLayers} lists).
   *
   * @param id style layer id
   * @param type MapLibre layer type (fill, line, symbol, background, ...)
   * @param source the source it draws from; null for {@code background}
   * @param sourceLayer the vector tile layer it draws from, if any
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record StyleLayerInfo(
      @JsonProperty("id") String id,
      @JsonProperty("type") String type,
      @JsonProperty("source") String source,
      @JsonProperty("sourceLayer") String sourceLayer) {}

  /**
   * @param name style source name (what {@code excludedSources} lists)
   * @param type MapLibre source type (vector, raster, raster-dem, geojson, image, ...)
   * @param url TileJSON / archive / tile / data URL, when the source has one
   * @param layers how many style layers draw from this source
   * @param available false when the import drops the source regardless (see {@code reason})
   * @param reason why an unavailable source is dropped
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Source(
      @JsonProperty("name") String name,
      @JsonProperty("type") String type,
      @JsonProperty("url") String url,
      @JsonProperty("layers") int layers,
      @JsonProperty("available") boolean available,
      @JsonProperty("reason") String reason) {}
}
