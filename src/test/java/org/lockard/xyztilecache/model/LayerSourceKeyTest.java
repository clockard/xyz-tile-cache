package org.lockard.xyztilecache.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pins the rule of {@link Layer#sourceKey()}: a setting that changes the upstream request changes
 * the key (and so removes the layer's data); nothing else does. Every field of every fetched layer
 * type is listed on one side, so a new field fails this test until someone decides where it goes.
 */
class LayerSourceKeyTest {

  private static final JsonMapper JSON =
      JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();

  /** Edits that keep the data, for every type: field → another value. */
  private static final Map<String, Object> COMMON_KEEPS =
      Map.of(
          "name",
          "Renamed",
          "attribution",
          "someone else",
          "maxZoom",
          9,
          "initZoom",
          3,
          "tileExpirationMinutes",
          77,
          "allowedUsers",
          List.of("alice"),
          "allowedGroups",
          List.of("staff"),
          // Credentials, not content: see Layer.sourceKey.
          "headers",
          Map.of("X-Api-Key", "rotated"),
          // How "now" is spelled, not what is asked for.
          "timeFormat",
          "yyyy-MM-dd",
          "policy",
          Map.of("maxCacheBytes", 1000));

  /**
   * One layer type.
   *
   * @param base the layer as JSON
   * @param changesRequest field → another value, for the fields the upstream request is built from
   * @param keepsData field → another value, for every other field
   * @param fixed fields that cannot be edited (the id is the layer's identity)
   */
  record Type(
      Class<? extends Record> record,
      Map<String, Object> base,
      Map<String, Object> changesRequest,
      Map<String, Object> keepsData,
      Set<String> fixed) {
    @Override
    public String toString() {
      return record.getSimpleName();
    }
  }

  static Stream<Type> types() {
    return Stream.of(
        new Type(
            XyzLayer.class,
            Map.of(
                "id", "l", "name", "L", "sourceType", "XYZ", "urlTemplate", "http://a/{z}/{x}/{y}"),
            Map.of(
                "urlTemplate", "http://b/{z}/{x}/{y}",
                "sourceInfo.scheme", "tms",
                "sourceInfo.format", "webp"),
            plus(
                COMMON_KEEPS,
                Map.of(
                    "sourceInfo.minZoom",
                    2,
                    "sourceInfo.tileSize",
                    512,
                    "sourceInfo.encoding",
                    "terrarium",
                    "sourceInfo.bounds",
                    List.of(1.0, 2.0, 3.0, 4.0),
                    "sourceInfo.vectorLayers",
                    List.of(Map.of("id", "roads")),
                    "sourceInfo.sourceResolution",
                    Map.of("min", 10.0, "max", 30.0))),
            Set.of("id", "sourceInfo")),
        new Type(
            WmtsRestLayer.class,
            Map.of(
                "id", "l",
                "name", "L",
                "sourceType", "WMTS_REST",
                "urlTemplate", "http://a/{TileMatrix}/{TileRow}/{TileCol}"),
            Map.of("urlTemplate", "http://b/{TileMatrix}/{TileRow}/{TileCol}"),
            COMMON_KEEPS,
            Set.of("id")),
        new Type(
            WmtsKvpLayer.class,
            Map.of(
                "id", "l",
                "name", "L",
                "sourceType", "WMTS_KVP",
                "urlTemplate", "http://a/wmts",
                "wmtsLayerName", "roads"),
            Map.of(
                "urlTemplate", "http://b/wmts",
                "wmtsLayerName", "rivers",
                "wmtsTileMatrixSet", "GoogleMapsCompatible",
                "wmtsStyle", "night",
                "wmtsFormat", "image/jpeg"),
            plus(COMMON_KEEPS, Map.of("wmtsTime", true)),
            Set.of("id")),
        new Type(
            WmsLayer.class,
            Map.of(
                "id", "l",
                "name", "L",
                "sourceType", "WMS",
                "urlTemplate", "http://a/wms",
                "wmsLayers", "roads"),
            Map.of(
                "urlTemplate", "http://b/wms",
                "wmsLayers", "rivers",
                "wmsStyles", "night",
                "wmsFormat", "image/jpeg",
                "wmsVersion", "1.1.1",
                "wmsTransparent", true,
                "wmsTileSize", 512,
                "wmsExtraParams", Map.of("MAP", "/maps/other.map")),
            plus(COMMON_KEEPS, Map.of("wmsTime", true)),
            Set.of("id")));
  }

  @ParameterizedTest
  @MethodSource("types")
  void everyFieldIsOnOneSide(Type type) {
    Set<String> listed = new TreeSet<>(type.fixed());
    listed.addAll(type.changesRequest().keySet());
    listed.addAll(type.keepsData().keySet());

    Set<String> fields = new TreeSet<>(components(type.record(), ""));
    if (type.record() == XyzLayer.class) {
      fields.addAll(components(TileSourceInfo.class, "sourceInfo."));
    }
    assertThat(listed).isEqualTo(fields);
  }

  @ParameterizedTest
  @MethodSource("types")
  void aFieldTheRequestIsBuiltFromChangesTheKey(Type type) {
    Layer base = layer(type.base());
    type.changesRequest()
        .forEach(
            (field, value) ->
                assertThat(layer(with(type.base(), field, value)).sourceKey())
                    .as("%s with another %s", type, field)
                    .isNotEqualTo(base.sourceKey()));
  }

  @ParameterizedTest
  @MethodSource("types")
  void aFieldTheRequestIsBuiltFromChangesTheRequest(Type type) {
    // The other direction for the fields the key does hold: none is there without reason.
    FetchedLayer base = (FetchedLayer) layer(type.base());
    type.changesRequest()
        .forEach(
            (field, value) -> {
              FetchedLayer changed = (FetchedLayer) layer(with(type.base(), field, value));
              boolean differs =
                  !changed.buildUrl(3, 1, 2, null).equals(base.buildUrl(3, 1, 2, null))
                      || !changed.tileFileExtension().equals(base.tileFileExtension());
              assertThat(differs).as("%s: %s reaches the request", type, field).isTrue();
            });
  }

  @ParameterizedTest
  @MethodSource("types")
  void anyOtherFieldKeepsTheKey(Type type) {
    Layer base = layer(type.base());
    type.keepsData()
        .forEach(
            (field, value) -> {
              Layer changed = layer(with(type.base(), field, value));
              assertThat(changed).as("%s with another %s", type, field).isNotEqualTo(base);
              assertThat(changed.sourceKey())
                  .as("%s with another %s", type, field)
                  .isEqualTo(base.sourceKey());
            });
  }

  @ParameterizedTest
  @MethodSource("types")
  void anotherTypeChangesTheKey(Type type) {
    Layer other =
        type.record() == XyzLayer.class
            ? layer(with(type.base(), "sourceType", "WMTS_REST"))
            : layer(with(type.base(), "sourceType", "XYZ"));
    assertThat(other.sourceKey()).isNotEqualTo(layer(type.base()).sourceKey());
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private static Layer layer(Map<String, Object> json) {
    return JSON.convertValue(json, Layer.class);
  }

  /**
   * {@code base} with {@code field} set; {@code a.b} sets {@code b} inside the object {@code a}.
   */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> with(Map<String, Object> base, String field, Object value) {
    Map<String, Object> json = new HashMap<>(base);
    int dot = field.indexOf('.');
    if (dot < 0) {
      json.put(field, value);
    } else {
      Map<String, Object> inner =
          new HashMap<>((Map<String, Object>) json.getOrDefault(field.substring(0, dot), Map.of()));
      inner.put(field.substring(dot + 1), value);
      json.put(field.substring(0, dot), inner);
    }
    return json;
  }

  private static Map<String, Object> plus(Map<String, Object> a, Map<String, Object> b) {
    Map<String, Object> all = new LinkedHashMap<>(a);
    all.putAll(b);
    return all;
  }

  private static List<String> components(Class<? extends Record> record, String prefix) {
    return Arrays.stream(record.getRecordComponents())
        .map(RecordComponent::getName)
        .map(prefix::concat)
        .toList();
  }
}
