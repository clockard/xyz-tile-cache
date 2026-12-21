package org.lockard.xyztilecache.ui;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.Download;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.assertions.LocatorAssertions;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** Admin workflows: preload, export and import, API tokens, offline mode, GeoTIFF upload. */
class WorkflowUiTest extends UiTestBase {

  private static final LocatorAssertions.HasTextOptions SLOW =
      new LocatorAssertions.HasTextOptions().setTimeout(60_000);

  @Test
  void drawAPreloadAndWatchItFinish() {
    openAppAsAdmin();
    clickToolbar("draw-btn");
    drawBoxOnMap();
    assertThat(page.locator("#preload-overlay")).isVisible();
    assertThat(page.locator("#bbox-display")).containsText("N ");

    page.fill("#preload-name-input", "ui-preload");
    setValue("#zoom-slider", "3");
    page.check("#preload-layers [data-key=streets] input");
    page.click("#submit-preload");

    assertThat(page.locator("#downloads-panel")).isVisible();
    Locator item =
        page.locator(
            ".download-item",
            new com.microsoft.playwright.Page.LocatorOptions().setHasText("ui-preload"));
    assertThat(item.locator(".status-badge")).hasText("Done", SLOW);
  }

  /** A refused upload (here a file that is no OSM extract) must not leave its area behind. */
  @Test
  void aRefusedGeocoderUploadLeavesNoPendingArea(
      @org.springframework.beans.factory.annotation.Autowired
          org.lockard.xyztilecache.geocoder.GeocoderAreaStore areas)
      throws Exception {
    allowHttpError(400);
    openAppAsAdmin();
    clickToolbar("manage-layers-btn");
    page.selectOption("#gc-source", "PBF_UPLOAD");
    page.setInputFiles(
        "#gc-file",
        new com.microsoft.playwright.options.FilePayload(
            "103.pbf", "application/octet-stream", "not an extract".getBytes()));
    page.fill("#gc-name", "refused upload");
    page.click("#gc-add-btn");
    assertThat(
            page.locator(
                ".toast",
                new com.microsoft.playwright.Page.LocatorOptions()
                    .setHasText("Not an OSM extract")))
        .isVisible();
    assertThat(page.locator("#lm-geocoder-list")).not().containsText("refused upload");
    assertThat(areas.find("refused-upload")).isEmpty();
  }

  /** The dialog's "Make place names searchable" box: a second request, after the preload's. */
  @Test
  void aPreloadOfAVectorLayerAlsoCreatesItsGeocoderArea(
      @org.springframework.beans.factory.annotation.Autowired
          org.lockard.xyztilecache.geocoder.GeocoderAreaStore areas)
      throws Exception {
    ensureLayer(
        """
        {"id":"names","name":"Names","sourceType":"XYZ","maxZoom":14,
         "urlTemplate":"%s/vec/{z}/{x}/{y}.pbf"}"""
            .formatted(UPSTREAM.baseUrl()));
    openAppAsAdmin();
    clickToolbar("draw-btn");
    drawBoxOnMap();
    page.fill("#preload-name-input", "ui-places");
    setValue("#zoom-slider", "3");
    page.check("#preload-layers [data-key=names] input");
    assertThat(page.locator("#preload-geocode")).isChecked();

    var preloadRequest =
        page.waitForRequest(
            r -> r.url().endsWith("/preloads") && r.method().equals("POST"),
            () -> page.click("#submit-preload"));
    // The preload request carries no geocoder option any more.
    org.assertj.core.api.Assertions.assertThat(preloadRequest.postData()).doesNotContain("geocode");

    Locator item =
        page.locator(
            ".download-item",
            new com.microsoft.playwright.Page.LocatorOptions().setHasText("ui-places"));
    assertThat(item.locator(".status-badge")).hasText("Done", SLOW);
    var area =
        areas.list().stream().filter(a -> a.name().equals("ui-places")).findFirst().orElseThrow();
    org.assertj.core.api.Assertions.assertThat(area.vectorLayerId()).isEqualTo("names");
    org.assertj.core.api.Assertions.assertThat(area.vectorMaxZoom()).isEqualTo(3);
  }

  @Test
  void exportAZipDownloadItAndImportItBack(@org.junit.jupiter.api.io.TempDir Path tmp)
      throws Exception {
    openAppAsAdmin();
    clickToolbar("export-btn");
    page.check("#export-layers [data-key=streets] input");
    page.click("#submit-export");

    Locator ready = page.locator("#exports-list .export-download-btn").first();
    assertThat(ready).isVisible(new LocatorAssertions.IsVisibleOptions().setTimeout(60_000));
    // The File System Access picker cannot be driven from a test; the Blob path is the fallback.
    page.evaluate("() => { delete window.showSaveFilePicker; }");
    Download download = page.waitForDownload(ready::click);
    Path zip = tmp.resolve("export.zip");
    download.saveAs(zip);
    assertThat(Files.size(zip)).isPositive();

    clickToolbar("import-btn");
    page.setInputFiles("#import-file-input", zip);
    page.click("#submit-import");
    assertThat(page.locator(".toast.success").last()).containsText("Imported");
  }

  /** The export dialog lists the geocoder areas and the package holds exactly the checked ones. */
  @Test
  void theExportDialogChoosesTheGeocoderAreasInTheZip(
      @org.springframework.beans.factory.annotation.Autowired
          org.lockard.xyztilecache.geocoder.GeocoderAreaStore areas,
      @org.springframework.beans.factory.annotation.Autowired
          org.lockard.xyztilecache.geocoder.GeocoderService geocoder,
      @org.junit.jupiter.api.io.TempDir Path tmp)
      throws Exception {
    org.lockard.xyztilecache.geocoder.GeocoderTestData.addBuiltArea(
        areas, geocoder, "export-area", java.util.List.of());
    // An area built from a vector layer: not listed, it goes with its layer.
    var built =
        org.lockard.xyztilecache.geocoder.GeocoderTestData.addBuiltArea(
            areas, geocoder, "street-places", java.util.List.of());
    areas.put(
        new org.lockard.xyztilecache.geocoder.GeocoderArea(
                "street-places",
                "Street places",
                built.bbox(),
                org.lockard.xyztilecache.geocoder.GeocoderArea.Source.VECTOR_TILES,
                null,
                "streets",
                14,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null)
            .built(built.featureCount(), built.builtAt()));
    try {
      openAppAsAdmin();
      clickToolbar("export-btn");
      assertThat(page.locator("#export-layers [data-key=streets]")).containsText("+ place search");
      assertThat(page.locator("#export-areas [data-key=street-places]")).hasCount(0);
      Locator area = page.locator("#export-areas [data-key=export-area]");
      Locator box = area.locator("input");
      assertThat(box).isChecked();

      // Only the zip format carries areas.
      page.selectOption("#export-format", "mbtiles");
      assertThat(page.locator("#export-areas-row")).isHidden();
      page.selectOption("#export-format", "zip");

      // An area reaching outside the bounding box is left out, and the dialog says so.
      page.evaluate(
          "() => { pendingExportBbox = { west: 9.9, south: 49.9, east: 10.1, north: 50.1 };"
              + " renderExportBbox(); }");
      assertThat(box).not().isChecked();
      assertThat(area).containsText("reaches outside the box");
      page.evaluate("() => { pendingExportBbox = null; renderExportBbox(); }");
      assertThat(box).isChecked();

      page.check("#export-layers [data-key=streets] input");
      assertThat(exportedEntries(tmp.resolve("with.zip")))
          .contains("_geocoder/export-area/area.json", "_geocoder/street-places/area.json");

      clickToolbar("export-btn");
      box.uncheck();
      page.check("#export-layers [data-key=streets] input");
      assertThat(exportedEntries(tmp.resolve("without.zip")))
          .contains("_geocoder/street-places/area.json")
          .noneMatch(name -> name.startsWith("_geocoder/export-area/"));
    } finally {
      areas.remove("export-area");
      areas.remove("street-places");
    }
  }

  /** Submits the open export dialog, downloads the newest export and lists the zip's entries. */
  private java.util.List<String> exportedEntries(Path zip) throws Exception {
    int before = page.locator("#exports-list .export-download-btn").count();
    page.click("#submit-export");
    Locator ready = page.locator("#exports-list .export-download-btn");
    assertThat(ready)
        .hasCount(before + 1, new LocatorAssertions.HasCountOptions().setTimeout(60_000));
    page.evaluate("() => { delete window.showSaveFilePicker; }");
    Download download = page.waitForDownload(() -> ready.first().click());
    download.saveAs(zip);
    try (java.util.zip.ZipFile file = new java.util.zip.ZipFile(zip.toFile())) {
      return file.stream().map(java.util.zip.ZipEntry::getName).toList();
    }
  }

  @Test
  void createAndRevokeAnApiToken() {
    openAppAsAdmin();
    clickToolbar("tokens-btn");
    page.fill("#token-name-input", "ui-token");
    page.click("#create-token-btn");
    assertThat(page.locator("#token-secret")).containsText("xyz_");

    Locator row =
        page.locator(
            ".token-row",
            new com.microsoft.playwright.Page.LocatorOptions().setHasText("ui-token"));
    assertThat(row).hasCount(1);
    row.locator(".token-revoke").click();
    assertThat(row).hasCount(0);
  }

  @Test
  void aRejectedRequestShowsTheServersMessage() {
    allowHttpError(400);
    openAppAsAdmin();
    clickToolbar("tokens-btn");
    page.fill("#token-name-input", "ui-token");
    setValue("#token-days-input", "-5");
    page.click("#create-token-btn");
    // The body is {"error": "..."}; the UI shows the message, not the JSON.
    assertThat(page.locator("#tokens-status")).hasText("lifetimeDays must be between 1 and 365.");
  }

  @Test
  void offlineToggleRoundTrip() {
    openAppAsAdmin();
    Locator toggle = page.locator("#offline-toggle-btn");
    clickToolbar("offline-toggle-btn");
    assertThat(page.locator(".toast.success").last()).hasText("Offline mode enabled");
    assertThat(toggle).hasClass(java.util.regex.Pattern.compile("\\bactive\\b"));
    clickToolbar("offline-toggle-btn");
    assertThat(page.locator(".toast.success").last()).hasText("Offline mode disabled");
    assertThat(toggle).not().hasClass(java.util.regex.Pattern.compile("\\bactive\\b"));
  }

  @Test
  void uploadAGeoTiff(@org.junit.jupiter.api.io.TempDir Path tmp) throws Exception {
    Assumptions.assumeTrue(onPath("gdal_translate"), "GDAL not installed");
    // A small georeferenced image: the test tile placed over 10..11 E, 50..51 N.
    Path png = tmp.resolve("in.png");
    Files.write(png, tilePng());
    Path tif = tmp.resolve("small.tif");
    Process gdal =
        new ProcessBuilder(
                "gdal_translate",
                "-q",
                "-of",
                "GTiff",
                "-a_srs",
                "EPSG:4326",
                "-a_ullr",
                "10",
                "51",
                "11",
                "50",
                png.toString(),
                tif.toString())
            .inheritIO()
            .start();
    assertThat(gdal.waitFor()).isZero();
    openAppAsAdmin();
    clickToolbar("upload-geotiff-btn");
    page.fill("#geotiff-id-input", "ui-geotiff");
    page.fill("#geotiff-display-name-input", "UI GeoTIFF upload");
    page.setInputFiles("#geotiff-file-input", tif);
    page.click("#submit-geotiff");
    assertThat(page.locator("#layer-select option[value=ui-geotiff]"))
        .hasCount(1, new LocatorAssertions.HasCountOptions().setTimeout(120_000));
    assertThat(page.locator("#layer-select option[value=ui-geotiff]")).hasText("UI GeoTIFF upload");
  }

  private static boolean onPath(String tool) {
    String path = System.getenv("PATH");
    if (path == null) return false;
    for (String dir : path.split(java.io.File.pathSeparator)) {
      if (Files.isExecutable(Path.of(dir, tool))) return true;
    }
    return false;
  }
}
