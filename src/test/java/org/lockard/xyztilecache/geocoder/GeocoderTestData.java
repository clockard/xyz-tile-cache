package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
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
    try (GeocoderIndex.Writer writer = GeocoderIndex.writer(index)) {
      OsmFileReader reader =
          OsmFileReader.open(
              stubOgr2ogr(work).toString(),
              work.resolve("osmconf.ini"),
              osmFile(),
              BBOX,
              work,
              BuildProgress.NONE);
      return pipeline().run(reader, writer, BuildProgress.NONE).count();
    }
  }

  /** The shared pipeline, with the bundled country outlines. */
  public static GazetteerPipeline pipeline() {
    return new GazetteerPipeline(new CountryBoundaries());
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

  // ── Synthetic vector tiles ────────────────────────────────────────────────

  /** Harvest zoom of the synthetic tiles; place labels also come from zoom 9. */
  public static final int VECTOR_ZOOM = 12;

  /** Two zoom-12 tiles around (10, 50) in Germany, plus a zoom-9 tile with labels. */
  public static final GeocoderArea.GeoBox VECTOR_BBOX =
      new GeocoderArea.GeoBox(9.95, 49.98, 10.12, 50.02);

  static MvtTestWriter.Feature point(
      long id, double lon, double lat, int z, java.awt.Point t, Object... kv) {
    return new MvtTestWriter.Feature(
        id,
        MvtReader.POINT,
        props(kv),
        List.<int[][]>of(new int[][] {MvtTestWriter.pixel(lon, lat, z, t.x, t.y)}));
  }

  static MvtTestWriter.Feature line(
      long id, double[][] lonLat, int z, java.awt.Point t, Object... kv) {
    int[][] px = new int[lonLat.length][];
    for (int i = 0; i < lonLat.length; i++)
      px[i] = MvtTestWriter.pixel(lonLat[i][0], lonLat[i][1], z, t.x, t.y);
    return new MvtTestWriter.Feature(id, MvtReader.LINESTRING, props(kv), List.<int[][]>of(px));
  }

  static MvtTestWriter.Feature square(
      long id, double w, double s, double e, double n, int z, java.awt.Point t, Object... kv) {
    int[] a = MvtTestWriter.pixel(w, n, z, t.x, t.y);
    int[] b = MvtTestWriter.pixel(e, s, z, t.x, t.y);
    // Clockwise on screen (y down): an exterior ring.
    return new MvtTestWriter.Feature(
        id,
        MvtReader.POLYGON,
        props(kv),
        List.<int[][]>of(new int[][] {{a[0], a[1]}, {b[0], a[1]}, {b[0], b[1]}, {a[0], b[1]}}));
  }

  static Map<String, Object> props(Object... kv) {
    Map<String, Object> m = new java.util.LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    return m;
  }

  /** The synthetic tiles by "z/x/y". */
  public static Map<String, byte[]> vectorTiles() {
    Map<String, byte[]> tiles = new java.util.HashMap<>();
    int z = VECTOR_ZOOM;
    java.awt.Point west = org.lockard.xyztilecache.XyzUtil.getTileNumber(50.0, 10.0, z);
    java.awt.Point east = new java.awt.Point(west.x + 1, west.y);
    double split = org.lockard.xyztilecache.XyzUtil.tile2lon(east.x, z); // the tiles' common edge
    tiles.put(
        z + "/" + west.x + "/" + west.y,
        new MvtTestWriter()
            .add(
                "places",
                point(
                    1,
                    10.0,
                    50.0,
                    z,
                    west,
                    "kind",
                    "locality",
                    "kind_detail",
                    "city",
                    "name",
                    "Springfield",
                    "name:de",
                    "Springfeld",
                    "population",
                    120000L,
                    "wikidata",
                    "Q999"))
            .add(
                "places",
                point(
                    2,
                    10.02,
                    50.01,
                    z,
                    west,
                    "kind",
                    "neighbourhood",
                    "kind_detail",
                    "suburb",
                    "name",
                    "Old Town"))
            .add("pois", point(3, 10.001, 50.0003, z, west, "kind", "bar", "name", "Moe's Tavern"))
            .add(
                "pois",
                point(4, 10.003, 49.999, z, west, "kind", "supermarket", "name", "Kwik-E-Mart"))
            .add(
                "roads",
                line(
                    10,
                    new double[][] {{9.99, 50.0}, {split, 50.0}},
                    z,
                    west,
                    "kind",
                    "minor_road",
                    "kind_detail",
                    "residential",
                    "name",
                    "Main Street"))
            .add(
                "roads",
                line(
                    0,
                    new double[][] {{10.0, 49.99}, {10.0, 49.995}},
                    z,
                    west,
                    "kind",
                    "minor_road",
                    "name",
                    "Evergreen Terrace"))
            .add(
                "water",
                square(
                    0,
                    9.97,
                    50.005,
                    9.98,
                    50.012,
                    z,
                    west,
                    "kind",
                    "lake",
                    "name",
                    "Springfield Lake"))
            .add(
                "water",
                line(
                    0,
                    new double[][] {{9.96, 49.985}, {split, 49.986}},
                    z,
                    west,
                    "kind",
                    "river",
                    "name",
                    "Salt River"))
            .add(
                "buildings",
                point(
                    0,
                    10.0004,
                    49.993,
                    z,
                    west,
                    "addr_housenumber",
                    "742",
                    "addr_street",
                    "Evergreen Terrace"))
            .add("housenumber", point(0, 10.0045, 50.0002, z, west, "housenumber", "5"))
            .add(
                "mountain_peak",
                point(
                    0,
                    9.96,
                    50.015,
                    z,
                    west,
                    "class",
                    "peak",
                    "name",
                    "Mount Splashmore",
                    "ele",
                    812L))
            .add("earth", square(0, 9.95, 49.98, 10.0, 50.0, z, west, "kind", "earth"))
            .bytes());
    tiles.put(
        z + "/" + east.x + "/" + east.y,
        new MvtTestWriter()
            .add(
                "roads",
                line(
                    10,
                    new double[][] {{split, 50.0}, {split + 0.01, 50.0}},
                    z,
                    east,
                    "kind",
                    "minor_road",
                    "kind_detail",
                    "residential",
                    "name",
                    "Main Street"))
            .add(
                "water",
                line(
                    0,
                    new double[][] {{split, 49.986}, {split + 0.02, 49.99}},
                    z,
                    east,
                    "kind",
                    "river",
                    "name",
                    "Salt River"))
            .add(
                "places",
                point(
                    5,
                    split + 0.03,
                    50.01,
                    z,
                    east,
                    "kind",
                    "locality",
                    "kind_detail",
                    "village",
                    "name",
                    "Shelbyville"))
            .add(
                "pois",
                point(0, split + 0.031, 50.0105, z, east, "kind", "cafe", "name", "Lard Lad"))
            .bytes());
    int pz = 9;
    java.awt.Point c = org.lockard.xyztilecache.XyzUtil.getTileNumber(50.0, 10.0, pz);
    tiles.put(
        pz + "/" + c.x + "/" + c.y,
        new MvtTestWriter()
            .add(
                "places",
                point(
                    100,
                    10.3,
                    50.3,
                    pz,
                    c,
                    "kind",
                    "country",
                    "name",
                    "Deutschland",
                    "name:en",
                    "Germany",
                    "wikidata",
                    "Q183"))
            .add(
                "places",
                point(
                    101, 10.1, 49.6, pz, c, "kind", "region", "name", "Bayern", "name:en",
                    "Bavaria"))
            .add(
                "places",
                point(
                    1,
                    10.0,
                    50.0,
                    pz,
                    c,
                    "kind",
                    "locality",
                    "kind_detail",
                    "city",
                    "name",
                    "Springfield",
                    "name:de",
                    "Springfeld",
                    "population",
                    120000L,
                    "wikidata",
                    "Q999"))
            .bytes());
    return tiles;
  }

  /** A tile handler over {@link #vectorTiles()}; other tiles are missing. */
  public static org.lockard.xyztilecache.handler.TileSourceHandler vectorHandler() {
    Map<String, byte[]> tiles = vectorTiles();
    return new org.lockard.xyztilecache.handler.TileSourceHandler() {
      @Override
      public java.util.Set<org.lockard.xyztilecache.model.Layer.SourceType> sourceTypes() {
        return java.util.Set.of(org.lockard.xyztilecache.model.Layer.SourceType.XYZ);
      }

      @Override
      public java.util.Optional<org.lockard.xyztilecache.model.TileResult> getTile(
          org.lockard.xyztilecache.model.Layer layer, int z, int x, int y) {
        byte[] data = tiles.get(z + "/" + x + "/" + y);
        return data == null
            ? java.util.Optional.empty()
            : java.util.Optional.of(
                new org.lockard.xyztilecache.model.TileResult(
                    data, false, "application/x-protobuf"));
      }
    };
  }

  /** The vector layer the synthetic tiles belong to. */
  public static org.lockard.xyztilecache.model.Layer vectorLayer() {
    return org.lockard.xyztilecache.TestLayers.xyz("vec", "https://example.com/{z}/{x}/{y}.pbf");
  }

  public static GeocoderArea vectorArea() {
    return new GeocoderArea(
        "vec-area",
        "Vec",
        VECTOR_BBOX,
        GeocoderArea.Source.VECTOR_TILES,
        null,
        "vec",
        VECTOR_ZOOM,
        null,
        null,
        null,
        null,
        0,
        null,
        null);
  }

  /** Builds the synthetic vector tiles' gazetteer into {@code index}. */
  public static long buildVectorIndex(Path index, Path tmp) throws Exception {
    org.lockard.xyztilecache.store.LayerStore layers =
        org.mockito.Mockito.mock(org.lockard.xyztilecache.store.LayerStore.class);
    org.mockito.Mockito.when(layers.getLayers()).thenReturn(Map.of("vec", vectorLayer()));
    org.lockard.xyztilecache.service.TileJsonService tileJson =
        org.mockito.Mockito.mock(org.lockard.xyztilecache.service.TileJsonService.class);
    org.mockito.Mockito.when(tileJson.isVector(org.mockito.ArgumentMatchers.any()))
        .thenReturn(true);
    VectorTilesConnector connector =
        new VectorTilesConnector(
            layers,
            new org.lockard.xyztilecache.handler.TileSourceHandlerRegistry(
                List.of(vectorHandler())),
            tileJson,
            new org.lockard.xyztilecache.config.XyzConfiguration(),
            null);
    try (GeocoderIndex.Writer writer = GeocoderIndex.writer(index)) {
      FeatureReader reader = connector.open(vectorArea(), tmp, BuildProgress.NONE);
      return pipeline().run(reader, writer, BuildProgress.NONE).count();
    }
  }
}
