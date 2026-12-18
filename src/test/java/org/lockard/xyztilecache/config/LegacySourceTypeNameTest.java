package org.lockard.xyztilecache.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.LayerProps;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.PmtilesLayer;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code SourceType.PMTILES} was called {@code VECTOR_PMTILES} before raster archives were
 * supported. That name is written into every layers.json and typed into every application.yml
 * produced before the rename, so both spellings have to keep working.
 */
class LegacySourceTypeNameTest {

  private final ObjectMapper mapper =
      JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();

  // ── Configuration (xyz.layers) ───────────────────────────────────────────

  private static Layer.SourceType configured(String sourceType) {
    LayerProps props = new LayerProps();
    props.setId("l");
    props.setUrlTemplate("/tiles/basemap.pmtiles");
    props.setSourceType(sourceType);
    return props.toLayer().sourceType();
  }

  @Test
  void config_acceptsTheLegacyAndCurrentNames() {
    assertThat(configured("VECTOR_PMTILES")).isEqualTo(Layer.SourceType.PMTILES);
    assertThat(configured("PMTILES")).isEqualTo(Layer.SourceType.PMTILES);
  }

  @Test
  void config_acceptsRelaxedSpellingsFromEnvironmentVariables() {
    assertThat(configured("vector-pmtiles")).isEqualTo(Layer.SourceType.PMTILES);
    assertThat(configured("vector_pmtiles")).isEqualTo(Layer.SourceType.PMTILES);
    assertThat(configured(" pmtiles ")).isEqualTo(Layer.SourceType.PMTILES);
    assertThat(configured("wmts-kvp")).isEqualTo(Layer.SourceType.WMTS_KVP);
  }

  @Test
  void config_rejectsAnUnknownName() {
    assertThatThrownBy(() -> configured("NOT_A_SOURCE")).isInstanceOf(RuntimeException.class);
  }

  @Test
  void config_withTheLegacyNameProducesAPmtilesLayer() {
    LayerProps props = new LayerProps();
    props.setId("legacy");
    props.setName("Legacy");
    props.setSourceType("VECTOR_PMTILES");
    props.setUrlTemplate("/tiles/basemap.pmtiles");

    Layer layer = props.toLayer();

    assertThat(layer).isInstanceOf(PmtilesLayer.class);
    assertThat(layer.sourceType()).isEqualTo(Layer.SourceType.PMTILES);
  }

  // ── layers.json ───────────────────────────────────────────────────────────

  @Test
  void layerWrittenWithTheLegacyName_stillDeserialises() throws Exception {
    String legacyJson =
        """
        {
          "id": "basemap",
          "name": "Basemap",
          "sourceType": "VECTOR_PMTILES",
          "urlTemplate": "/tiles/basemap.pmtiles",
          "maxZoom": 15,
          "initZoom": 0,
          "tileExpirationMinutes": 0,
          "allowedUsers": [],
          "allowedGroups": []
        }
        """;

    Layer layer = mapper.readValue(legacyJson, Layer.class);

    assertThat(layer).isInstanceOf(PmtilesLayer.class);
    assertThat(layer.effectiveId()).isEqualTo("basemap");
    assertThat(layer.sourceType()).isEqualTo(Layer.SourceType.PMTILES);
  }

  @Test
  void layerWrittenWithTheCurrentName_deserialises() throws Exception {
    String json =
        """
        {
          "id": "basemap",
          "name": "Basemap",
          "sourceType": "PMTILES",
          "urlTemplate": "/tiles/basemap.pmtiles",
          "maxZoom": 15,
          "initZoom": 0,
          "tileExpirationMinutes": 0,
          "allowedUsers": [],
          "allowedGroups": []
        }
        """;

    assertThat(mapper.readValue(json, Layer.class)).isInstanceOf(PmtilesLayer.class);
  }

  @Test
  void layersAreWrittenBackUnderTheCurrentName() throws Exception {
    Layer layer =
        mapper.readValue(
            """
            { "id": "basemap", "name": "Basemap", "sourceType": "VECTOR_PMTILES",
              "urlTemplate": "/tiles/basemap.pmtiles", "maxZoom": 15, "initZoom": 0,
              "tileExpirationMinutes": 0, "allowedUsers": [], "allowedGroups": [] }
            """,
            Layer.class);

    // Reading a legacy file and writing it back migrates the spelling in place.
    assertThat(mapper.writeValueAsString(layer)).contains("\"sourceType\":\"PMTILES\"");
  }

  @Test
  void aLegacyLayerRoundTripsThroughSerialisation() throws Exception {
    Layer original =
        mapper.readValue(
            """
            { "id": "basemap", "name": "Basemap", "sourceType": "VECTOR_PMTILES",
              "urlTemplate": "/tiles/basemap.pmtiles", "maxZoom": 15, "initZoom": 0,
              "tileExpirationMinutes": 0, "allowedUsers": [], "allowedGroups": [] }
            """,
            Layer.class);

    Layer reread = mapper.readValue(mapper.writeValueAsString(original), Layer.class);

    assertThat(reread).isEqualTo(original);
  }
}
