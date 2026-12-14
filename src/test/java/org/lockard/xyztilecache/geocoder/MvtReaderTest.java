package org.lockard.xyztilecache.geocoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MvtReaderTest {

  @Test
  void decodesLayersFeaturesTagsAndGeometry() throws Exception {
    byte[] tile =
        new MvtTestWriter()
            .add(
                "pois",
                new MvtTestWriter.Feature(
                    7,
                    MvtReader.POINT,
                    Map.of("name", "Cafe", "kind", "cafe", "rank", 3L),
                    List.<int[][]>of(new int[][] {{10, 20}})))
            .add(
                "roads",
                new MvtTestWriter.Feature(
                    0,
                    MvtReader.LINESTRING,
                    Map.of("name", "Main Street"),
                    List.<int[][]>of(new int[][] {{0, 0}, {100, 0}, {100, 50}})))
            .add(
                "water",
                new MvtTestWriter.Feature(
                    0,
                    MvtReader.POLYGON,
                    Map.of("name", "Lake"),
                    List.<int[][]>of(new int[][] {{0, 0}, {10, 0}, {10, 10}, {0, 10}})))
            .bytes();
    List<MvtReader.Layer> layers = MvtReader.read(tile);
    assertThat(layers).extracting(MvtReader.Layer::name).containsExactly("pois", "roads", "water");
    MvtReader.Feature poi = layers.get(0).features().getFirst();
    assertThat(poi.id()).isEqualTo(7);
    assertThat(poi.tags())
        .containsEntry("name", "Cafe")
        .containsEntry("kind", "cafe")
        .containsEntry("rank", 3L);
    assertThat(poi.parts().getFirst()[0]).containsExactly(10, 20);
    MvtReader.Feature road = layers.get(1).features().getFirst();
    assertThat(road.parts().getFirst()).hasDimensions(3, 2);
    assertThat(road.parts().getFirst()[2]).containsExactly(100, 50);
    MvtReader.Feature lake = layers.get(2).features().getFirst();
    int[][] ring = lake.parts().getFirst();
    assertThat(ring).hasNumberOfRows(5); // closed
    assertThat(ring[4]).containsExactly(0, 0);
    assertThat(layers.get(2).extent()).isEqualTo(4096);
  }

  @Test
  void truncatedTileFails() {
    byte[] tile =
        new MvtTestWriter()
            .add(
                "x",
                new MvtTestWriter.Feature(
                    1,
                    MvtReader.POINT,
                    Map.of("name", "a"),
                    List.<int[][]>of(new int[][] {{1, 1}})))
            .bytes();
    byte[] cut = java.util.Arrays.copyOf(tile, tile.length - 3);
    assertThatThrownBy(() -> MvtReader.read(cut)).isInstanceOf(IOException.class);
  }

  @Test
  void vectorSchemaMapsProtomapsAndOpenMapTiles() {
    assertThat(
            VectorSchema.tags(
                "places", Map.of("kind", "locality", "kind_detail", "village", "name", "X")))
        .containsEntry("place", "village");
    assertThat(VectorSchema.tags("pois", Map.of("kind", "supermarket", "name", "Shop")))
        .containsEntry("shop", "supermarket");
    assertThat(VectorSchema.tags("roads", Map.of("kind", "major_road", "name", "A1")))
        .containsEntry("highway", "primary");
    assertThat(
            VectorSchema.tags(
                "poi",
                Map.of(
                    "class", "lodging", "subclass", "hotel", "name", "Inn", "name_de", "Gasthof")))
        .containsEntry("tourism", "hotel")
        .containsEntry("name:de", "Gasthof");
    assertThat(VectorSchema.tags("transportation_name", Map.of("class", "minor", "name", "Elm St")))
        .containsEntry("highway", "residential");
    assertThat(VectorSchema.tags("housenumber", Map.of("housenumber", "12")))
        .containsEntry("addr:housenumber", "12");
    assertThat(
            VectorSchema.tags(
                "place", Map.of("class", "country", "iso_a2", "FD", "name", "Freedonia")))
        .containsEntry("place", "country")
        .containsEntry("ISO3166-1", "FD");
    assertThat(VectorSchema.tags("roads", Map.of("kind", "minor_road"))).isNull(); // unnamed
    assertThat(VectorSchema.tags("boundaries", Map.of("name", "X"))).isNull();
  }
}
