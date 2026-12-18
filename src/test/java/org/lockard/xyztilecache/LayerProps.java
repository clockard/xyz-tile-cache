package org.lockard.xyztilecache;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.lockard.xyztilecache.config.LayerConfig;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerPolicy;
import org.lockard.xyztilecache.model.ResolutionRange;
import org.lockard.xyztilecache.model.TileSourceInfo;
import tools.jackson.databind.json.JsonMapper;

/**
 * One {@code xyz.layers} entry for tests: a map in the layers.json format with setters, usable as a
 * {@code @DynamicPropertySource} value ({@code List<LayerProps>}) or turned into a {@link Layer}.
 */
public class LayerProps extends LinkedHashMap<String, Object> {

  private static final JsonMapper MAPPER =
      JsonMapper.builder()
          .disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
          .build();

  public Layer toLayer() {
    return LayerConfig.parse(List.of(this), MAPPER).getFirst();
  }

  public String getId() {
    return (String) get("id");
  }

  public String getName() {
    return (String) get("name");
  }

  public void setSourceType(Layer.SourceType v) {
    put("sourceType", v.name());
  }

  public void setSourceType(String v) {
    put("sourceType", v);
  }

  public void setId(String v) {
    put("id", v);
  }

  public void setName(String v) {
    put("name", v);
  }

  public void setUrlTemplate(String v) {
    put("urlTemplate", v);
  }

  public void setAttribution(String v) {
    put("attribution", v);
  }

  public void setMaxZoom(int v) {
    put("maxZoom", v);
  }

  public void setMinZoom(Integer v) {
    put("minZoom", v);
  }

  public void setInitZoom(int v) {
    put("initZoom", v);
  }

  public void setTileExpirationMinutes(int v) {
    put("tileExpirationMinutes", v);
  }

  public void setAllowedUsers(List<String> v) {
    put("allowedUsers", v);
  }

  public void setAllowedGroups(List<String> v) {
    put("allowedGroups", v);
  }

  public void setHeaders(Map<String, String> v) {
    put("headers", v);
  }

  public void setTimeFormat(String v) {
    put("timeFormat", v);
  }

  public void setEncoding(String v) {
    put("encoding", v);
  }

  public void setTileSize(Integer v) {
    put("tileSize", v);
  }

  public void setScheme(String v) {
    put("scheme", v);
  }

  public void setSourceResolution(ResolutionRange v) {
    put("sourceResolution", v);
  }

  public void setSourceInfo(TileSourceInfo v) {
    put("sourceInfo", v);
  }

  public void setPolicy(LayerPolicy v) {
    put("policy", v);
  }

  public void setFormat(String v) {
    put("format", v);
  }

  public void setScale(int v) {
    put("scale", v);
  }

  public void setStyles(Map<String, String> v) {
    put("styles", v);
  }

  public void setExcludedSources(List<String> v) {
    put("excludedSources", v);
  }

  public void setExcludedLayers(List<String> v) {
    put("excludedLayers", v);
  }

  public void setWmtsLayerName(String v) {
    put("wmtsLayerName", v);
  }

  public void setWmtsTileMatrixSet(String v) {
    put("wmtsTileMatrixSet", v);
  }

  public void setWmtsStyle(String v) {
    put("wmtsStyle", v);
  }

  public void setWmtsFormat(String v) {
    put("wmtsFormat", v);
  }

  public void setWmtsTime(boolean v) {
    put("wmtsTime", v);
  }

  public void setWmsLayers(String v) {
    put("wmsLayers", v);
  }

  public void setWmsStyles(String v) {
    put("wmsStyles", v);
  }

  public void setWmsFormat(String v) {
    put("wmsFormat", v);
  }

  public void setWmsVersion(String v) {
    put("wmsVersion", v);
  }

  public void setWmsTransparent(boolean v) {
    put("wmsTransparent", v);
  }

  public void setWmsTileSize(int v) {
    put("wmsTileSize", v);
  }

  public void setWmsTime(boolean v) {
    put("wmsTime", v);
  }

  public void setWmsExtraParams(Map<String, String> v) {
    put("wmsExtraParams", v);
  }
}
