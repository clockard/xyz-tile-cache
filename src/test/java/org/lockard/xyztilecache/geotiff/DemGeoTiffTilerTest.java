package org.lockard.xyztilecache.geotiff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.data.Offset.offset;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.elevation.DemEncoding;
import org.lockard.xyztilecache.elevation.DemGrid;
import org.lockard.xyztilecache.elevation.DemTileDecoder;

class DemGeoTiffTilerTest {

  @TempDir Path tempDir;

  /** gdalwarp stub: touches the VRT; for ENVI output writes -ts W x H zero floats and a header. */
  private static final String WARP_STUB =
      String.join(
          "\n",
          "#!/bin/sh",
          "last=''; w=''; h=''; vrt=0",
          "while [ $# -gt 0 ]; do",
          "  case \"$1\" in",
          "    -ts) w=\"$2\"; h=\"$3\"; shift 3; continue;;",
          "    VRT) vrt=1;;",
          "  esac",
          "  last=\"$1\"; shift",
          "done",
          "if [ $vrt = 1 ]; then touch \"$last\"; exit 0; fi",
          "head -c $((w*h*4)) /dev/zero > \"$last\"",
          "printf 'ENVI\\nbyte order = 0\\n' > \"$last.hdr\"",
          "");

  private static String infoStub(String json) {
    return String.join("\n", "#!/bin/sh", "cat <<'JSON'", json, "JSON", "");
  }

  @Test
  void tilesEveryZoomFromTheNativeResolutionDown() throws Exception {
    Path warp = script("gdalwarp.sh", WARP_STUB);
    Path info =
        script(
            "gdalinfo.sh",
            infoStub("{\"size\":[10,10],\"geoTransform\":[0,1000,0,10000,0,-1000]}"));
    GeoTiffTiler tiler =
        new GeoTiffTiler(config(), "gdal2tiles.py", info.toString(), "true", warp.toString());
    Path input = Files.write(tempDir.resolve("in.tif"), new byte[] {1});
    Path out = tempDir.resolve("dem");

    GeoTiffTiler.Result result = tiler.tileElevation(input, out, DemEncoding.TERRARIUM);

    // 1000 m/px -> z8 (611 m/px); the 10 km square falls in one tile per level.
    assertThat(result.maxZoom()).isEqualTo(8);
    // At the equator Web Mercator metres are ground metres.
    assertThat(result.sourceResolution()).isCloseTo(1000.0, offset(1.0));
    assertThat(result.tileCount()).isEqualTo(9);
    assertThat(out.resolve("8/128/127.png")).exists();
    assertThat(out.resolve("0/0/0.png")).exists();
    DemGrid grid =
        DemTileDecoder.decode(
            Files.readAllBytes(out.resolve("8/128/127.png")), DemEncoding.TERRARIUM);
    assertThat(grid.size()).isEqualTo(256);
    assertThat((double) grid.at(5, 5)).isCloseTo(0.0, offset(0.01));
  }

  @Test
  void rejectsBadGdalinfoOutput() throws Exception {
    Path warp = script("gdalwarp.sh", WARP_STUB);
    GeoTiffTiler tiler =
        new GeoTiffTiler(
            config(),
            "gdal2tiles.py",
            script("info-empty.sh", infoStub("{}")).toString(),
            "true",
            warp.toString());
    Path input = Files.write(tempDir.resolve("in.tif"), new byte[] {1});
    assertThatThrownBy(() -> tiler.tileElevation(input, tempDir.resolve("a"), DemEncoding.MAPBOX))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("geoTransform");

    GeoTiffTiler garbage =
        new GeoTiffTiler(
            config(),
            "gdal2tiles.py",
            script("info-garbage.sh", infoStub("not json")).toString(),
            "true",
            warp.toString());
    assertThatThrownBy(() -> garbage.tileElevation(input, tempDir.resolve("b"), DemEncoding.MAPBOX))
        .isInstanceOf(IOException.class);

    GeoTiffTiler empty =
        new GeoTiffTiler(
            config(),
            "gdal2tiles.py",
            script("info-zero.sh", infoStub("{\"size\":[0,0],\"geoTransform\":[0,1,0,0,0,-1]}"))
                .toString(),
            "true",
            warp.toString());
    assertThatThrownBy(() -> empty.tileElevation(input, tempDir.resolve("c"), DemEncoding.MAPBOX))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("extent");
  }

  @Test
  void failingWarpIsReported() throws Exception {
    Path warp = script("warp-fail.sh", "#!/bin/sh\necho boom\nexit 3\n");
    GeoTiffTiler tiler =
        new GeoTiffTiler(config(), "gdal2tiles.py", "gdalinfo", "true", warp.toString());
    Path input = Files.write(tempDir.resolve("in.tif"), new byte[] {1});
    assertThatThrownBy(() -> tiler.tileElevation(input, tempDir.resolve("d"), DemEncoding.MAPBOX))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("gdalwarp exited 3");
  }

  @Test
  void groundResolutionUndoesMercatorStretch() {
    // 1.46 Mercator metres per pixel centred at ~46.7N is ~1 m on the ground (1 m lidar).
    double y = 6378137.0 * Math.log(Math.tan(Math.PI / 4 + Math.toRadians(46.7) / 2));
    var extent = new GeoTiffTiler.MercatorExtent(0, y - 1000, 2000, y + 1000, 1.457);
    assertThat(extent.groundResolution()).isCloseTo(1.0, offset(0.01));
  }

  @Test
  void maxZoomFollowsResolution() {
    assertThat(GeoTiffTiler.demMaxZoom(30)).isEqualTo(13); // 19.1 m/px
    assertThat(GeoTiffTiler.demMaxZoom(1)).isEqualTo(18); // 0.6 m/px
    assertThat(GeoTiffTiler.demMaxZoom(0.001)).isEqualTo(GeoTiffTiler.MAX_DEM_ZOOM);
    assertThat(GeoTiffTiler.demMaxZoom(1e9)).isZero();
  }

  /** Runs real GDAL when it is installed (the Docker image has it). */
  @Test
  void realGdalKeepsHeights() throws Exception {
    assumeTrue(available("gdalwarp") && available("gdal_create"), "GDAL not installed");
    Path input = tempDir.resolve("dem.tif");
    Process p =
        new ProcessBuilder(
                "gdal_create",
                "-of",
                "GTiff",
                "-ot",
                "Float32",
                "-outsize",
                "64",
                "64",
                "-bands",
                "1",
                "-burn",
                "1234.5",
                "-a_srs",
                "EPSG:4326",
                "-a_ullr",
                "10",
                "47",
                "10.1",
                "46.9",
                input.toString())
            .redirectErrorStream(true)
            .start();
    p.getInputStream().readAllBytes();
    assumeTrue(p.waitFor() == 0, "gdal_create failed");

    Path out = tempDir.resolve("real");
    GeoTiffTiler.Result result =
        new GeoTiffTiler(config()).tileElevation(input, out, DemEncoding.TERRARIUM);
    assertThat(result.tileCount()).isGreaterThan(result.maxZoom());
    try (var files = Files.walk(out.resolve(Integer.toString(result.maxZoom())))) {
      Path tile = files.filter(Files::isRegularFile).findFirst().orElseThrow();
      float[] h = DemTileDecoder.decode(Files.readAllBytes(tile), DemEncoding.TERRARIUM).heights();
      double max = Double.NEGATIVE_INFINITY;
      for (float v : h) if (!Float.isNaN(v)) max = Math.max(max, v);
      assertThat(max).isCloseTo(1234.5, offset(0.01));
    }
  }

  private static boolean available(String cmd) {
    try {
      Process p = new ProcessBuilder(cmd, "--version").redirectErrorStream(true).start();
      p.getInputStream().readAllBytes();
      return p.waitFor() == 0;
    } catch (IOException | InterruptedException e) {
      return false;
    }
  }

  private XyzConfiguration config() {
    XyzConfiguration config = new XyzConfiguration();
    config.setBaseTileDirectory(tempDir.toString());
    return config;
  }

  private Path script(String name, String body) throws IOException {
    Path script = tempDir.resolve(name);
    Files.writeString(script, body);
    script.toFile().setExecutable(true);
    return script;
  }

  @Test
  void detectReadsGdalinfoJsonWithStatistics() throws Exception {
    Path info =
        script(
            "gdalinfo-dem.sh",
            String.join(
                "\n",
                "#!/bin/sh",
                "[ \"$2\" = \"-approx_stats\" ] || exit 9",
                "[ \"$GDAL_PAM_ENABLED\" = \"NO\" ] || exit 8",
                "echo '{\"bands\":[{\"type\":\"Float32\",\"minimum\":10.4,\"maximum\":99.6}]}'",
                ""));
    GeoTiffTiler tiler =
        new GeoTiffTiler(config(), "gdal2tiles.py", info.toString(), "true", "true");
    var d = tiler.detect(Files.write(tempDir.resolve("in.tif"), new byte[] {1}), "in.tif");
    assertThat(d.elevation()).isTrue();
    assertThat(d.reason()).isEqualTo("single-band Float32, ~10 to 100");

    Path bad = script("gdalinfo-bad.sh", "#!/bin/sh\necho nope\n");
    GeoTiffTiler broken =
        new GeoTiffTiler(config(), "gdal2tiles.py", bad.toString(), "true", "true");
    assertThatThrownBy(() -> broken.detect(tempDir.resolve("in.tif"), null))
        .isInstanceOf(IOException.class);
  }
}
