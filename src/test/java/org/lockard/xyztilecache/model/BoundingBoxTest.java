package org.lockard.xyztilecache.model;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

class BoundingBoxTest {

  private final JsonMapper mapper =
      JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();

  @Test
  void readWithoutMaxZoom_hasTheDefault() {
    BoundingBox box =
        mapper.readValue("{\"north\":1,\"south\":-1,\"east\":2,\"west\":-2}", BoundingBox.class);
    assertThat(box).isEqualTo(new BoundingBox(-2, -1, 2, 1, BoundingBox.DEFAULT_MAX_ZOOM));
  }

  @Test
  void writtenAsBefore() {
    BoundingBox box = BoundingBox.of(-2, -1, 2, 1).withMaxZoom(0);
    assertThat(mapper.readTree(mapper.writeValueAsString(box)))
        .isEqualTo(
            mapper.readTree(
                "{\"maxZoom\":0,\"north\":1.0,\"south\":-1.0,\"east\":2.0,\"west\":-2.0}"));
  }
}
