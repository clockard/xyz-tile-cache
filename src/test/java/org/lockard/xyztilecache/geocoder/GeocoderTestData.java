package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Objects;

/**
 * The synthetic "Springfield" extract ({@code src/test/resources/geocoder/springfield.osm}) and the
 * GeoJSON sequences GDAL's ogr2ogr (3.13, Alpine) produced from it with the bundled osmconf.ini.
 * Tests run a stub ogr2ogr that copies those outputs, so they need no GDAL.
 */
public final class GeocoderTestData {

  private GeocoderTestData() {}

  /** Whole fixture: Freedonia (country) ⊃ Northshire (state) ⊃ Springfield (city). */
  public static final GeocoderArea.GeoBox BBOX = new GeocoderArea.GeoBox(9.8, 49.8, 10.2, 50.2);

  public static Path fixtures() {
    try {
      return Paths.get(
              Objects.requireNonNull(
                      GeocoderTestData.class.getResource("/geocoder/springfield.osm"))
                  .toURI())
          .getParent();
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  public static Path osmFile() {
    return fixtures().resolve("springfield.osm");
  }

  /** A stand-in for ogr2ogr: copies the recorded output for the layer (last argument). */
  public static Path stubOgr2ogr(Path dir) throws IOException {
    Path script = dir.resolve("ogr2ogr-stub.sh");
    String body =
        """
        #!/bin/sh
        n=$#
        eval "out=\\${$((n-2))}"
        eval "layer=\\${$n}"
        cp "%s/springfield-$layer.geojsonl" "$out"
        """
            .formatted(fixtures());
    Files.writeString(script, body);
    script.toFile().setExecutable(true);
    return script;
  }

  /** Builds the Springfield gazetteer into a new directory under {@code dir}. */
  public static Path buildIndex(Path dir) throws Exception {
    Path index = dir.resolve("index-test");
    buildIndex(index, dir);
    return index;
  }

  /** Builds the Springfield gazetteer into {@code index}, with scratch files in {@code tmp}. */
  public static long buildIndex(Path index, Path tmp) throws Exception {
    Path work = Files.createTempDirectory(tmp, "work");
    PbfGazetteerBuilder builder =
        new PbfGazetteerBuilder(stubOgr2ogr(work).toString(), work.resolve("osmconf.ini"));
    try (GeocoderIndex.Writer writer = GeocoderIndex.writer(index)) {
      return builder.build(osmFile(), BBOX, work, writer, BuildProgress.NONE).count();
    }
  }

  /** Stores a READY area and builds its index with the Springfield data. */
  public static GeocoderArea addBuiltArea(
      GeocoderAreaStore store, GeocoderService service, String id, java.util.List<String> users)
      throws Exception {
    Path indexDir = service.newIndexDir(id);
    long count = buildIndex(indexDir, service.root());
    service.activate(id, indexDir);
    GeocoderArea area =
        new GeocoderArea(
                id,
                id,
                BBOX,
                GeocoderArea.Source.PBF_UPLOAD,
                null,
                null,
                null,
                users,
                null,
                null,
                null,
                0,
                null,
                null)
            .built(count, java.time.Instant.parse("2026-12-01T00:00:00Z"));
    store.put(area);
    return area;
  }
}
