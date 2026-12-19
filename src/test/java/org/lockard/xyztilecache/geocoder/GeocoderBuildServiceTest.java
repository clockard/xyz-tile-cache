package org.lockard.xyztilecache.geocoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.cache.UpstreamThrottle;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.geocoder.GeocoderArea.GeoBox;
import org.lockard.xyztilecache.geocoder.GeocoderArea.Source;
import org.lockard.xyztilecache.geocoder.GeocoderArea.Status;
import org.lockard.xyztilecache.geocoder.GeocoderBuildService.AreaRequest;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.JobStatus;
import org.lockard.xyztilecache.model.Preload;
import org.lockard.xyztilecache.model.PreloadFinishedEvent;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

/** GeocoderBuildService without Spring: validation, jobs, preloads, recovery, extracts. */
class GeocoderBuildServiceTest {

  @TempDir Path dir;
  XyzConfiguration config;
  GeocoderAreaStore store;
  GeocoderService geocoder;
  VectorTilesConnector vector;
  OsmExtractFiles files;
  GeocoderBuildService builds;

  /** A source with nothing in it (and boundaries, so no country outlines are loaded). */
  static final FeatureReader EMPTY =
      new FeatureReader() {
        @Override
        public Capabilities capabilities() {
          return new Capabilities(true, false);
        }

        @Override
        public void forEach(FeatureConsumer consumer) {}
      };

  static final GeoBox BOX = new GeoBox(9.8, 49.8, 10.2, 50.2);

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() throws Exception {
    config = new XyzConfiguration();
    config.setBaseTileDirectory(dir.toString());
    config.setMinFreeDiskBytes(0);
    config
        .getGeocoder()
        .setOgr2ogrCommand(
            GeocoderTestData.stubOgr2ogr(Files.createDirectories(dir.resolve("tool"))).toString());
    store = new GeocoderAreaStore(config, JsonMapper.builder().build());
    store.init();
    geocoder = new GeocoderService(config, store, new LayerAccessService(config));
    vector = mock(VectorTilesConnector.class);
    when(vector.id()).thenReturn(Source.VECTOR_TILES);
    when(vector.buildsOnCreate()).thenReturn(true);
    when(vector.rebuildable()).thenReturn(true);
    when(vector.readsPreloadedTiles()).thenReturn(true);
    when(vector.startDownload(any())).thenReturn(java.util.Optional.empty());
    files =
        new OsmExtractFiles(
            config,
            geocoder,
            new org.lockard.xyztilecache.service.HttpFetcher(config, new UpstreamThrottle(config)));
    GeocoderSources sources =
        new GeocoderSources(
            List.of(new PbfUrlConnector(files, config), new PbfUploadConnector(files), vector));
    builds =
        new GeocoderBuildService(
            config,
            store,
            geocoder,
            sources,
            GeocoderTestData.pipeline(),
            files,
            new org.lockard.xyztilecache.store.InstanceRegistry(config));
  }

  @AfterEach
  void tearDown() throws Exception {
    builds.shutdown();
    store.close();
  }

  static AreaRequest req(
      String id, String name, GeoBox bbox, Source source, String url, String layer, Boolean build) {
    return new AreaRequest(id, name, bbox, source, url, layer, null, null, null, build, null);
  }

  GeocoderArea await(String id) throws Exception {
    for (int i = 0; i < 200; i++) {
      GeocoderArea a = store.find(id).orElseThrow();
      if ((a.status() == Status.READY || a.status() == Status.FAILED)
          && builds.progress(id).isEmpty()) {
        return a;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("not built");
  }

  @Test
  void validatesRequests() throws Exception {
    assertThatThrownBy(() -> builds.create(req("a", null, null, null, null, null, null)))
        .hasMessageContaining("source");
    assertThatThrownBy(
            () -> builds.create(req("a", null, null, Source.PBF_URL, "ht tp://x", null, null)))
        .hasMessageContaining("not a valid URL");
    assertThatThrownBy(
            () -> builds.create(req("a", null, null, Source.PBF_URL, "ftp://host/x", null, null)))
        .hasMessageContaining("http(s)");
    assertThatThrownBy(
            () -> builds.create(req("a", null, null, Source.PBF_URL, "http:///x", null, null)))
        .hasMessageContaining("http(s)");
    assertThat(store.list()).isEmpty();
  }

  @Test
  void derivesUniqueIdsFromNames() throws Exception {
    assertThat(
            builds.create(req(null, "Big City!", null, Source.PBF_UPLOAD, null, null, null)).id())
        .isEqualTo("big-city");
    assertThat(builds.create(req(" ", "Big City", null, Source.PBF_UPLOAD, null, null, null)).id())
        .isEqualTo("big-city-2");
    assertThat(builds.create(req(null, null, null, Source.PBF_UPLOAD, null, null, null)).id())
        .isEqualTo("area");
    assertThat(
            builds
                .create(req(null, "x".repeat(80), null, Source.PBF_UPLOAD, null, null, null))
                .id())
        .hasSize(56);
    assertThat(store.find("area").orElseThrow().name()).isEqualTo("area");
  }

  @Test
  void updatesKeepWhatIsNotGiven() throws Exception {
    builds.create(req("u", "Name", BOX, Source.PBF_UPLOAD, null, null, null));
    GeocoderArea changed =
        builds.update(
            "u",
            new AreaRequest(
                null, " ", null, null, null, null, null, List.of("alice"), null, null, null));
    assertThat(changed.name()).isEqualTo("Name");
    assertThat(changed.bbox()).isEqualTo(BOX);
    assertThat(changed.allowedUsers()).containsExactly("alice");
    changed =
        builds.update(
            "u",
            new AreaRequest(
                null,
                "New",
                null,
                Source.PBF_URL,
                "https://example.com/a.pbf",
                "",
                3,
                null,
                List.of("g"),
                null,
                null));
    assertThat(changed.source()).isEqualTo(Source.PBF_URL);
    assertThat(changed.vectorLayerId()).isNull();
    assertThat(changed.allowedGroups()).containsExactly("g");
    assertThatThrownBy(() -> builds.update("nope", req(null, null, null, null, null, null, null)))
        .isInstanceOf(NoSuchElementException.class);
    assertThatThrownBy(() -> builds.delete("nope")).isInstanceOf(NoSuchElementException.class);
    assertThatThrownBy(() -> builds.build("nope")).isInstanceOf(NoSuchElementException.class);
    assertThatThrownBy(() -> builds.upload("nope", new ByteArrayInputStream(new byte[0])))
        .isInstanceOf(NoSuchElementException.class);
  }

  @Test
  void uploadSwitchesSourceAndBuilds() throws Exception {
    builds.create(req("up", "Up", null, Source.PBF_URL, "https://example.com/a.pbf", null, false));
    assertThat(store.find("up").orElseThrow().status()).isEqualTo(Status.PENDING);
    builds.upload("up", Files.newInputStream(GeocoderTestData.osmFile()));
    GeocoderArea built = await("up");
    assertThat(built.source()).isEqualTo(Source.PBF_UPLOAD);
    assertThat(built.status()).isEqualTo(Status.READY);
    assertThat(built.bbox()).isNotNull();
    assertThat(files.sourceFile("up"))
        .hasValueSatisfying(p -> assertThat(p.getFileName().toString()).isEqualTo("source.osm"));
  }

  @Test
  void oneBuildAtATimePerArea() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    when(vector.open(any(), any(), any()))
        .thenAnswer(
            inv -> {
              release.await(10, TimeUnit.SECONDS);
              return EMPTY;
            });
    builds.create(req("v", "V", BOX, Source.VECTOR_TILES, null, "vec", null));
    for (int i = 0;
        i < 100
            && builds.progress("v").map(p -> !p.phase().equals("queued")).orElse(false) == false;
        i++) {
      Thread.sleep(10);
    }
    assertThatThrownBy(() -> builds.build("v")).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> builds.upload("v", new ByteArrayInputStream(new byte[0])))
        .isInstanceOf(IllegalStateException.class);
    release.countDown();
    assertThat(await("v").status()).isEqualTo(Status.READY);
  }

  @Test
  void failedRebuildKeepsTheIndex() throws Exception {
    when(vector.open(any(), any(), any())).thenReturn(EMPTY);
    builds.create(req("r", "R", BOX, Source.VECTOR_TILES, null, "vec", null));
    assertThat(await("r").status()).isEqualTo(Status.READY);
    when(vector.open(any(), any(), any())).thenThrow(new java.io.IOException("tiles gone"));
    builds.build("r");
    GeocoderArea after = await("r");
    assertThat(after.status()).isEqualTo(Status.READY);
    assertThat(after.error()).contains("still serving").contains("tiles gone");
    // Without a previous index it is FAILED.
    builds.create(req("f", "F", BOX, Source.VECTOR_TILES, null, "vec", null));
    assertThat(await("f").status()).isEqualTo(Status.FAILED);
  }

  @Test
  void uploadAreasNeedAnExtractAndOfflineUrlsNeedOneOnDisk() throws Exception {
    builds.create(req("p", "P", null, Source.PBF_UPLOAD, null, null, null));
    assertThatThrownBy(() -> builds.build("p")).isInstanceOf(IllegalStateException.class);
    config.setOffline(true);
    builds.create(
        req("o", "O", null, Source.PBF_URL, "https://example.invalid/x.osm.pbf", null, null));
    GeocoderArea offline = await("o");
    assertThat(offline.status()).isEqualTo(Status.FAILED);
    assertThat(offline.error()).contains("Offline mode");
    // With an extract on disk it builds from that.
    Files.copy(GeocoderTestData.osmFile(), geocoder.areaDir("o").resolve("source.osm"));
    builds.build("o");
    assertThat(await("o").status()).isEqualTo(Status.READY);
  }

  @Test
  @SuppressWarnings("unchecked")
  void areasOfAPreloadWaitForIt() throws Exception {
    org.lockard.xyztilecache.store.PreloadStore preloadStore =
        mock(org.lockard.xyztilecache.store.PreloadStore.class);
    ObjectProvider<org.lockard.xyztilecache.store.PreloadStore> st = mock(ObjectProvider.class);
    when(st.getIfAvailable()).thenReturn(preloadStore);
    builds.setPreloadStore(st);
    when(preloadStore.findById(any())).thenReturn(java.util.Optional.empty());
    Preload p1 = preload("p1", "Pre", 16, List.of("vec"), List.of("bob"));
    Preload p2 = preload("p2", "Pre", 16, List.of("vec"), List.of("bob"));
    Preload p3 = preload("p3", "Gone", 9, List.of("vec"), List.of());
    for (Preload p : List.of(p1, p2, p3)) {
      when(preloadStore.findById(p.getId())).thenReturn(java.util.Optional.of(p));
    }

    // What the request leaves out comes from the preload: name, bbox, zoom (capped), ACL.
    GeocoderArea waiting = builds.create(forPreload("p1", Source.VECTOR_TILES, "vec"));
    assertThat(waiting.status()).isEqualTo(Status.PENDING);
    assertThat(waiting.preloadId()).isEqualTo("p1");
    assertThat(waiting.name()).isEqualTo("Pre");
    assertThat(waiting.bbox()).isEqualTo(new GeoBox(9.9, 49.9, 10.1, 50.1));
    assertThat(waiting.vectorMaxZoom()).isEqualTo(14);
    assertThat(waiting.allowedUsers()).containsExactly("bob");
    // The preload fetches the tiles: the source starts no download of its own.
    verify(vector, never()).startDownload(any());
    GeocoderArea second = builds.create(forPreload("p2", Source.VECTOR_TILES, "vec"));
    assertThat(second.id()).isNotEqualTo(waiting.id());
    assertThat(builds.create(forPreload("p3", Source.VECTOR_TILES, "vec")).vectorMaxZoom())
        .isEqualTo(9);

    // Refused: an unknown preload, a layer it does not fetch, a source that reads no tiles.
    assertThatThrownBy(() -> builds.create(forPreload("nope", Source.VECTOR_TILES, "vec")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("preloadId");
    assertThatThrownBy(() -> builds.create(forPreload("p1", Source.VECTOR_TILES, "other")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("vectorLayerId");
    assertThatThrownBy(() -> builds.create(forPreload("p1", Source.PBF_URL, null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("preloadId");

    // A failed preload fails its area, a finished one builds it.
    p1.markStatus(JobStatus.FAILED, "boom");
    builds.onPreloadFinished(new PreloadFinishedEvent(p1));
    assertThat(store.find(waiting.id()).orElseThrow().error()).contains("boom");
    when(vector.open(any(), any(), any())).thenReturn(EMPTY);
    p2.markStatus(JobStatus.DONE, null);
    builds.onPreloadFinished(new PreloadFinishedEvent(p2));
    GeocoderArea built = await(second.id());
    assertThat(built.status()).isEqualTo(Status.READY);
    assertThat(built.preloadId()).isNull();

    // A preload that finished before its area was created (two requests): built right away.
    GeocoderArea late = builds.create(forPreload("p2", Source.VECTOR_TILES, "vec"));
    assertThat(await(late.id()).status()).isEqualTo(Status.READY);

    // Without the event (the preload ran on another instance, or was deleted): the sync tick.
    when(preloadStore.findById("p3")).thenReturn(java.util.Optional.empty());
    builds.syncJobs();
    GeocoderArea orphan =
        store.list().stream().filter(a -> a.name().equals("Gone")).findFirst().orElseThrow();
    assertThat(orphan.status()).isEqualTo(Status.FAILED);
    assertThat(orphan.error()).contains("deleted");
    Preload p4 = preload("p4", "Elsewhere", 12, List.of("vec"), List.of());
    when(preloadStore.findById("p4")).thenReturn(java.util.Optional.of(p4));
    GeocoderArea remote = builds.create(forPreload("p4", Source.VECTOR_TILES, "vec"));
    builds.syncJobs();
    assertThat(store.find(remote.id()).orElseThrow().status()).isEqualTo(Status.PENDING);
    p4.markStatus(JobStatus.DONE, null);
    builds.syncJobs();
    assertThat(await(remote.id()).status()).isEqualTo(Status.READY);
  }

  private static AreaRequest forPreload(String preloadId, Source source, String layer) {
    return new AreaRequest(
        null,
        null,
        null,
        source,
        source == Source.PBF_URL ? "https://example.com/x.osm.pbf" : null,
        layer,
        null,
        null,
        null,
        null,
        preloadId);
  }

  private static Preload preload(
      String id, String name, int maxZoom, List<String> layers, List<String> users) {
    BoundingBox bbox = new BoundingBox();
    bbox.setWest(9.9);
    bbox.setSouth(49.9);
    bbox.setEast(10.1);
    bbox.setNorth(50.1);
    Preload p = new Preload();
    p.setId(id);
    p.setName(name);
    p.setBoundingBox(bbox);
    p.setMaxZoom(maxZoom);
    p.setLayers(layers);
    p.setAllowedUsers(users);
    return p;
  }

  @Test
  void restartRecovery() throws Exception {
    GeocoderArea base =
        new GeocoderArea(
            "b",
            "B",
            BOX,
            Source.PBF_UPLOAD,
            null,
            null,
            null,
            null,
            null,
            Status.BUILDING,
            null,
            0,
            null,
            null,
            null);
    store.put(base);
    store.put(
        new GeocoderArea(
            "w",
            "W",
            BOX,
            Source.VECTOR_TILES,
            null,
            "v",
            null,
            null,
            null,
            Status.PENDING,
            null,
            0,
            null,
            "p",
            null));
    store.put(
        new GeocoderArea(
            "k",
            "K",
            BOX,
            Source.PBF_UPLOAD,
            null,
            null,
            null,
            null,
            null,
            Status.PENDING,
            null,
            0,
            null,
            null,
            null));
    // "b" had a previous index, plus leftovers of the interrupted build.
    Path idx = geocoder.newIndexDir("b");
    GeocoderTestData.buildIndex(idx, dir);
    geocoder.activate("b", idx);
    Files.createDirectories(geocoder.areaDir("b").resolve("work-1"));
    Files.createDirectories(geocoder.areaDir("b").resolve("index-stale"));
    Files.createDirectories(geocoder.areaDir("b").resolve("import-x"));
    Files.writeString(geocoder.areaDir("b").resolve("download.tmp"), "x");
    builds.recoverInterrupted();
    assertThat(store.find("b").orElseThrow().status()).isEqualTo(Status.READY);
    assertThat(store.find("w").orElseThrow().status()).isEqualTo(Status.FAILED);
    assertThat(store.find("w").orElseThrow().preloadId()).isNull();
    assertThat(store.find("k").orElseThrow().status()).isEqualTo(Status.PENDING);
    try (var children = Files.list(geocoder.areaDir("b"))) {
      assertThat(children.map(p -> p.getFileName().toString()).toList())
          .containsExactlyInAnyOrder("current", idx.getFileName().toString());
    }
  }

  @Test
  void sniffsExtracts() throws Exception {
    Path f = dir.resolve("f");
    Files.write(
        f, new byte[] {0, 0, 0, 14, 0x0A, 9, 'O', 'S', 'M', 'H', 'e', 'a', 'd', 'e', 'r', 0x18, 0});
    assertThat(OsmExtractFiles.sniff(f)).isEqualTo("pbf");
    Files.writeString(f, "﻿  <osm version=\"0.6\">", StandardCharsets.UTF_8);
    assertThat(OsmExtractFiles.sniff(f)).isEqualTo("xml");
    Files.write(f, new byte[] {0x1f, (byte) 0x8b, 8, 0});
    assertThatThrownBy(() -> OsmExtractFiles.sniff(f)).hasMessageContaining("Compressed");
    Files.write(f, "BZh91AY".getBytes(StandardCharsets.US_ASCII));
    assertThatThrownBy(() -> OsmExtractFiles.sniff(f)).hasMessageContaining("Compressed");
    Files.write(f, "hello".getBytes(StandardCharsets.US_ASCII));
    assertThatThrownBy(() -> OsmExtractFiles.sniff(f)).hasMessageContaining("Not an OSM extract");
  }

  @Test
  void missingOgr2ogrFailsTheBuild() throws Exception {
    config.getGeocoder().setOgr2ogrCommand(dir.resolve("no-such-ogr2ogr").toString());
    builds.create(req("t", "T", null, Source.PBF_UPLOAD, null, null, null));
    builds.upload("t", Files.newInputStream(GeocoderTestData.osmFile()));
    GeocoderArea failed = await("t");
    assertThat(failed.status()).isEqualTo(Status.FAILED);
    assertThat(failed.error()).contains("not available");
    // A tool that fails.
    Path failing = dir.resolve("fail.sh");
    Files.writeString(failing, "#!/bin/sh\necho 'ERROR 1: broken extract'\nexit 1\n");
    failing.toFile().setExecutable(true);
    config.getGeocoder().setOgr2ogrCommand(failing.toString());
    builds.build("t");
    assertThat(await("t").error()).contains("broken extract");
    // A configured osmconf path is used as given.
    config.getGeocoder().setOgr2ogrCommand(GeocoderTestData.stubOgr2ogr(dir).toString());
    config.getGeocoder().setOsmconf(dir.resolve("custom.ini").toString());
    builds.build("t");
    assertThat(await("t").status()).isEqualTo(Status.READY);
  }

  @Test
  void deletingStopsAndRemoves() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    when(vector.open(any(), any(), any()))
        .thenAnswer(
            inv -> {
              started.countDown();
              BuildProgress p = inv.getArgument(2);
              for (int i = 0; i < 500 && !p.cancelled(); i++) Thread.sleep(10);
              throw new InterruptedException("Build cancelled.");
            });
    builds.create(req("d", "D", BOX, Source.VECTOR_TILES, null, "vec", null));
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    builds.delete("d");
    for (int i = 0; i < 200 && builds.progress("d").isPresent(); i++) Thread.sleep(10);
    assertThat(store.find("d")).isEmpty();
    assertThat(geocoder.areaDir("d")).doesNotExist();
  }

  @Test
  void indexesWorldDownloads() throws Exception {
    org.lockard.xyztilecache.model.Layer layer =
        TestLayers.pmtilesLayer(
            "protomaps",
            "Protomaps",
            "https://example.com/{date}.pmtiles",
            null,
            15,
            0,
            5,
            List.of(),
            List.of("team"));
    when(vector.isVector(layer)).thenReturn(true);
    when(vector.open(any(), any(), any())).thenReturn(EMPTY);
    WorldDownloadIndexer world0 = new WorldDownloadIndexer(config, store, builds, vector);
    Instant t0 = Instant.now().minusSeconds(3600);
    world0.onInitDownload(
        new org.lockard.xyztilecache.model.InitDownloadFinishedEvent(layer, 5, t0));
    GeocoderArea world = await("protomaps-world");
    assertThat(world.status()).isEqualTo(Status.READY);
    assertThat(world.bbox()).isEqualTo(WorldDownloadIndexer.WORLD);
    assertThat(world.vectorMaxZoom()).isEqualTo(5);
    assertThat(world.vectorLayerId()).isEqualTo("protomaps");
    assertThat(world.allowedGroups()).containsExactly("team");
    assertThat(world.name()).isEqualTo("Protomaps (world)");
    Instant built = world.builtAt();
    // Same download on the next start: left alone.
    world0.onInitDownload(
        new org.lockard.xyztilecache.model.InitDownloadFinishedEvent(layer, 5, t0));
    assertThat(builds.progress("protomaps-world")).isEmpty();
    assertThat(await("protomaps-world").builtAt()).isEqualTo(built);
    // A newer download, now to zoom 6: rebuilt at that zoom.
    world0.onInitDownload(
        new org.lockard.xyztilecache.model.InitDownloadFinishedEvent(
            layer, 6, Instant.now().plusSeconds(5)));
    for (int i = 0;
        i < 200 && store.find("protomaps-world").orElseThrow().builtAt().equals(built);
        i++) {
      Thread.sleep(25);
    }
    GeocoderArea rebuilt = await("protomaps-world");
    assertThat(rebuilt.builtAt()).isAfter(built);
    assertThat(rebuilt.vectorMaxZoom()).isEqualTo(6);
    // Raster layers, or indexing turned off: nothing.
    org.lockard.xyztilecache.model.Layer raster =
        org.lockard.xyztilecache.TestLayers.xyz("imagery", "https://example.com/{z}/{x}/{y}.png");
    world0.onInitDownload(
        new org.lockard.xyztilecache.model.InitDownloadFinishedEvent(raster, 5, t0));
    assertThat(store.find("imagery-world")).isEmpty();
    config.getGeocoder().setIndexInitDownloads(false);
    org.lockard.xyztilecache.model.Layer other =
        org.lockard.xyztilecache.TestLayers.vectorPmtiles("other", "https://example.com/x.pmtiles");
    when(vector.isVector(other)).thenReturn(true);
    world0.onInitDownload(
        new org.lockard.xyztilecache.model.InitDownloadFinishedEvent(other, 5, t0));
    assertThat(store.find("other-world")).isEmpty();
    assertThat(WorldDownloadIndexer.worldAreaId("x".repeat(64))).hasSize(64);
  }

  @Test
  @SuppressWarnings("unchecked")
  void areasWaitForTheDownloadTheirSourceStarts() throws Exception {
    org.lockard.xyztilecache.store.PreloadStore preloadStore =
        mock(org.lockard.xyztilecache.store.PreloadStore.class);
    ObjectProvider<org.lockard.xyztilecache.store.PreloadStore> st = mock(ObjectProvider.class);
    when(st.getIfAvailable()).thenReturn(preloadStore);
    builds.setPreloadStore(st);
    when(vector.open(any(), any(), any())).thenReturn(EMPTY);
    Preload preload = new Preload();
    preload.setId("pre-1");
    when(vector.startDownload(any())).thenReturn(java.util.Optional.of("pre-1"));
    when(preloadStore.findById("pre-1")).thenReturn(java.util.Optional.of(preload));

    GeocoderArea area =
        builds.create(req("ex", "Extract", BOX, Source.VECTOR_TILES, null, "protomaps", null));
    assertThat(area.status()).isEqualTo(Status.PENDING);
    assertThat(area.preloadId()).isEqualTo("pre-1");
    assertThat(builds.progress("ex")).isEmpty(); // waits for the download, nothing read
    preload.markStatus(JobStatus.DONE, null);
    builds.onPreloadFinished(new PreloadFinishedEvent(preload));
    assertThat(await("ex").status()).isEqualTo(Status.READY);

    // Finished before the area was stored: built right away.
    Preload fast = new Preload();
    fast.setId("pre-2");
    fast.markStatus(JobStatus.DONE, null);
    when(vector.startDownload(any())).thenReturn(java.util.Optional.of("pre-2"));
    when(preloadStore.findById("pre-2")).thenReturn(java.util.Optional.of(fast));
    builds.create(req("fast", "Fast", BOX, Source.VECTOR_TILES, null, "protomaps", null));
    assertThat(await("fast").status()).isEqualTo(Status.READY);

    // The download cannot be started: refused, nothing stored.
    when(vector.startDownload(any())).thenThrow(new IllegalStateException("no such layer"));
    assertThatThrownBy(
            () ->
                builds.create(
                    req("busy", "Busy", BOX, Source.VECTOR_TILES, null, "protomaps", null)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(store.find("busy")).isEmpty();
  }

  @Test
  @SuppressWarnings("unchecked")
  void remotePmtilesConnectorDownloadsOneExtract() throws Exception {
    org.lockard.xyztilecache.service.PreloadService preloadService =
        mock(org.lockard.xyztilecache.service.PreloadService.class);
    ObjectProvider<org.lockard.xyztilecache.service.PreloadService> sp = mock(ObjectProvider.class);
    when(sp.getIfAvailable()).thenReturn(preloadService);
    when(sp.getObject()).thenReturn(preloadService);
    org.lockard.xyztilecache.store.LayerStore layers =
        mock(org.lockard.xyztilecache.store.LayerStore.class);
    when(layers.getLayers())
        .thenReturn(
            java.util.Map.of(
                "protomaps",
                org.lockard.xyztilecache.TestLayers.vectorPmtiles(
                    "protomaps", "https://example.com/{date}.pmtiles"),
                "local",
                org.lockard.xyztilecache.TestLayers.vectorPmtiles("local", "/data/x.pmtiles")));
    VectorTilesConnector connector = new VectorTilesConnector(layers, null, null, config, sp);
    Preload preload = new Preload();
    preload.setId("pre-9");
    when(preloadService.submit(
            any(), any(), org.mockito.ArgumentMatchers.anyInt(), any(), any(), any()))
        .thenReturn(preload);
    GeocoderArea remote =
        new GeocoderArea(
            "r",
            "Remote",
            BOX,
            Source.VECTOR_TILES,
            null,
            "protomaps",
            null,
            null,
            null,
            null,
            null,
            0,
            null,
            null,
            null);
    assertThat(connector.downloadsAsExtract(remote)).isTrue();
    assertThat(connector.harvestZoom(remote)).isEqualTo(14);
    assertThat(connector.startDownload(remote)).contains("pre-9");
    org.mockito.ArgumentCaptor<BoundingBox> bbox =
        org.mockito.ArgumentCaptor.forClass(BoundingBox.class);
    org.mockito.Mockito.verify(preloadService)
        .submit(
            org.mockito.ArgumentMatchers.eq("Remote"),
            bbox.capture(),
            org.mockito.ArgumentMatchers.eq(14),
            org.mockito.ArgumentMatchers.eq(java.util.Set.of("protomaps")),
            any(),
            any());
    assertThat(bbox.getValue().getWest()).isEqualTo(BOX.west());
    // A local archive, or offline: no download.
    GeocoderArea local =
        new GeocoderArea(
            "l",
            "Local",
            BOX,
            Source.VECTOR_TILES,
            null,
            "local",
            null,
            null,
            null,
            null,
            null,
            0,
            null,
            null,
            null);
    assertThat(connector.startDownload(local)).isEmpty();
    config.setOffline(true);
    assertThat(connector.downloadsAsExtract(remote)).isFalse();
  }

  @Test
  void serviceGuards() throws Exception {
    assertThatThrownBy(() -> geocoder.areaDir("../x")).isInstanceOf(IllegalArgumentException.class);
    Files.createDirectories(geocoder.areaDir("z"));
    Files.writeString(geocoder.areaDir("z").resolve("current"), "../../etc");
    assertThat(geocoder.currentIndexDir("z")).isEmpty();
    Files.writeString(geocoder.areaDir("z").resolve("current"), "index-missing");
    assertThat(geocoder.currentIndexDir("z")).isEmpty();
    assertThat(geocoder.dataUpdated(null)).isEmpty();
    store.put(
        new GeocoderArea(
            "z",
            "Z",
            BOX,
            Source.PBF_UPLOAD,
            null,
            null,
            null,
            null,
            null,
            Status.READY,
            null,
            1,
            Instant.parse("2026-01-01T00:00:00Z"),
            null,
            null));
    // Built but its index is unreadable: it answers nothing rather than failing.
    assertThat(geocoder.lookup(List.of("N1"), null)).isEmpty();
    assertThat(geocoder.dataUpdated(null)).contains(Instant.parse("2026-01-01T00:00:00Z"));
  }
}
