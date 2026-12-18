package org.lockard.xyztilecache.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.LayerProps;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.JobStatus;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.Preload;
import org.lockard.xyztilecache.tools.PmtilesCli;

class PmtilesDownloaderTest {

  @TempDir Path tempDir;

  /** An initialised inventory rooted at the test's temp dir. */
  private org.lockard.xyztilecache.store.TileInventoryStore newInventory() {
    try {
      var store =
          new org.lockard.xyztilecache.store.TileInventoryStore(
              xyzConfig(), new tools.jackson.databind.ObjectMapper());
      store.init();
      return store;
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  private XyzConfiguration xyzConfig() {
    XyzConfiguration c = new XyzConfiguration();
    c.setBaseTileDirectory(tempDir.toString());
    return c;
  }

  private Layer layer(String urlTemplate, int maxZoom) {
    LayerProps l = new LayerProps();
    l.setId("test-layer");
    l.setName("Test Layer");
    l.setSourceType(Layer.SourceType.PMTILES);
    l.setUrlTemplate(urlTemplate);
    l.setMaxZoom(maxZoom);
    return l.toLayer();
  }

  private Preload preload(double w, double s, double e, double n, int zoom) {
    BoundingBox bbox = new BoundingBox();
    bbox.setWest(w);
    bbox.setSouth(s);
    bbox.setEast(e);
    bbox.setNorth(n);
    Preload p = new Preload();
    p.setId(UUID.randomUUID().toString());
    p.setName("test");
    p.setBoundingBox(bbox);
    p.setMaxZoom(zoom);
    return p;
  }

  // ── resolveSourceUrl ─────────────────────────────────────────────────────

  @Test
  void resolveSourceUrl_noPlaceholder_unchanged() {
    String url = "https://example.com/planet.pmtiles";
    assertThat(new PmtilesSourceUrls(null).resolve(url)).isEqualTo(url);
  }

  @Test
  void resolveSourceUrl_datePlaceholder_newestPublishedBuild() {
    // 2026-12-04 was not published; today's build (12-05) is preferred when it exists.
    LocalDate today = LocalDate.of(2026, 12, 5);
    String template = "https://build.protomaps.com/{date}.pmtiles";
    assertThat(PmtilesSourceUrls.resolve(template, today, u -> !u.contains("20261204")))
        .isEqualTo("https://build.protomaps.com/20261205.pmtiles");
    // Today's not out yet and yesterday's missing: falls back to the day before.
    assertThat(PmtilesSourceUrls.resolve(template, today, u -> u.contains("20261203")))
        .isEqualTo("https://build.protomaps.com/20261203.pmtiles");
    // Nothing within the look-back window.
    assertThat(PmtilesSourceUrls.resolve(template, today, u -> false)).isNull();
    java.util.List<String> probed = new java.util.ArrayList<>();
    PmtilesSourceUrls.resolve(template, today, u -> probed.add(u) && false);
    assertThat(probed).hasSize(PmtilesSourceUrls.DATE_LOOKBACK_DAYS + 1);
  }

  @Test
  void resolveSourceUrl_null_returnsNull() {
    assertThat(new PmtilesSourceUrls(null).resolve(null)).isNull();
  }

  // ── CLI argument tests ────────────────────────────────────────────────────

  @Test
  void buildProcess_correctCliArgs() {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/planet.pmtiles", 12);
    Preload p = preload(-74.0, 40.5, -73.5, 41.0, 12);
    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null));
    ProcessBuilder pb = downloader.buildProcess(p, l, tempDir.resolve("test.pmtiles"));
    assertThat(pb.command()).contains("pmtiles", "extract");
    assertThat(pb.command()).contains(l.urlTemplate());
    assertThat(pb.command()).anyMatch(a -> a.startsWith("--bbox="));
    assertThat(pb.command()).contains("--maxzoom=12");
  }

  @Test
  void buildProcess_bboxUsesUsDotSeparator() {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/planet.pmtiles", 14);
    Preload p = preload(-73.1234, 40.5678, -73.0, 41.0, 14);
    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null));
    ProcessBuilder pb = downloader.buildProcess(p, l, tempDir.resolve("test.pmtiles"));
    String bboxArg = pb.command().stream().filter(a -> a.startsWith("--bbox=")).findFirst().get();
    assertThat(bboxArg).matches("--bbox=-?\\d+\\.\\d+,-?\\d+\\.\\d+,-?\\d+\\.\\d+,-?\\d+\\.\\d+");
  }

  @Test
  void buildProcess_capsMaxZoomToLayerMaxZoom() {
    // A mixed raster+vector preload carries a single job maxZoom driven by the raster slider.
    // The vector extract must not be asked past the vector layer's own maxZoom.
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/planet.pmtiles", 15);
    Preload p = preload(-74.0, 40.5, -73.5, 41.0, 20); // slider set to 20 for the raster layers
    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null));
    ProcessBuilder pb = downloader.buildProcess(p, l, tempDir.resolve("test.pmtiles"));
    assertThat(pb.command()).contains("--maxzoom=15");
    assertThat(pb.command()).doesNotContain("--maxzoom=20");
  }

  @Test
  void buildProcess_jobZoomBelowLayerMax_usesJobZoom() {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/planet.pmtiles", 15);
    Preload p = preload(-74.0, 40.5, -73.5, 41.0, 10);
    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null));
    ProcessBuilder pb = downloader.buildProcess(p, l, tempDir.resolve("test.pmtiles"));
    assertThat(pb.command()).contains("--maxzoom=10");
  }

  // ── outputFilename ────────────────────────────────────────────────────────

  @Test
  void outputFilename_sanitizesSpecialChars() {
    assertThat(PmtilesDownloader.outputFilename("my region/2024"))
        .isEqualTo("my_region_2024.pmtiles");
  }

  @Test
  void outputFilename_safeCharsUnchanged() {
    assertThat(PmtilesDownloader.outputFilename("region-A.1")).isEqualTo("region-A.1.pmtiles");
  }

  @Test
  void buildProcess_rejectsUnsafePath() {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/tiles.pmtiles", 5);
    Preload p = preload(-1, -1, 1, 1, 5);
    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null));
    assertThatThrownBy(() -> downloader.buildProcess(p, l, Path.of("/tmp/evil;injected")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ── Concurrent download guard ─────────────────────────────────────────────

  @Test
  void startDownload_inProgress_flagIsTrue() {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/tiles.pmtiles", 5);

    java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch proceed = new java.util.concurrent.CountDownLatch(1);

    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(Preload preload, Layer layer, Path out) {
            started.countDown();
            try {
              proceed.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return new ProcessBuilder("true");
          }
        };

    downloader.startDownload(preload(-1, -1, 1, 1, 5), l);
    try {
      started.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }

    assertThat(downloader.isDownloadInProgress()).isTrue();
    proceed.countDown();
  }

  @Test
  void startDownload_afterCompletion_flagIsFalse() throws Exception {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/tiles.pmtiles", 5);

    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(Preload preload, Layer layer, Path out) {
            return new ProcessBuilder("true");
          }
        };

    downloader.startDownload(preload(-1, -1, 1, 1, 5), l).get();
    assertThat(downloader.isDownloadInProgress()).isFalse();
  }

  @Test
  void startDownload_success_reportsArchiveBytesToInventory() throws Exception {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/tiles.pmtiles", 5);
    org.lockard.xyztilecache.store.TileInventoryStore inventory = newInventory();

    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            inventory,
            new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(Preload preload, Layer layer, Path out) {
            // Stand in for the real extract: produce an archive of a known size at `out`.
            return new ProcessBuilder("sh", "-c", "printf '12345678' > " + out);
          }
        };

    downloader.startDownload(preload(-1, -1, 1, 1, 5), l).get();

    // An archive is one file holding many tiles: bytes count, tile count does not.
    assertThat(inventory.bytes(l.effectiveId())).isEqualTo(8);
    assertThat(inventory.tiles(l.effectiveId())).isZero();
  }

  @Test
  void startDownload_failedProcess_reportsNothingToInventory() throws Exception {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/tiles.pmtiles", 5);
    org.lockard.xyztilecache.store.TileInventoryStore inventory = newInventory();

    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            inventory,
            new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(Preload preload, Layer layer, Path out) {
            return new ProcessBuilder("false");
          }
        };

    downloader.startDownload(preload(-1, -1, 1, 1, 5), l).get();

    assertThat(inventory.bytes(l.effectiveId())).isZero();
  }

  @Test
  void startDownload_failedProcess_doesNotCallManager() throws Exception {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/tiles.pmtiles", 5);

    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(Preload preload, Layer layer, Path out) {
            return new ProcessBuilder("false");
          }
        };

    downloader.startDownload(preload(-1, -1, 1, 1, 5), l).get();
    verify(manager, never()).initLayer(any());
  }

  @Test
  void startDownload_flagReleasedAfterFailure() throws Exception {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/tiles.pmtiles", 5);

    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(Preload preload, Layer layer, Path out) {
            return new ProcessBuilder("false");
          }
        };

    downloader.startDownload(preload(-1, -1, 1, 1, 5), l).get();
    assertThat(downloader.isDownloadInProgress()).isFalse();
  }

  @Test
  void startDownload_processStartFails_doesNotCallManagerAndReleasesFlag() throws Exception {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/tiles.pmtiles", 5);

    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(Preload preload, Layer layer, Path out) {
            return new ProcessBuilder("__nonexistent_command_xyz_123456__");
          }
        };

    downloader.startDownload(preload(-1, -1, 1, 1, 5), l).get();
    assertThat(downloader.isDownloadInProgress()).isFalse();
    verify(manager, never()).initLayer(any());
  }

  @Test
  void startDownload_concurrentCall_throwsIllegalState() throws Exception {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/tiles.pmtiles", 5);

    java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);

    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(Preload preload, Layer layer, Path out) {
            try {
              latch.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return new ProcessBuilder("true");
          }
        };

    java.util.concurrent.CompletableFuture<Void> first =
        downloader.startDownload(preload(-1, -1, 1, 1, 5), l);

    assertThatThrownBy(() -> downloader.startDownload(preload(-1, -1, 1, 1, 5), l))
        .isInstanceOf(IllegalStateException.class);

    latch.countDown();
    first.get();
  }

  @Test
  void startDownload_runtimeException_marksPreloadFailedAndReleasesFlag() throws Exception {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/tiles.pmtiles", 5);
    Preload p = preload(-1, -1, 1, 1, 5);

    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(Preload preload, Layer layer, Path out) {
            throw new IllegalArgumentException("boundingBox is out of range");
          }
        };

    downloader.startDownload(p, l).get();
    assertThat(p.getStatus()).isEqualTo(JobStatus.FAILED);
    assertThat(p.getErrorMessage()).contains("out of range");
    assertThat(downloader.isDownloadInProgress()).isFalse();
  }

  // ── Cancellation ──────────────────────────────────────────────────────────

  @Test
  void cancelDownload_runningExtract_killsProcessAndFailsAsCancelled() throws Exception {
    PmtilesManager manager = mock(PmtilesManager.class);
    Layer l = layer("https://example.com/tiles.pmtiles", 5);
    Preload p = preload(-1, -1, 1, 1, 5);

    java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            manager,
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(Preload preload, Layer layer, Path out) {
            started.countDown();
            // Stands in for a long extract: without a kill this would outlive the test.
            return new ProcessBuilder("sleep", "300");
          }
        };

    java.util.concurrent.CompletableFuture<Void> future = downloader.startDownload(p, l);
    assertThat(started.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

    // A cancel aimed at a different preload must not touch this download.
    assertThat(downloader.cancelDownload("some-other-preload")).isFalse();
    assertThat(downloader.cancelDownload(p.getId())).isTrue();

    future.get(30, java.util.concurrent.TimeUnit.SECONDS);
    assertThat(p.getStatus()).isEqualTo(JobStatus.FAILED);
    assertThat(p.getErrorMessage()).contains("cancelled");
    assertThat(downloader.isDownloadInProgress()).isFalse();
    verify(manager, never()).initLayer(any());
  }

  @Test
  void cancelDownload_noDownloadRunning_returnsFalse() {
    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            mock(PmtilesManager.class),
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null));
    assertThat(downloader.cancelDownload("anything")).isFalse();
  }

  @Test
  void cancelDownload_afterCompletion_returnsFalse() throws Exception {
    Preload p = preload(-1, -1, 1, 1, 5);
    PmtilesDownloader downloader =
        new PmtilesDownloader(
            xyzConfig(),
            mock(PmtilesManager.class),
            mock(org.lockard.xyztilecache.store.PreloadStore.class),
            newInventory(),
            new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(Preload preload, Layer layer, Path out) {
            return new ProcessBuilder("true");
          }
        };

    downloader.startDownload(p, layer("https://example.com/tiles.pmtiles", 5)).get();
    assertThat(downloader.cancelDownload(p.getId())).isFalse();
  }

  // ── requireValidBoundingBox ───────────────────────────────────────────────

  @Test
  void requireValidBoundingBox_null_throws() {
    assertThatThrownBy(() -> PmtilesCli.requireValidBoundingBox(null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("required");
  }

  @Test
  void requireValidBoundingBox_nonFiniteValues_throws() {
    BoundingBox bbox = new BoundingBox();
    bbox.setWest(Double.NaN);
    bbox.setSouth(-90);
    bbox.setEast(180);
    bbox.setNorth(90);
    assertThatThrownBy(() -> PmtilesCli.requireValidBoundingBox(bbox))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("non-finite");
  }

  @Test
  void requireValidBoundingBox_westGeqEast_throws() {
    BoundingBox bbox = new BoundingBox();
    bbox.setWest(10);
    bbox.setSouth(-10);
    bbox.setEast(10);
    bbox.setNorth(10);
    assertThatThrownBy(() -> PmtilesCli.requireValidBoundingBox(bbox))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("range");
  }

  @Test
  void requireValidBoundingBox_southGeqNorth_throws() {
    BoundingBox bbox = new BoundingBox();
    bbox.setWest(-10);
    bbox.setSouth(5);
    bbox.setEast(10);
    bbox.setNorth(5);
    assertThatThrownBy(() -> PmtilesCli.requireValidBoundingBox(bbox))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("range");
  }

  @Test
  void requireValidBoundingBox_outOfGlobalRange_throws() {
    BoundingBox bbox = new BoundingBox();
    bbox.setWest(-181);
    bbox.setSouth(-90);
    bbox.setEast(180);
    bbox.setNorth(90);
    assertThatThrownBy(() -> PmtilesCli.requireValidBoundingBox(bbox))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("range");
  }

  // ── requireValidMaxZoom ───────────────────────────────────────────────────

  @Test
  void requireValidMaxZoom_negative_throws() {
    assertThatThrownBy(() -> PmtilesCli.requireValidMaxZoom(-1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("range");
  }

  @Test
  void requireValidMaxZoom_over22_throws() {
    assertThatThrownBy(() -> PmtilesCli.requireValidMaxZoom(23))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("range");
  }

  // ── safePathArg ───────────────────────────────────────────────────────────

  @Test
  void safePathArg_unsafeChars_throws() {
    assertThatThrownBy(() -> PmtilesCli.safePathArg(Path.of("/tmp/evil file")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("unsafe");
  }

  @Test
  void safePathArg_safePath_returnsSame() {
    String safe = PmtilesCli.safePathArg(Path.of("/tmp/tiles/region.pmtiles"));
    assertThat(safe).isEqualTo("/tmp/tiles/region.pmtiles");
  }
}
