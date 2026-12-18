package org.lockard.xyztilecache.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.lockard.xyztilecache.model.Layer;
import tools.jackson.databind.ObjectMapper;

/**
 * Turns {@code xyz.layers} entries into {@link Layer}s. The entries use the layers.json format, so
 * the records (and their defaults) are the one layer model for both. Two configuration conveniences
 * are kept: kebab-case keys ({@code url-template}) and, for XYZ layers, the TileJSON fields ({@code
 * minZoom}, {@code tileSize}, {@code encoding}, {@code scheme}, {@code sourceResolution}) written
 * next to the layer instead of under {@code sourceInfo}.
 */
public final class LayerConfig {

  private static final List<String> XYZ_SOURCE_INFO_KEYS =
      List.of("minZoom", "tileSize", "encoding", "scheme", "sourceResolution");

  private LayerConfig() {}

  public static List<Layer> parse(List<Map<String, Object>> entries, ObjectMapper mapper) {
    List<Layer> layers = new ArrayList<>();
    for (Map<String, Object> entry : entries) {
      layers.add(mapper.convertValue(normalize(entry), Layer.class));
    }
    return layers;
  }

  static Map<String, Object> normalize(Map<String, ?> raw) {
    Map<String, Object> layer = new LinkedHashMap<>();
    raw.forEach((k, v) -> layer.put(camelCase(k), plain(v)));
    Object type = layer.get("sourceType");
    String sourceType =
        type == null ? "XYZ" : type.toString().trim().replace('-', '_').toUpperCase(Locale.ROOT);
    if (!sourceType.equals("VECTOR_PMTILES")) {
      Layer.SourceType.valueOf(sourceType); // unknown names fail startup, not fall back to XYZ
    }
    layer.put("sourceType", sourceType);
    if (sourceType.equals("WMS")) {
      layer.putIfAbsent("wmsTransparent", true);
    }
    if (sourceType.equals("XYZ") && !layer.containsKey("sourceInfo")) {
      Map<String, Object> info = new LinkedHashMap<>();
      for (String key : XYZ_SOURCE_INFO_KEYS) {
        Object value = layer.remove(key);
        if (value != null) info.put(key, value);
      }
      if (!info.isEmpty()) layer.put("sourceInfo", info);
    }
    return layer;
  }

  /**
   * Configuration binding hands nested lists over as maps keyed {@code 0}, {@code 1}, ...; turn
   * those back into lists.
   */
  private static Object plain(Object value) {
    if (value instanceof Map<?, ?> map) {
      if (!map.isEmpty() && map.keySet().stream().allMatch(k -> k.toString().matches("\\d+"))) {
        TreeMap<Integer, Object> byIndex = new TreeMap<>();
        map.forEach((k, v) -> byIndex.put(Integer.parseInt(k.toString()), plain(v)));
        return new ArrayList<>(byIndex.values());
      }
      Map<String, Object> copy = new LinkedHashMap<>();
      map.forEach((k, v) -> copy.put(k.toString(), plain(v)));
      return copy;
    }
    if (value instanceof List<?> list) {
      return list.stream().map(LayerConfig::plain).toList();
    }
    return value;
  }

  private static String camelCase(String key) {
    StringBuilder out = new StringBuilder();
    boolean upper = false;
    for (char c : key.toCharArray()) {
      if (c == '-' || c == '_') {
        upper = true;
      } else {
        out.append(upper ? Character.toUpperCase(c) : c);
        upper = false;
      }
    }
    return out.toString();
  }
}
