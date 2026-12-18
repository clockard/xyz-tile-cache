package org.lockard.xyztilecache;

import java.util.List;
import java.util.Map;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LocalLayer;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.model.WmtsKvpLayer;
import org.lockard.xyztilecache.model.WmtsRestLayer;
import org.lockard.xyztilecache.model.XyzLayer;

/** Test-only helpers for constructing {@link Layer} records compactly. */
public final class TestLayers {
  private TestLayers() {}

  public static XyzLayer xyz(String id, String urlTemplate) {
    return new XyzLayer(id, id, urlTemplate, null, 22, 0, 0, List.of(), List.of(), Map.of(), null);
  }

  public static WmtsRestLayer wmtsRest(String id, String urlTemplate) {
    return new WmtsRestLayer(
        id, id, urlTemplate, null, 22, 0, 0, List.of(), List.of(), Map.of(), null);
  }

  public static WmtsKvpLayer wmtsKvp(String id, String urlTemplate) {
    return new WmtsKvpLayer(
        id,
        id,
        urlTemplate,
        null,
        22,
        0,
        0,
        List.of(),
        List.of(),
        Map.of(),
        null,
        "EPSG:3857",
        "default",
        "image/png",
        false,
        null);
  }

  public static LocalLayer local(String id) {
    return new LocalLayer(id, id, null, 22, 0, 0, List.of(), List.of());
  }

  public static PmtilesLayer vectorPmtiles(String id, String urlTemplate) {
    return new PmtilesLayer(id, id, urlTemplate, null, 22, 0, 0, List.of(), List.of());
  }

  /** A {@link LayerProps} pre-populated for the simplest XYZ case used by Spring-bound tests. */
  public static LayerProps xyzProperties(String id, String urlTemplate) {
    LayerProps p = new LayerProps();
    p.setId(id);
    p.setName(id);
    p.setUrlTemplate(urlTemplate);
    return p;
  }

  /** Layers as {@code xyz.layers} entries (the layers.json format). */
  public static java.util.List<java.util.Map<String, Object>> asConfig(
      java.util.List<? extends org.lockard.xyztilecache.model.Layer> layers) {
    tools.jackson.databind.json.JsonMapper mapper =
        tools.jackson.databind.json.JsonMapper.builder().build();
    return layers.stream()
        .map(
            l ->
                mapper.convertValue(
                    l,
                    new tools.jackson.core.type.TypeReference<java.util.Map<String, Object>>() {}))
        .toList();
  }

  /** Sets {@code layers} as the configuration's {@code xyz.layers}. */
  public static void install(
      org.lockard.xyztilecache.config.XyzConfiguration configuration,
      java.util.List<? extends org.lockard.xyztilecache.model.Layer> layers) {
    configuration.setLayers(asConfig(layers));
  }
}
