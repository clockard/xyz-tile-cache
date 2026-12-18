package org.lockard.xyztilecache.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.elevation.DemEncoding;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

class DemLayerTest {

  private final JsonMapper mapper =
      JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();

  @Test
  void xyzEncodingComesFromSourceInfo() {
    XyzLayer layer =
        TestLayers.xyzLayer(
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
            TestLayers.tileSourceInfo(null, null, "terrarium", null, null, null));
    assertThat(layer.demEncoding()).contains(DemEncoding.TERRARIUM);
    assertThat(layer.withId("u").demEncoding()).contains(DemEncoding.TERRARIUM);
  }

  @Test
  void imageryLayersAreNotDems() {
    assertThat(TestLayers.localLayer("a", "a", null, 5, 0, 0, null, null).demEncoding()).isEmpty();
    assertThat(TestLayers.pmtilesLayer("a", "a", "u", null, 5, 0, 0, null, null).demEncoding())
        .isEmpty();
  }

  @Test
  void localAndPmtilesEncodingRoundTripThroughJson() {
    Layer local = TestLayers.localLayer("dem", "dem", null, 12, 0, 0, null, null, "mapbox");
    Layer pm =
        TestLayers.pmtilesLayer(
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
    String json =
        mapper.writeValueAsString(TestLayers.localLayer("a", "a", null, 5, 0, 0, null, null));
    assertThat(json).doesNotContain("encoding").doesNotContain("demEncoding");
  }

  @Test
  void sourceResolutionRoundTripsOnEveryDemLayerType() {
    ResolutionRange range = new ResolutionRange(3, 90);
    Layer local = new LocalLayer("d", "d", null, 12, 0, 0, null, null, "terrarium", range);
    Layer pm =
        new PmtilesLayer(
            "p", "p", "https://h/a.pmtiles", null, 12, 0, 0, null, null, "mapbox", range);
    Layer xyz =
        TestLayers.xyzLayer(
            "x",
            "x",
            "https://h/{z}/{x}/{y}.png",
            null,
            15,
            0,
            0,
            null,
            null,
            null,
            null,
            new TileSourceInfo(null, null, "terrarium", null, null, null, null, range));
    for (Layer layer : List.of(local, pm, xyz)) {
      String json = mapper.writeValueAsString(layer);
      assertThat(json).contains("\"sourceResolution\":{\"min\":3.0,\"max\":90.0}");
      Layer back = mapper.readValue(json, Layer.class);
      assertThat(back.demSourceResolution()).isEqualTo(range);
      assertThat(back.withId("other").demSourceResolution()).isEqualTo(range);
    }
    assertThat(
            mapper.writeValueAsString(
                TestLayers.localLayer("a", "a", null, 5, 0, 0, null, null, "terrarium")))
        .doesNotContain("sourceResolution");
  }

  @Test
  void sourceResolutionMustBeAPositiveOrderedRange() {
    new ResolutionRange(1, 1).validate();
    for (ResolutionRange bad :
        List.of(
            new ResolutionRange(0, 5),
            new ResolutionRange(10, 5),
            new ResolutionRange(-1, 2),
            new ResolutionRange(1, Double.POSITIVE_INFINITY),
            new ResolutionRange(Double.NaN, 2))) {
      org.assertj.core.api.Assertions.assertThatThrownBy(bad::validate)
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(ResolutionRange.of(1.004)).isEqualTo(new ResolutionRange(1.0, 1.0));
  }
}
