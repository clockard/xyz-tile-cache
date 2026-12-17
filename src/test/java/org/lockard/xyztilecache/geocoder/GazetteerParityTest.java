package org.lockard.xyztilecache.geocoder;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pins what the gazetteer builders index, document by document, for the Springfield OSM fixture and
 * a set of synthetic vector tiles. Refactoring the source pipeline must not change these; intended
 * changes regenerate them with {@code -Dgeocoder.golden.write=true} (and the diff is reviewed).
 */
class GazetteerParityTest {

  static final Path GOLDEN = Path.of("src/test/resources/geocoder/golden");
  static final JsonMapper JSON =
      JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

  @TempDir Path dir;

  @Test
  void osmExtract() throws Exception {
    Path index = GeocoderTestData.buildIndex(dir);
    check("springfield-osm.json", dump(index));
  }

  @Test
  void vectorTiles() throws Exception {
    Path index = dir.resolve("index-vector");
    GeocoderTestData.buildVectorIndex(index, dir);
    check("synthetic-vector.json", dump(index));
  }

  static String dump(Path indexDir) throws Exception {
    List<Map<String, Object>> docs = new ArrayList<>();
    try (GeocoderIndex index = GeocoderIndex.open(indexDir)) {
      for (GeoPlace p : index.all()) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("key", p.key());
        d.put("class", p.cls() + "/" + p.type());
        d.put("name", p.name());
        d.put("names", p.names());
        d.put("address", p.address());
        d.put("addressType", p.addressType());
        d.put("extratags", p.extratags());
        d.put("lat", Math.round(p.lat() * 1e6) / 1e6);
        d.put("lon", Math.round(p.lon() * 1e6) / 1e6);
        d.put("rank", p.placeRank());
        d.put("importance", Math.round(p.importance() * 1e6) / 1e6);
        d.put("countryCode", p.countryCode());
        d.put("layer", p.layer());
        d.put(
            "geometry",
            p.geometry() == null
                ? null
                : p.geometry().getClass().getSimpleName() + "/" + p.geometry().pointCount());
        docs.add(d);
      }
    }
    docs.sort(Comparator.comparing(d -> (String) d.get("key")));
    return JSON.writeValueAsString(docs) + "\n";
  }

  static void check(String name, String actual) throws Exception {
    Path file = GOLDEN.resolve(name);
    if (Boolean.getBoolean("geocoder.golden.write")) {
      Files.writeString(file, actual);
    }
    assertThat(actual).isEqualTo(Files.readString(file));
  }
}
