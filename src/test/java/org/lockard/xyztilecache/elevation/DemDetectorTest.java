package org.lockard.xyztilecache.elevation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Shapes taken from gdalinfo -json -approx_stats of real files (USGS 3DEP DEMs, RGB imagery). */
class DemDetectorTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static JsonNode info(String bandsJson) {
    return info(bandsJson, "PROJCRS[\\\"NAD83 / UTM zone 10N\\\"]");
  }

  private static JsonNode info(String bandsJson, String wkt) {
    return JSON.readTree(
        "{\"coordinateSystem\":{\"wkt\":\"" + wkt + "\"},\"bands\":" + bandsJson + "}");
  }

  private static DemDetector.Detection detect(JsonNode info) {
    return DemDetector.detect(info, "upload.tif");
  }

  @Test
  void usgsLidarFloatIsElevation() {
    var d =
        detect(
            info(
                "[{\"type\":\"Float32\",\"colorInterpretation\":\"Gray\","
                    + "\"noDataValue\":-999999,\"minimum\":787.56,\"maximum\":1500.87}]"));
    assertThat(d.elevation()).isTrue();
    assertThat(d.reason()).isEqualTo("single-band Float32, ~788 to 1501");
  }

  @Test
  void rgbAndPalettedAndByteImagesAreImagery() {
    String rgb =
        "[{\"type\":\"Byte\",\"colorInterpretation\":\"Red\"},"
            + "{\"type\":\"Byte\",\"colorInterpretation\":\"Green\"},"
            + "{\"type\":\"Byte\",\"colorInterpretation\":\"Blue\"}]";
    assertThat(detect(info(rgb))).isEqualTo(new DemDetector.Detection(false, "3 bands"));
    assertThat(
            detect(
                    info(
                        "[{\"type\":\"UInt16\",\"colorInterpretation\":\"Palette\","
                            + "\"colorTable\":{\"count\":2}}]"))
                .elevation())
        .isFalse();
    assertThat(detect(info("[{\"type\":\"Byte\",\"minimum\":0,\"maximum\":255}]")).reason())
        .isEqualTo("single-band Byte image");
  }

  @Test
  void srtmStyleInt16IsElevation() {
    assertThat(detect(info("[{\"type\":\"Int16\",\"minimum\":-30,\"maximum\":4392}]")).elevation())
        .isTrue();
  }

  @Test
  void panchromaticUInt16WithoutHintsIsImagery() {
    var d = detect(info("[{\"type\":\"UInt16\",\"minimum\":12,\"maximum\":2047}]"));
    assertThat(d.elevation()).isFalse();
    assertThat(d.reason()).contains("without elevation hints");
  }

  @Test
  void ndviLikeFloatIsImagery() {
    var d = detect(info("[{\"type\":\"Float32\",\"minimum\":-0.2,\"maximum\":0.91}]"));
    assertThat(d.elevation()).isFalse();
    assertThat(d.reason()).contains("NDVI");
  }

  @Test
  void floatOutsideEarthHeightsIsImagery() {
    var d = detect(info("[{\"type\":\"Float32\",\"minimum\":0,\"maximum\":65000}]"));
    assertThat(d.elevation()).isFalse();
    assertThat(d.reason()).contains("outside the range of heights");
  }

  @Test
  void verticalCrsOrLengthUnitDecideRegardlessOfValues() {
    String wkt = "COMPOUNDCRS[\\\"x\\\",PROJCRS[\\\"y\\\"],VERTCRS[\\\"NAVD88 height\\\"]]";
    var vert = detect(info("[{\"type\":\"UInt16\",\"minimum\":0,\"maximum\":60000}]", wkt));
    assertThat(vert).isEqualTo(new DemDetector.Detection(true, "vertical CRS NAVD88 height"));
    var unit = detect(info("[{\"type\":\"UInt16\",\"unit\":\"metre\"}]"));
    assertThat(unit).isEqualTo(new DemDetector.Detection(true, "band unit 'metre'"));
  }

  @Test
  void nameOrDescriptionHintsNeedPlausibleValues() {
    JsonNode uint = info("[{\"type\":\"UInt16\",\"minimum\":100,\"maximum\":2500}]");
    assertThat(DemDetector.detect(uint, "county_dem_2021.tif").reason())
        .isEqualTo("file name 'county_dem_2021.tif', ~100 to 2500");
    assertThat(DemDetector.detect(uint, "demolition.tif").elevation()).isFalse();
    JsonNode described =
        info("[{\"type\":\"Int32\",\"description\":\"Elevation\",\"minimum\":1,\"maximum\":9}]");
    assertThat(detect(described).elevation()).isTrue();
    JsonNode implausible = info("[{\"type\":\"UInt16\",\"minimum\":0,\"maximum\":65535}]");
    assertThat(DemDetector.detect(implausible, "height.tif").elevation()).isFalse();
    JsonNode noStats = info("[{\"type\":\"UInt32\"}]");
    assertThat(DemDetector.detect(noStats, "dtm.tif").elevation()).isTrue();
    assertThat(DemDetector.detect(noStats, null).elevation()).isFalse();
  }
}
