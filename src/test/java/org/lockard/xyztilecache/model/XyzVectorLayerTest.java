package org.lockard.xyztilecache.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.TestLayers;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

class XyzVectorLayerTest {

  private static final JsonMapper MAPPER =
      JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();

  private static XyzLayer layer(String url, TileSourceInfo info) {
    return TestLayers.xyzLayer(
        "v", "v", url, null, 15, 0, 0, List.of(), List.of(), Map.of(), null, info);
  }

  @Test
  void pbfAndMvtTemplates_areVectorWithPbfExtension() {
    assertThat(layer("https://x/{z}/{x}/{y}.pbf", null).tileFileExtension()).isEqualTo("pbf");
    assertThat(layer("https://x/{z}/{x}/{y}.mvt?key=1", null).tileFileExtension()).isEqualTo("pbf");
    assertThat(layer("https://x/{z}/{x}/{y}.pbf", null).isVectorTiles()).isTrue();
    assertThat(layer("https://x/{z}/{x}/{y}.webp", null).isVectorTiles()).isFalse();
  }

  @Test
  void minZoom_comesFromSourceInfo() {
    assertThat(layer("u.pbf", null).effectiveMinZoom()).isZero();
    var info = TestLayers.tileSourceInfo(4, null, null, null, null, null);
    assertThat(layer("u.pbf", info).effectiveMinZoom()).isEqualTo(4);
  }

  @Test
  void tmsScheme_flipsYInUpstreamUrl() {
    var info = TestLayers.tileSourceInfo(null, null, null, "tms", null, null);
    // z=3: 8 rows, so XYZ y=1 is TMS y=6.
    assertThat(layer("https://x/{z}/{x}/{y}.pbf", info).buildUrl(3, 2, 1, null))
        .isEqualTo("https://x/3/2/6.pbf");
  }

  @Test
  void json_roundTripsSourceInfo() throws Exception {
    var info =
        TestLayers.tileSourceInfo(
            4,
            512,
            "terrarium",
            null,
            List.of(-180.0, -85.0, 180.0, 85.0),
            List.of(Map.of("id", "contours", "fields", Map.of("depth_m", "Number"))));
    String json = MAPPER.writeValueAsString(layer("https://x/{z}/{x}/{y}.webp", info));
    Layer read = MAPPER.readValue(json, Layer.class);
    assertThat(read).isInstanceOf(XyzLayer.class);
    assertThat(((XyzLayer) read).sourceInfo()).isEqualTo(info);
    assertThat(json).doesNotContain("\"scheme\"");
  }

  @Test
  void json_withoutSourceInfo_keepsOldShape() throws Exception {
    String json = MAPPER.writeValueAsString(layer("https://x/{z}/{x}/{y}.png", null));
    assertThat(json).doesNotContain("sourceInfo");
    assertThat(((XyzLayer) MAPPER.readValue(json, Layer.class)).sourceInfo()).isNull();
  }

  @Test
  void orNull_returnsNullWhenEmpty() {
    assertThat(TileSourceInfo.orNull(null, null, null, null, null, null, null, null)).isNull();
    assertThat(TileSourceInfo.orNull(null, 512, null, null, null, null, null, null)).isNotNull();
  }
}
