package org.lockard.xyztilecache.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.LoadingCache;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.LayerProps;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.cache.CachedTile;
import org.lockard.xyztilecache.cache.TileAccessRecorder;
import org.lockard.xyztilecache.cache.TileLayerResolver;
import org.lockard.xyztilecache.cache.TileStorage;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.handler.RasterTileHandler;
import org.lockard.xyztilecache.handler.TileService;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.JobStatus;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.model.Preload;
import org.lockard.xyztilecache.model.PreloadProgress;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.pmtilessource.PmtilesDownloader;
import org.lockard.xyztilecache.pmtilessource.PmtilesManager;
import org.lockard.xyztilecache.store.InstanceRegistry;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.PreloadStore;
import org.lockard.xyztilecache.style.ProtomapsFlavors;
import org.lockard.xyztilecache.style.StyleFiles;
import org.lockard.xyztilecache.style.StyleTileHandler;
import org.lockard.xyztilecache.style.TileRenderer;
import org.mockito.ArgumentCaptor;

class PreloadServiceTest {

  @SuppressWarnings("unchecked")
  private final LoadingCache<Tile, CachedTile> tileCache = mock(LoadingCache.class);

  private LayerStore layerStore;
  private PreloadStore preloadStore;
  private PmtilesDownloader pmtilesDownloader;
  private StyleFiles styleFiles;
  private PreloadService service;
  private InstanceRegistry instances;

  @BeforeEach
  void setUp() {
    layerStore = mock(LayerStore.class);
    preloadStore = mock(PreloadStore.class);
    pmtilesDownloader = mock(PmtilesDownloader.class);
    styleFiles = mock(StyleFiles.class);
    instances = mock(InstanceRegistry.class);
    when(instances.id()).thenReturn("this-instance");
    when(instances.isAlive("this-instance")).thenReturn(true);
    // Default: the download finishes immediately and successfully. Tests that care about the
    // vector half's timing or outcome override this with their own future.
    when(pmtilesDownloader.enqueue(any(), any(), any(), anyInt(), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    XyzConfiguration configuration = new XyzConfiguration();
    configuration.setBaseTileDirectory("/tiles");
    service =
        new PreloadService(
            layerStore,
            new TileService(
                new RasterTileHandler(tileCache, mock(TileAccessRecorder.class)),
                mock(PmtilesManager.class),
                mock(StyleTileHandler.class),
                mock(ProtomapsFlavors.class),
                mock(TileRenderer.class)),
            new TileStorage(
                configuration,
                org.mockito.Mockito.mock(org.lockard.xyztilecache.store.TileInventoryStore.class),
                org.mockito.Mockito.mock(
                    org.lockard.xyztilecache.cache.CacheEvictionService.class)),
            preloadStore,
            pmtilesDownloader,
            new SimpleMeterRegistry(),
            configuration,
            new TileLayerResolver(layerStore, styleFiles),
            instances,
            event -> {});
    service.registerMetrics();
  }

  private static BoundingBox bbox() {
    return new BoundingBox(-1, -1, 1, 1, 0);
  }

  private static Layer xyzLayer(String id) {
    LayerProps l = new LayerProps();
    l.setId(id);
    l.setName(id);
    l.setSourceType(Layer.SourceType.XYZ);
    l.setUrlTemplate("http://example.com/{z}/{x}/{y}.png");
    return l.toLayer();
  }

  private static PmtilesLayer pmtilesLayer(String id, String url) {
    LayerProps l = new LayerProps();
    l.setId(id);
    l.setName(id);
    l.setSourceType(Layer.SourceType.PMTILES);
    l.setUrlTemplate(url);
    return (PmtilesLayer) l.toLayer();
  }

  // ── STYLE layers ───────────────────────────────────────────────────────────

  @Test
  void submit_styleLayer_extractsItsPmtilesSourceIntoTheSourceDirectory() throws Exception {
    var style =
        TestLayers.styleLayer(
            "s", "S", "https://x/style.json", null, 0, 0, null, 0, 0, 0, null, null);
    var manifest =
        new org.lockard.xyztilecache.style.StyleManifest(
            Map.of(
                "pm",
                new org.lockard.xyztilecache.style.StyleSource(
                    "pm", "https://x/a.pmtiles", null, 14, null, "pmtiles"),
                "x",
                new org.lockard.xyztilecache.style.StyleSource(
                    "x", "https://x/{z}/{x}/{y}.png", null, 10, null)),
            Map.of(),
            null,
            List.of(),
            Map.of(),
            false,
            List.of(),
            null);
    when(layerStore.getLayers()).thenReturn(Map.of("s", style));
    when(styleFiles.manifest("s")).thenReturn(java.util.Optional.of(manifest));

    Preload p = service.submit("t", bbox(), 5, Set.of("s"), null, null);

    assertThat(p.getLayers()).containsExactly("s");
    verify(pmtilesDownloader)
        .enqueue(
            eq(p.getId()),
            eq("t"),
            any(),
            eq(5),
            org.mockito.ArgumentMatchers.argThat(
                l ->
                    l.effectiveId().equals("s/sources/pm")
                        && l.sourceType() == Layer.SourceType.PMTILES
                        && l.urlTemplate().equals("https://x/a.pmtiles")),
            any());
  }

  // ── vector layer validation ────────────────────────────────────────────────

  @Test
  void submit_vectorLayer_noUrlTemplate_throwsIllegalArgument() {
    PmtilesLayer vec = pmtilesLayer("vec", null);
    when(layerStore.getLayers()).thenReturn(Map.of("vec", vec));
    assertThatThrownBy(() -> service.submit("t", bbox(), 5, Set.of("vec"), null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("urlTemplate");
  }

  @Test
  void submit_vectorLayer_blankUrlTemplate_throwsIllegalArgument() {
    PmtilesLayer vec = pmtilesLayer("vec", "  ");
    when(layerStore.getLayers()).thenReturn(Map.of("vec", vec));
    assertThatThrownBy(() -> service.submit("t", bbox(), 5, Set.of("vec"), null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("urlTemplate");
  }

  @Test
  void submit_severalPmtilesLayers_extractsEachAndFinishesWhenAllHave() throws Exception {
    PmtilesLayer a = pmtilesLayer("a", "https://example.com/a.pmtiles");
    PmtilesLayer b = pmtilesLayer("b", "https://example.com/b.pmtiles");
    when(layerStore.getLayers()).thenReturn(Map.of("a", a, "b", b));
    CompletableFuture<Path> first = new CompletableFuture<>();
    CompletableFuture<Path> second = new CompletableFuture<>();
    when(pmtilesDownloader.enqueue(any(), any(), any(), anyInt(), eq(a), any())).thenReturn(first);
    when(pmtilesDownloader.enqueue(any(), any(), any(), anyInt(), eq(b), any())).thenReturn(second);

    Preload result = service.submit("t", bbox(), 5, Set.of("a", "b"), null, null);

    assertThat(service.pmtilesExtractPaths(result))
        .extracting(path -> path.getParent().getFileName().toString() + "/" + path.getFileName())
        .containsExactlyInAnyOrder("a/t.pmtiles", "b/t.pmtiles");
    first.complete(null);
    assertThat(result.getStatus()).isNotIn(JobStatus.DONE, JobStatus.FAILED);
    second.complete(null);
    awaitTerminal(result);
    assertThat(result.getStatus()).isEqualTo(JobStatus.DONE);
  }

  @Test
  void submit_queuedExtract_isPendingWithAReasonUntilItsTurnComes() throws Exception {
    PmtilesLayer vec = pmtilesLayer("vec", "https://example.com/tiles.pmtiles");
    when(layerStore.getLayers()).thenReturn(Map.of("vec", vec));
    CompletableFuture<Path> download = new CompletableFuture<>();
    ArgumentCaptor<Runnable> onStart = ArgumentCaptor.forClass(Runnable.class);
    when(pmtilesDownloader.enqueue(any(), any(), any(), anyInt(), eq(vec), onStart.capture()))
        .thenReturn(download);

    Preload result = service.submit("t", bbox(), 5, Set.of("vec"), null, null);

    assertThat(result.getStatus()).isEqualTo(JobStatus.PENDING);
    assertThat(result.getErrorMessage()).isEqualTo(PreloadService.WAITING_FOR_DOWNLOAD);
    onStart.getValue().run();
    assertThat(result.getStatus()).isEqualTo(JobStatus.RUNNING);
    assertThat(result.getErrorMessage()).isNull();
    download.complete(null);
    awaitTerminal(result);
    assertThat(result.getStatus()).isEqualTo(JobStatus.DONE);
  }

  @Test
  void submit_vectorLayer_invalidBbox_throwsWithoutPersisting() {
    PmtilesLayer vec = pmtilesLayer("vec", "https://example.com/tiles.pmtiles");
    when(layerStore.getLayers()).thenReturn(Map.of("vec", vec));
    BoundingBox bad = new BoundingBox(10, -1, -10, 1, 0);
    assertThatThrownBy(() -> service.submit("t", bad, 5, Set.of("vec"), null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("range");
    verifyNoInteractions(preloadStore);
  }

  @Test
  void submit_vectorOnly_skipsRasterPreloadPass() throws Exception {
    PmtilesLayer vec = pmtilesLayer("vec", "https://example.com/tiles.pmtiles");
    when(layerStore.getLayers()).thenReturn(Map.of("vec", vec));

    Preload result = service.submit("t", bbox(), 5, Set.of("vec"), null, null);

    assertThat(result).isNotNull();
    // No raster layers → no xyz preload job is submitted, so the tile cache is never touched and
    // the PMTiles download is the only thing the job waits on.
    verifyNoInteractions(tileCache);
    awaitTerminal(result);
    assertThat(result.getStatus()).isEqualTo(JobStatus.DONE);
  }

  // ── no-op paths ────────────────────────────────────────────────────────────

  @Test
  void submit_nullLayers_throwsIllegalArgument() {
    when(layerStore.getLayers()).thenReturn(Map.of());
    assertThatThrownBy(() -> service.submit("t", bbox(), 5, null, null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("No valid layers");
  }

  @Test
  void submit_emptyLayers_throwsIllegalArgument() {
    when(layerStore.getLayers()).thenReturn(Map.of());
    assertThatThrownBy(() -> service.submit("t", bbox(), 5, Set.of(), null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("No valid layers");
  }

  @Test
  void submit_allLayersUnknown_throwsIllegalArgument() {
    when(layerStore.getLayers()).thenReturn(Map.of());
    assertThatThrownBy(() -> service.submit("t", bbox(), 5, Set.of("ghost"), null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("No valid layers");
  }

  // ── happy paths ────────────────────────────────────────────────────────────

  @Test
  void submit_validLayer_returnsPreloadAndPersists() throws Exception {
    Layer layer = xyzLayer("test");
    when(layerStore.getLayers()).thenReturn(Map.of("test", layer));

    Preload result = service.submit("my-preload", bbox(), 0, Set.of("test"), null, null);
    assertThat(result).isNotNull();
    assertThat(result.getName()).isEqualTo("my-preload");
    verify(preloadStore).addPreload(any());
  }

  @Test
  void submit_validVectorLayer_returnsPreloadAndStartsDownload() throws Exception {
    PmtilesLayer vec = pmtilesLayer("vec", "https://example.com/tiles.pmtiles");
    when(layerStore.getLayers()).thenReturn(Map.of("vec", vec));

    Preload result = service.submit("t", bbox(), 5, Set.of("vec"), null, null);
    assertThat(result).isNotNull();
    verify(pmtilesDownloader).enqueue(any(), any(), any(), anyInt(), eq(vec), any());
  }

  @Test
  void submit_nullName_autogeneratesNameFromBbox() throws Exception {
    Layer layer = xyzLayer("test");
    when(layerStore.getLayers()).thenReturn(Map.of("test", layer));

    Preload result = service.submit(null, bbox(), 5, Set.of("test"), null, null);
    assertThat(result.getName()).contains("bbox");
  }

  @Test
  void submit_blankName_autogeneratesName() throws Exception {
    Layer layer = xyzLayer("test");
    when(layerStore.getLayers()).thenReturn(Map.of("test", layer));

    Preload result = service.submit("  ", bbox(), 5, Set.of("test"), null, null);
    assertThat(result.getName()).contains("bbox");
  }

  @Test
  void submit_nullAllowedUsers_defaultsToEmpty() throws Exception {
    Layer layer = xyzLayer("test");
    when(layerStore.getLayers()).thenReturn(Map.of("test", layer));

    Preload result = service.submit("t", bbox(), 0, Set.of("test"), null, null);
    assertThat(result.getAllowedUsers()).isEmpty();
  }

  @Test
  void submit_nullAllowedGroups_defaultsToEmpty() throws Exception {
    Layer layer = xyzLayer("test");
    when(layerStore.getLayers()).thenReturn(Map.of("test", layer));

    Preload result = service.submit("t", bbox(), 0, Set.of("test"), null, null);
    assertThat(result.getAllowedGroups()).isEmpty();
  }

  // ── status / progress ─────────────────────────────────────────────────────

  private static void awaitTerminal(Preload preload) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline) {
      if (preload.getStatus() == JobStatus.DONE || preload.getStatus() == JobStatus.FAILED) {
        return;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("Preload did not reach a terminal status: " + preload.getStatus());
  }

  @Test
  void rasterPreload_tracksProgressAndTimestampsThroughDone() throws Exception {
    Layer layer = xyzLayer("test");
    when(layerStore.getLayers()).thenReturn(Map.of("test", layer));
    when(tileCache.get(any())).thenReturn(new CachedTile(new byte[] {1}, false));

    // maxZoom 0 → exactly one tile, so the counters are deterministic.
    Preload result = service.submit("t", bbox(), 0, Set.of("test"), null, null);
    awaitTerminal(result);

    assertThat(result.getStatus()).isEqualTo(JobStatus.DONE);
    assertThat(result.getTotalTiles()).isEqualTo(1);
    assertThat(result.getCompletedTiles()).isEqualTo(1);
    assertThat(result.getFailedTiles()).isZero();
    assertThat(result.getStartedAt()).isNotNull();
    assertThat(result.getFinishedAt()).isNotNull();

    PreloadProgress progress = service.progressFor(result);
    assertThat(progress.totalTiles()).isEqualTo(1);
    assertThat(progress.completedTiles()).isEqualTo(1);
    assertThat(progress.percentComplete()).isEqualTo(100);
  }

  @Test
  void rasterPreload_countsFailedTilesSeparately() throws Exception {
    Layer layer = xyzLayer("test");
    when(layerStore.getLayers()).thenReturn(Map.of("test", layer));
    when(tileCache.get(any())).thenThrow(new IllegalStateException("source down"));

    Preload result = service.submit("t", bbox(), 0, Set.of("test"), null, null);
    awaitTerminal(result);

    // A tile that fails is logged and skipped, so the job still completes.
    assertThat(result.getStatus()).isEqualTo(JobStatus.DONE);
    assertThat(result.getFailedTiles()).isEqualTo(1);
    assertThat(result.getCompletedTiles()).isZero();
    assertThat(service.progressFor(result).percentComplete()).isEqualTo(100);
  }

  // ── mixed raster + vector jobs ────────────────────────────────────────────

  @Test
  void mixedPreload_vectorFinishesFirst_staysRunningUntilRasterDone() throws Exception {
    Layer raster = xyzLayer("test");
    PmtilesLayer vec = pmtilesLayer("vec", "https://example.com/tiles.pmtiles");
    when(layerStore.getLayers()).thenReturn(Map.of("test", raster, "vec", vec));
    // Vector download is already complete when submit returns; the raster pass is still blocked.
    CountDownLatch releaseRaster = new CountDownLatch(1);
    when(tileCache.get(any()))
        .thenAnswer(
            invocation -> {
              releaseRaster.await();
              return new CachedTile(new byte[] {1}, false);
            });

    Preload result = service.submit("t", bbox(), 0, Set.of("test", "vec"), null, null);

    // The completed vector half must not carry the whole job to DONE on its own.
    assertThat(result.getStatus()).isNotEqualTo(JobStatus.DONE);
    Thread.sleep(100);
    assertThat(result.getStatus()).isNotEqualTo(JobStatus.DONE);

    releaseRaster.countDown();
    awaitTerminal(result);
    assertThat(result.getStatus()).isEqualTo(JobStatus.DONE);
    assertThat(result.getCompletedTiles()).isEqualTo(1);
  }

  @Test
  void mixedPreload_rasterFinishesFirst_staysRunningUntilVectorDone() throws Exception {
    Layer raster = xyzLayer("test");
    PmtilesLayer vec = pmtilesLayer("vec", "https://example.com/tiles.pmtiles");
    when(layerStore.getLayers()).thenReturn(Map.of("test", raster, "vec", vec));
    when(tileCache.get(any())).thenReturn(new CachedTile(new byte[] {1}, false));
    CompletableFuture<Path> download = new CompletableFuture<>();
    when(pmtilesDownloader.enqueue(any(), any(), any(), anyInt(), eq(vec), any()))
        .thenReturn(download);

    Preload result = service.submit("t", bbox(), 0, Set.of("test", "vec"), null, null);

    awaitTileCounts(result);
    assertThat(result.getStatus()).isNotEqualTo(JobStatus.DONE);

    download.complete(null);
    awaitTerminal(result);
    assertThat(result.getStatus()).isEqualTo(JobStatus.DONE);
  }

  @Test
  void mixedPreload_vectorFails_wholeJobFails() throws Exception {
    Layer raster = xyzLayer("test");
    PmtilesLayer vec = pmtilesLayer("vec", "https://example.com/tiles.pmtiles");
    when(layerStore.getLayers()).thenReturn(Map.of("test", raster, "vec", vec));
    when(tileCache.get(any())).thenReturn(new CachedTile(new byte[] {1}, false));
    when(pmtilesDownloader.enqueue(any(), any(), any(), anyInt(), eq(vec), any()))
        .thenReturn(
            CompletableFuture.failedFuture(new IllegalStateException("pmtiles extract failed")));

    Preload result = service.submit("t", bbox(), 0, Set.of("test", "vec"), null, null);
    awaitTerminal(result);

    assertThat(result.getStatus()).isEqualTo(JobStatus.FAILED);
    assertThat(result.getErrorMessage()).contains("pmtiles extract failed");
    // The raster half still ran to completion and its counts were kept.
    assertThat(result.getCompletedTiles()).isEqualTo(1);
  }

  /** Waits for the raster half to record its tile counts onto the preload. */
  private static void awaitTileCounts(Preload preload) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (System.currentTimeMillis() < deadline) {
      if (preload.getCompletedTiles() + preload.getFailedTiles() >= preload.getTotalTiles()
          && preload.getTotalTiles() > 0) {
        return;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("Raster half never finished");
  }

  @Test
  void progressFor_vectorOnlyPreload_isNull() throws Exception {
    PmtilesLayer vec = pmtilesLayer("vec", "https://example.com/tiles.pmtiles");
    when(layerStore.getLayers()).thenReturn(Map.of("vec", vec));

    Preload result = service.submit("t", bbox(), 5, Set.of("vec"), null, null);
    assertThat(service.progressFor(result)).isNull();
  }

  @Test
  void progressFor_finishedPreload_usesPersistedCounts() {
    Preload preload = new Preload();
    preload.setId("restored");
    preload.setTotalTiles(4);
    preload.setCompletedTiles(2);
    preload.setFailedTiles(1);

    PreloadProgress progress = service.progressFor(preload);
    assertThat(progress.totalTiles()).isEqualTo(4);
    assertThat(progress.percentComplete()).isEqualTo(75);
  }

  @Test
  void failInterruptedPreloads_failsUnfinishedJobsOfInstancesThatAreGone() throws Exception {
    Preload old = stored("old", JobStatus.RUNNING, null);
    Preload dead = stored("dead", JobStatus.PENDING, "stopped-instance");
    Preload alive = stored("alive", JobStatus.RUNNING, "other-instance");
    Preload done = stored("done", JobStatus.DONE, "stopped-instance");
    when(instances.isAlive("other-instance")).thenReturn(true);
    when(preloadStore.listPreloads()).thenReturn(List.of(old, dead, alive, done));

    service.failInterruptedPreloads();

    assertThat(old.getStatus()).isEqualTo(JobStatus.FAILED);
    assertThat(old.getErrorMessage()).contains("restart");
    assertThat(dead.getStatus()).isEqualTo(JobStatus.FAILED);
    assertThat(alive.getStatus()).as("its instance is running").isEqualTo(JobStatus.RUNNING);
    assertThat(done.getStatus()).isEqualTo(JobStatus.DONE);
  }

  @Test
  void failInterruptedPreloads_decidesOnTheStoredRecord() throws Exception {
    // This instance's copy still says RUNNING; the job finished on its instance, which then
    // stopped.
    Preload stale = new Preload();
    stale.setId("p");
    stale.setStatus(JobStatus.RUNNING);
    stale.setInstanceId("stopped-instance");
    Preload stored = stored("p", JobStatus.DONE, "stopped-instance");
    when(preloadStore.listPreloads()).thenReturn(List.of(stale));

    service.failInterruptedPreloads();

    assertThat(stored.getStatus()).isEqualTo(JobStatus.DONE);
  }

  @Test
  void submit_recordsTheInstanceRunningTheJob() throws Exception {
    when(layerStore.getLayers()).thenReturn(Map.of("osm", xyzLayer("osm")));

    Preload result = service.submit("t", bbox(), 0, Set.of("osm"), null, null);

    assertThat(result.getInstanceId()).isEqualTo("this-instance");
  }

  @Test
  void syncJobs_cancelsAJobWhoseRecordAnotherInstanceDeleted() throws Exception {
    when(layerStore.getLayers()).thenReturn(Map.of("osm", xyzLayer("osm")));
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger fetched = new AtomicInteger();
    when(tileCache.get(any()))
        .thenAnswer(
            inv -> {
              fetched.incrementAndGet();
              release.await(5, TimeUnit.SECONDS);
              return new CachedTile(new byte[0], false);
            });
    Preload result = service.submit("t", bbox(), 6, Set.of("osm"), null, null);
    org.awaitility.Awaitility.await().until(() -> fetched.get() > 0);

    // The (mocked) store has no such preload: as after another instance removed the record.
    service.syncJobs();
    release.countDown();

    org.awaitility.Awaitility.await()
        .untilAsserted(() -> assertThat(service.cancel(result.getId())).isFalse());
    assertThat(result.getStatus()).isEqualTo(JobStatus.FAILED);
    assertThat(result.getErrorMessage()).contains("cancelled");
  }

  @Test
  void syncJobs_writesTheTileCountsOfARunningJob() throws Exception {
    when(layerStore.getLayers()).thenReturn(Map.of("osm", xyzLayer("osm")));
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger fetched = new AtomicInteger();
    when(tileCache.get(any()))
        .thenAnswer(
            inv -> {
              if (fetched.incrementAndGet() > 1) release.await(5, TimeUnit.SECONDS);
              return new CachedTile(new byte[0], false);
            });
    // Stubbed before the job's threads use the store.
    when(preloadStore.findById(any())).thenReturn(java.util.Optional.of(new Preload()));
    Preload result = service.submit("t", bbox(), 6, Set.of("osm"), null, null);
    org.awaitility.Awaitility.await().until(() -> service.progressFor(result).completedTiles() > 0);
    try {
      service.syncJobs();

      assertThat(result.getStatus()).isEqualTo(JobStatus.RUNNING);
      assertThat(result.getTotalTiles()).isPositive();
      assertThat(result.getCompletedTiles()).isPositive();
      verify(preloadStore, org.mockito.Mockito.atLeast(2)).update(result);
    } finally {
      release.countDown();
    }
  }

  /** A preload in the (mocked) store: {@code change} is applied to it. */
  private Preload stored(String id, JobStatus status, String instanceId) throws Exception {
    Preload preload = new Preload();
    preload.setId(id);
    preload.setStatus(status);
    preload.setInstanceId(instanceId);
    org.mockito.Mockito.doAnswer(
            inv -> {
              inv.<java.util.function.Consumer<Preload>>getArgument(1).accept(preload);
              return null;
            })
        .when(preloadStore)
        .change(eq(id), any());
    return preload;
  }

  // ── cancellation ──────────────────────────────────────────────────────────

  @Test
  void cancel_runningRasterPreload_stopsFetchingRemainingTiles() throws Exception {
    Layer layer = xyzLayer("test");
    when(layerStore.getLayers()).thenReturn(Map.of("test", layer));

    // Every fetch parks until the test releases it, so the cancel lands while the job is running
    // and only the in-flight fetches (bounded by preloadConcurrency) can get past it.
    CountDownLatch fetchStarted = new CountDownLatch(1);
    CountDownLatch releaseFetches = new CountDownLatch(1);
    AtomicInteger fetched = new AtomicInteger();
    when(tileCache.get(any()))
        .thenAnswer(
            invocation -> {
              fetched.incrementAndGet();
              fetchStarted.countDown();
              releaseFetches.await();
              return new CachedTile(new byte[] {1}, false);
            });

    // A global bbox to zoom 8 is tens of thousands of tiles: far more than can slip through.
    BoundingBox global = BoundingBox.of(-180, -85, 180, 85);

    Preload result = service.submit("t", global, 8, Set.of("test"), null, null);
    assertThat(fetchStarted.await(10, TimeUnit.SECONDS)).isTrue();

    assertThat(service.cancel(result.getId())).isTrue();
    releaseFetches.countDown();
    awaitTerminal(result);

    assertThat(result.getTotalTiles()).isGreaterThan(1000);
    assertThat(fetched.get())
        .isLessThanOrEqualTo(new XyzConfiguration().getPreloadConcurrency())
        .isPositive();
    assertThat(result.getStatus()).isEqualTo(JobStatus.FAILED);
    assertThat(result.getErrorMessage()).contains("cancelled");
  }

  @Test
  void cancel_runningVectorPreload_killsTheDownload() throws Exception {
    PmtilesLayer vec = pmtilesLayer("vec", "https://example.com/tiles.pmtiles");
    when(layerStore.getLayers()).thenReturn(Map.of("vec", vec));
    CompletableFuture<Path> download = new CompletableFuture<>();
    when(pmtilesDownloader.enqueue(any(), any(), any(), anyInt(), eq(vec), any()))
        .thenReturn(download);

    Preload result = service.submit("t", bbox(), 5, Set.of("vec"), null, null);

    assertThat(service.cancel(result.getId())).isTrue();
    verify(pmtilesDownloader).cancel(result.getId());
    download.complete(null);
  }

  @Test
  void cancel_unknownPreload_returnsFalse() {
    assertThat(service.cancel("does-not-exist")).isFalse();
    assertThat(service.cancel(null)).isFalse();
  }

  @Test
  void cancel_finishedPreload_returnsFalse() throws Exception {
    Layer layer = xyzLayer("test");
    when(layerStore.getLayers()).thenReturn(Map.of("test", layer));
    when(tileCache.get(any())).thenReturn(new CachedTile(new byte[] {1}, false));

    Preload result = service.submit("t", bbox(), 0, Set.of("test"), null, null);
    awaitTerminal(result);

    // The flag is dropped when the job ends, so completed jobs are not reported as cancellable.
    assertThat(service.cancel(result.getId())).isFalse();
  }

  // ── preloadXyzTiles ───────────────────────────────────────────────────────

  @Test
  void preloadXyzTiles_unknownLayer_doesNothing() {
    when(layerStore.getLayers()).thenReturn(Map.of());
    service.preloadXyzTiles(Set.of("nonexistent"), bbox());
    verifyNoInteractions(tileCache);
  }

  @Test
  void preloadXyzTiles_vectorPmtilesLayer_skipped() {
    PmtilesLayer vec = pmtilesLayer("vec", "/some/file.pmtiles");
    when(layerStore.getLayers()).thenReturn(Map.of("vec", vec));
    service.preloadXyzTiles(Set.of("vec"), bbox());
    verifyNoInteractions(tileCache);
  }
}
