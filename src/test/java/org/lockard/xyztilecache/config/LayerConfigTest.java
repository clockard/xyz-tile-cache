package org.lockard.xyztilecache.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.WmsLayer;
import org.lockard.xyztilecache.model.XyzLayer;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

class LayerConfigTest {

  private final JsonMapper mapper =
      JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();

  private Layer parse(Map<String, Object> entry) {
    return LayerConfig.parse(List.of(entry), mapper).getFirst();
  }

  @Test
  void kebabCaseKeysAndBoundListsAreAccepted() {
    Layer layer =
        parse(
            Map.of(
                "id", "osm",
                "url-template", "https://t/{z}/{x}/{y}.png",
                "allowed-users", Map.of("0", "alice", "1", "bob")));
    assertThat(layer.urlTemplate()).isEqualTo("https://t/{z}/{x}/{y}.png");
    assertThat(layer.allowedUsers()).containsExactly("alice", "bob");
  }

  @Test
  void xyzTileJsonFieldsMayBeWrittenNextToTheLayer() {
    XyzLayer layer =
        (XyzLayer)
            parse(
                Map.of(
                    "id", "dem",
                    "urlTemplate", "https://t/{z}/{x}/{y}.png",
                    "encoding", "terrarium",
                    "tileSize", "512"));
    assertThat(layer.sourceInfo().encoding()).isEqualTo("terrarium");
    assertThat(layer.sourceInfo().tileSize()).isEqualTo(512);
    assertThat(layer.demEncoding()).isPresent();
  }

  @Test
  void configuredWmsLayersAreTransparentByDefault() {
    WmsLayer layer =
        (WmsLayer) parse(Map.of("id", "w", "sourceType", "wms", "urlTemplate", "https://w/wms"));
    assertThat(layer.wmsTransparent()).isTrue();
  }
}
