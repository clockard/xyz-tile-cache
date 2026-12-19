package org.lockard.xyztilecache.pmtilessource;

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
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.model.Preload;
import org.lockard.xyztilecache.store.LayerStore;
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

  private PmtilesLayer layer(String urlTemplate, int maxZoom) {
    LayerProps l = new LayerProps();
    l.setId("test-layer");
    l.setName("Test Layer");
    l.setSourceType(Layer.SourceType.PMTILES);
    l.setUrlTemplate(urlTemplate);
    l.setMaxZoom(maxZoom);
    return (PmtilesLayer) l.toLayer();
  }

  private org.lockard.xyztilecache.cache.TileStorage storage() {
    return new org.lockard.xyztilecache.cache.TileStorage(xyzConfig(), null, null);
  }

  private BoundingBox box() {
    return preload(-1, -1, 1, 1, 5).getBoundingBox();
  }

  private static java.util.concurrent.CompletableFuture<Path> start(
      PmtilesDownloader downloader, Preload p, PmtilesLayer layer) {
    return downloader.enqueue(
        p.getId(), p.getName(), p.getBoundingBox(), p.getMaxZoom(), layer, null);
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
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/planet.pmtiles", 12);
    Preload p = preload(-74.0, 40.5, -73.5, 41.0, 12);
    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, newInventory(), new PmtilesSourceUrls(null));
    ProcessBuilder pb =
        downloader.buildProcess(
            p.getBoundingBox(), p.getMaxZoom(), l, tempDir.resolve("test.pmtiles"));
    assertThat(pb.command()).contains("pmtiles", "extract");
    assertThat(pb.command()).contains(l.urlTemplate());
    assertThat(pb.command()).anyMatch(a -> a.startsWith("--bbox="));
    assertThat(pb.command()).contains("--maxzoom=12");
  }

  @Test
  void buildProcess_bboxUsesUsDotSeparator() {
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/planet.pmtiles", 14);
    Preload p = preload(-73.1234, 40.5678, -73.0, 41.0, 14);
    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, newInventory(), new PmtilesSourceUrls(null));
    ProcessBuilder pb =
        downloader.buildProcess(
            p.getBoundingBox(), p.getMaxZoom(), l, tempDir.resolve("test.pmtiles"));
    String bboxArg = pb.command().stream().filter(a -> a.startsWith("--bbox=")).findFirst().get();
    assertThat(bboxArg).matches("--bbox=-?\\d+\\.\\d+,-?\\d+\\.\\d+,-?\\d+\\.\\d+,-?\\d+\\.\\d+");
  }

  @Test
  void buildProcess_capsMaxZoomToLayerMaxZoom() {
    // A mixed raster+vector preload carries a single job maxZoom driven by the raster slider.
    // The vector extract must not be asked past the vector layer's own maxZoom.
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/planet.pmtiles", 15);
    Preload p = preload(-74.0, 40.5, -73.5, 41.0, 20); // slider set to 20 for the raster layers
    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, newInventory(), new PmtilesSourceUrls(null));
    ProcessBuilder pb =
        downloader.buildProcess(
            p.getBoundingBox(), p.getMaxZoom(), l, tempDir.resolve("test.pmtiles"));
    assertThat(pb.command()).contains("--maxzoom=15");
    assertThat(pb.command()).doesNotContain("--maxzoom=20");
  }

  @Test
  void buildProcess_jobZoomBelowLayerMax_usesJobZoom() {
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/planet.pmtiles", 15);
    Preload p = preload(-74.0, 40.5, -73.5, 41.0, 10);
    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, newInventory(), new PmtilesSourceUrls(null));
    ProcessBuilder pb =
        downloader.buildProcess(
            p.getBoundingBox(), p.getMaxZoom(), l, tempDir.resolve("test.pmtiles"));
    assertThat(pb.command()).contains("--maxzoom=10");
  }

  // ── extractPath ───────────────────────────────────────────────────────────

  @Test
  void extractPath_sanitizesSpecialChars() {
    assertThat(PmtilesDownloader.extractPath(storage(), "layer", "my region/2024"))
        .isEqualTo(tempDir.resolve("layer/my_region_2024.pmtiles"));
    // A sub-source's extract is in its own directory under the STYLE layer's; a name cannot
    // leave the directory.
    assertThat(PmtilesDownloader.extractPath(storage(), "s/sources/pm", "../../x"))
        .isEqualTo(tempDir.resolve("s/sources/pm/.._.._x.pmtiles"));
  }

  @Test
  void extractPath_safeCharsUnchanged() {
    assertThat(PmtilesDownloader.extractPath(storage(), "layer", "region-A.1"))
        .isEqualTo(tempDir.resolve("layer/region-A.1.pmtiles"));
  }

  @Test
  void buildProcess_rejectsUnsafePath() {
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/tiles.pmtiles", 5);
    Preload p = preload(-1, -1, 1, 1, 5);
    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, newInventory(), new PmtilesSourceUrls(null));
    assertThatThrownBy(
            () ->
                downloader.buildProcess(
                    p.getBoundingBox(), p.getMaxZoom(), l, Path.of("/tmp/evil;injected")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ── The queue ─────────────────────────────────────────────────────────────

  @Test
  void enqueue_runsOnItsOwnThreadNotTheCommonPool() throws Exception {
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/tiles.pmtiles", 5);
    java.util.concurrent.atomic.AtomicReference<Thread> ranOn =
        new java.util.concurrent.atomic.AtomicReference<>();

    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, newInventory(), new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(
              BoundingBox bbox, int maxZoom, PmtilesLayer layer, Path out) {
            ranOn.set(Thread.currentThread());
            return new ProcessBuilder("true");
          }
        };

    failure(start(downloader, preload(-1, -1, 1, 1, 5), l));
    assertThat(ranOn.get().getName()).isEqualTo("pmtiles-extract");
    assertThat(ranOn.get()).isNotInstanceOf(java.util.concurrent.ForkJoinWorkerThread.class);
  }

  @Test
  void enqueue_success_reportsArchiveBytesToInventory() throws Exception {
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/tiles.pmtiles", 5);
    org.lockard.xyztilecache.store.TileInventoryStore inventory = newInventory();

    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, inventory, new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(
              BoundingBox bbox, int maxZoom, PmtilesLayer layer, Path out) {
            // Stand in for the real extract: produce an archive of a known size at `out`.
            return new ProcessBuilder("sh", "-c", "printf '12345678' > " + out);
          }
        };

    failure(start(downloader, preload(-1, -1, 1, 1, 5), l));

    // An archive is one file holding many tiles: bytes count, tile count does not.
    assertThat(inventory.bytes(l.effectiveId())).isEqualTo(8);
    assertThat(inventory.tiles(l.effectiveId())).isZero();
    // The new archive is announced, which opens it on every instance.
    verify(layerStore).contentChanged(l.effectiveId());
  }

  @Test
  void enqueue_failedProcess_reportsNothingToInventory() throws Exception {
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/tiles.pmtiles", 5);
    org.lockard.xyztilecache.store.TileInventoryStore inventory = newInventory();

    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, inventory, new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(
              BoundingBox bbox, int maxZoom, PmtilesLayer layer, Path out) {
            return new ProcessBuilder("false");
          }
        };

    failure(start(downloader, preload(-1, -1, 1, 1, 5), l));

    assertThat(inventory.bytes(l.effectiveId())).isZero();
  }

  @Test
  void enqueue_failedProcess_doesNotCallManager() throws Exception {
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/tiles.pmtiles", 5);

    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, newInventory(), new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(
              BoundingBox bbox, int maxZoom, PmtilesLayer layer, Path out) {
            return new ProcessBuilder("false");
          }
        };

    failure(start(downloader, preload(-1, -1, 1, 1, 5), l));
    verify(layerStore, never()).contentChanged(any());
  }

  @Test
  void enqueue_processStartFails_announcesNothing() throws Exception {
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/tiles.pmtiles", 5);

    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, newInventory(), new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(
              BoundingBox bbox, int maxZoom, PmtilesLayer layer, Path out) {
            return new ProcessBuilder("__nonexistent_command_xyz_123456__");
          }
        };

    failure(start(downloader, preload(-1, -1, 1, 1, 5), l));
    verify(layerStore, never()).contentChanged(any());
  }

  @Test
  void enqueue_whileAnotherRuns_waitsItsTurnAndThenRuns() throws Exception {
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/tiles.pmtiles", 5);

    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.atomic.AtomicInteger running =
        new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.atomic.AtomicInteger mostAtOnce =
        new java.util.concurrent.atomic.AtomicInteger();
    java.util.List<String> order = new java.util.concurrent.CopyOnWriteArrayList<>();

    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, newInventory(), new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(
              BoundingBox bbox, int maxZoom, PmtilesLayer layer, Path out) {
            mostAtOnce.accumulateAndGet(running.incrementAndGet(), Math::max);
            order.add(out.getFileName().toString());
            try {
              release.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            running.decrementAndGet();
            return new ProcessBuilder("sh", "-c", "printf 'x' > " + out);
          }
        };

    java.util.List<String> started = new java.util.concurrent.CopyOnWriteArrayList<>();
    var first = downloader.enqueue("job-1", "one", box(), 5, l, () -> started.add("one"));
    var second = downloader.enqueue("job-2", "two", box(), 5, l, () -> started.add("two"));
    var third = downloader.enqueue("job-2", "three", box(), 5, l, () -> started.add("three"));

    assertThat(second).isNotDone();
    release.countDown();

    assertThat(first.get(30, java.util.concurrent.TimeUnit.SECONDS))
        .isEqualTo(PmtilesDownloader.extractPath(storage(), "test-layer", "one"))
        .exists();
    assertThat(second.get(30, java.util.concurrent.TimeUnit.SECONDS)).exists();
    assertThat(third.get(30, java.util.concurrent.TimeUnit.SECONDS)).exists();
    assertThat(order).containsExactly("one.pmtiles", "two.pmtiles", "three.pmtiles");
    assertThat(started).containsExactly("one", "two", "three");
    assertThat(mostAtOnce.get()).isEqualTo(1);
  }

  @Test
  void cancel_waitingExtract_leavesTheQueueAtOnceAndNeverRuns() throws Exception {
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/tiles.pmtiles", 5);

    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    java.util.List<String> ran = new java.util.concurrent.CopyOnWriteArrayList<>();
    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, newInventory(), new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(
              BoundingBox bbox, int maxZoom, PmtilesLayer layer, Path out) {
            ran.add(out.getFileName().toString());
            try {
              release.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return new ProcessBuilder("true");
          }
        };

    var first = downloader.enqueue("job-1", "one", box(), 5, l, null);
    var second = downloader.enqueue("job-2", "two", box(), 5, l, null);

    assertThat(downloader.cancel("job-2")).isTrue();
    // Settled without waiting for the extract in front of it.
    assertThat(failure(second)).contains("cancelled");
    assertThat(downloader.cancel("job-2")).isFalse();

    release.countDown();
    failure(first);
    // The queue is one thread: a no-op queued now runs after everything queued before it.
    failure(downloader.enqueue("job-3", "three", box(), 5, l, null));
    assertThat(ran).containsExactly("one.pmtiles", "three.pmtiles");
  }

  @Test
  void enqueue_runtimeException_failsTheFuture() throws Exception {
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/tiles.pmtiles", 5);
    Preload p = preload(-1, -1, 1, 1, 5);

    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, newInventory(), new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(
              BoundingBox bbox, int maxZoom, PmtilesLayer layer, Path out) {
            throw new IllegalArgumentException("boundingBox is out of range");
          }
        };

    assertThat(failure(start(downloader, p, l))).contains("out of range");
  }

  // ── Cancellation ──────────────────────────────────────────────────────────

  @Test
  void cancelDownload_runningExtract_killsProcessAndFailsAsCancelled() throws Exception {
    LayerStore layerStore = mock(LayerStore.class);
    PmtilesLayer l = layer("https://example.com/tiles.pmtiles", 5);
    Preload p = preload(-1, -1, 1, 1, 5);

    java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
    PmtilesDownloader downloader =
        new PmtilesDownloader(storage(), layerStore, newInventory(), new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(
              BoundingBox bbox, int maxZoom, PmtilesLayer layer, Path out) {
            started.countDown();
            // Stands in for a long extract: without a kill this would outlive the test.
            return new ProcessBuilder("sleep", "300");
          }
        };

    java.util.concurrent.CompletableFuture<?> future = start(downloader, p, l);
    assertThat(started.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

    // A cancel aimed at a different preload must not touch this download.
    assertThat(downloader.cancel("some-other-preload")).isFalse();
    assertThat(downloader.cancel(p.getId())).isTrue();

    assertThat(failure(future)).contains("cancelled");
    verify(layerStore, never()).contentChanged(any());
  }

  @Test
  void cancelDownload_noDownloadRunning_returnsFalse() {
    PmtilesDownloader downloader =
        new PmtilesDownloader(
            storage(), mock(LayerStore.class), newInventory(), new PmtilesSourceUrls(null));
    assertThat(downloader.cancel("anything")).isFalse();
  }

  @Test
  void cancelDownload_afterCompletion_returnsFalse() throws Exception {
    Preload p = preload(-1, -1, 1, 1, 5);
    PmtilesDownloader downloader =
        new PmtilesDownloader(
            storage(), mock(LayerStore.class), newInventory(), new PmtilesSourceUrls(null)) {
          @Override
          protected ProcessBuilder buildProcess(
              BoundingBox bbox, int maxZoom, PmtilesLayer layer, Path out) {
            return new ProcessBuilder("true");
          }
        };

    failure(start(downloader, p, layer("https://example.com/tiles.pmtiles", 5)));
    assertThat(downloader.cancel(p.getId())).isFalse();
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

  /** Waits for a download; its failure message, or null when it succeeded. */
  private static String failure(java.util.concurrent.CompletableFuture<?> download)
      throws Exception {
    try {
      download.get(30, java.util.concurrent.TimeUnit.SECONDS);
      return null;
    } catch (java.util.concurrent.ExecutionException e) {
      return e.getCause().getMessage();
    }
  }
}
