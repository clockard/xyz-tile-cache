package org.lockard.xyztilecache.geocoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Builds the Springfield gazetteer with the real {@code ogr2ogr} and the bundled osmconf.ini.
 * Skipped unless GDAL is installed (it is in the Docker image, not on CI runners); {@code
 * -Dxyz.test.ogr2ogr=...} points it at another executable.
 */
class PbfGazetteerBuilderGdalTest {

  @TempDir Path dir;

  static String ogr2ogr() {
    return System.getProperty("xyz.test.ogr2ogr", "ogr2ogr");
  }

  static boolean gdalAvailable() {
    try {
      Process p = new ProcessBuilder(ogr2ogr(), "--version").redirectErrorStream(true).start();
      p.getInputStream().readAllBytes();
      return p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0;
    } catch (Exception e) {
      return false;
    }
  }

  @Test
  void buildsFromAnOsmFile() throws Exception {
    assumeTrue(gdalAvailable(), "ogr2ogr not available — skipping.");
    Path osmconf = dir.resolve("osmconf.ini");
    try (var in = getClass().getResourceAsStream("/geocoder/osmconf.ini")) {
      Files.copy(in, osmconf);
    }
    Path work = Files.createDirectories(dir.resolve("work"));
    PbfGazetteerBuilder builder = new PbfGazetteerBuilder(ogr2ogr(), osmconf);
    long count;
    try (GeocoderIndex.Writer writer = GeocoderIndex.writer(dir.resolve("index"))) {
      count =
          builder
              .build(
                  GeocoderTestData.osmFile(),
                  GeocoderTestData.BBOX,
                  work,
                  writer,
                  BuildProgress.NONE)
              .count();
    }
    // 3 boundaries + school + 4 streets + 7 points - the city node folded into its boundary.
    assertThat(count).isEqualTo(14);
    try (GeocoderIndex index = GeocoderIndex.open(dir.resolve("index"))) {
      GeoPlace moes =
          index.search("Moe's Tavern", GeocoderIndex.Filters.none(), 1).getFirst().place();
      assertThat(moes.address())
          .containsEntry("road", "Main Street")
          .containsEntry("city", "Springfield");
    }
  }
}
