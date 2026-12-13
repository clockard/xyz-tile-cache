package org.lockard.xyztilecache.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.elevation.DemEncoding;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

class DemLayerTest {

  private final JsonMapper mapper =
      JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();

  @Test
  void xyzEncodingComesFromSourceInfo() {
    XyzLayer layer =
        new XyzLayer(
            "t",
            "t",
            "https://x/{z}/{x}/{y}.png",
            null,
            15,
            0,
            0,
            List.of(),
            List.of(),
            Map.of(),
            null,
            new TileSourceInfo(null, null, "terrarium", null, null, null));
    assertThat(layer.demEncoding()).contains(DemEncoding.TERRARIUM);
    assertThat(layer.withId("u").demEncoding()).contains(DemEncoding.TERRARIUM);
  }

  @Test
  void imageryLayersAreNotDems() {
    assertThat(new LocalLayer("a", "a", null, 5, 0, 0, null, null).demEncoding()).isEmpty();
    assertThat(new PmtilesLayer("a", "a", "u", null, 5, 0, 0, null, null).demEncoding()).isEmpty();
  }

  @Test
  void localAndPmtilesEncodingRoundTripThroughJson() {
    Layer local = new LocalLayer("dem", "dem", null, 12, 0, 0, null, null, "mapbox");
    Layer pm =
        new PmtilesLayer(
            "pm", "pm", "https://h/a.pmtiles", null, 12, 0, 0, null, null, "terrarium");
    for (Layer layer : List.of(local, pm)) {
      String json = mapper.writeValueAsString(layer);
      assertThat(json).contains("\"encoding\"");
      Layer back = mapper.readValue(json, Layer.class);
      assertThat(back).isEqualTo(layer);
      assertThat(back.withId("x").demEncodingName()).isEqualTo(layer.demEncodingName());
    }
  }

  @Test
  void encodingOmittedFromJsonWhenAbsent() {
    String json = mapper.writeValueAsString(new LocalLayer("a", "a", null, 5, 0, 0, null, null));
    assertThat(json).doesNotContain("encoding").doesNotContain("demEncoding");
  }
}
