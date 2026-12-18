package org.lockard.xyztilecache.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.ExportJob;
import org.lockard.xyztilecache.model.ExportJobStatus;
import org.lockard.xyztilecache.model.JobStatus;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class ExportServiceTest {

  private XyzConfiguration configuration;
  private ZipPackageWriter zipWriter;
  private MutableClock clock;
  private ExportService service;
  private ExportStore store;
  private org.lockard.xyztilecache.store.InstanceRegistry instances;

  @TempDir Path baseDir;

  @BeforeEach
  void setUp() throws Exception {
    configuration = new XyzConfiguration();
    configuration.setBaseTileDirectory(baseDir.toString());
    configuration.setMinFreeDiskBytes(0);
    configuration.setExportRetentionMinutes(60);
    zipWriter = mock(ZipPackageWriter.class);
    clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    instances = new org.lockard.xyztilecache.store.InstanceRegistry(configuration);
    store =
        new ExportStore(configuration, tools.jackson.databind.json.JsonMapper.builder().build());
    store.init();
    service =
        new ExportService(
            zipWriter,
            org.mockito.Mockito.mock(org.lockard.xyztilecache.export.TileArchiveExporter.class),
            configuration,
            null,
            null,
            java.util.List.of(),
            store,
            instances,
            clock);
  }

  @Test
  void submit_returnsStatus_withExpiresAt() throws Exception {
    doAnswer(
            inv -> {
              OutputStream out = inv.getArgument(5);
              out.write(new byte[] {1, 2, 3});
              return null;
            })
        .when(zipWriter)
        .write(anyList(), any(), any(), any(), anyList(), any(OutputStream.class));

    ExportJobStatus status = service.submit(java.util.List.of(), null, null, null, "alice");

    awaitStatus(status.id(), JobStatus.DONE);
    ExportJob job = service.getJob(status.id()).orElseThrow();
    ExportJobStatus refreshed = service.statusFor(job);
    assertThat(refreshed.expiresAt()).isEqualTo(job.getCreatedAt().plus(Duration.ofMinutes(60)));
  }

  @Test
  void submit_stagesTheExportUnderTheBaseDirectory() throws Exception {
    doAnswer(
            inv -> {
              OutputStream out = inv.getArgument(5);
              out.write(new byte[] {1});
              return null;
            })
        .when(zipWriter)
        .write(anyList(), any(), any(), any(), anyList(), any(OutputStream.class));

    ExportJobStatus status = service.submit(java.util.List.of(), null, null, null, "alice");
    awaitStatus(status.id(), JobStatus.DONE);

    Path tempFile = service.fileOf(service.getJob(status.id()).orElseThrow());
    assertThat(tempFile.getParent())
        .isEqualTo(baseDir.resolve(ExportService.STAGING_DIR).resolve(instances.id()));
  }

  @Test
  void submit_refusesWithInsufficientStorage_whenDiskIsLow() {
    configuration.setMinFreeDiskBytes(Long.MAX_VALUE);

    assertThatThrownBy(() -> service.submit(java.util.List.of(), null, null, null, "alice"))
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.INSUFFICIENT_STORAGE));
  }

  @Test
  void exportsOfAnInstanceThatIsGone_areRemoved_thoseOfARunningOneAreKept() throws Exception {
    doAnswer(
            inv -> {
              OutputStream out = inv.getArgument(5);
              out.write(new byte[] {1});
              return null;
            })
        .when(zipWriter)
        .write(anyList(), any(), any(), any(), anyList(), any(OutputStream.class));
    ExportJobStatus mine = service.submit(java.util.List.of(), null, null, null, "alice");
    awaitStatus(mine.id(), JobStatus.DONE);
    Path myFile = service.fileOf(service.getJob(mine.id()).orElseThrow());
    // An instance that stopped without cleaning up, and a file of the layout before instances.
    Path staging = baseDir.resolve(ExportService.STAGING_DIR);
    Path dead = Files.createDirectories(staging.resolve("dead-instance"));
    Files.writeString(dead.resolve("tile-export-1.zip"), "x");
    Files.writeString(staging.resolve("tile-export-old.zip"), "x");
    store.add(
        new ExportJob(
            "theirs",
            JobStatus.DONE,
            "tile-export.zip",
            "dead-instance/tile-export-1.zip",
            "alice",
            null,
            clock.instant(),
            "dead-instance"));

    service.removeExportsOfDeadInstances();

    assertThat(dead).doesNotExist();
    assertThat(staging.resolve("tile-export-old.zip")).doesNotExist();
    assertThat(service.getJob("theirs")).isEmpty();
    assertThat(service.getJob(mine.id())).isPresent();
    assertThat(myFile).exists();
  }

  @Test
  void aJobIsReportedByAnotherInstanceOnTheSameDirectory() throws Exception {
    doAnswer(
            inv -> {
              OutputStream out = inv.getArgument(5);
              out.write(new byte[] {1});
              return null;
            })
        .when(zipWriter)
        .write(anyList(), any(), any(), any(), anyList(), any(OutputStream.class));
    ExportJobStatus status = service.submit(java.util.List.of(), null, null, null, "alice");
    awaitStatus(status.id(), JobStatus.DONE);

    ExportStore other =
        new ExportStore(configuration, tools.jackson.databind.json.JsonMapper.builder().build());
    other.init();
    try {
      ExportJob seen = other.find(status.id()).orElseThrow();
      assertThat(seen.getStatus()).isEqualTo(JobStatus.DONE);
      assertThat(seen.getInstanceId()).isEqualTo(instances.id());
      assertThat(service.fileOf(seen)).exists();
    } finally {
      other.close();
    }
  }

  @Test
  void sweepExpired_removesDoneJobsPastRetention_andDeletesTempFile() throws Exception {
    doAnswer(
            inv -> {
              OutputStream out = inv.getArgument(5);
              out.write(new byte[] {1});
              return null;
            })
        .when(zipWriter)
        .write(anyList(), any(), any(), any(), anyList(), any(OutputStream.class));

    ExportJobStatus status = service.submit(java.util.List.of(), null, null, null, "alice");
    awaitStatus(status.id(), JobStatus.DONE);
    Path tempFile = service.fileOf(service.getJob(status.id()).orElseThrow());
    assertThat(tempFile).exists();

    // Within retention window: sweep is a no-op
    clock.advance(Duration.ofMinutes(30));
    service.sweepExpired();
    assertThat(service.getJob(status.id())).isPresent();
    assertThat(tempFile).exists();

    // Past retention window: job and temp file removed
    clock.advance(Duration.ofMinutes(31));
    service.sweepExpired();
    assertThat(service.getJob(status.id())).isEmpty();
    assertThat(tempFile).doesNotExist();
  }

  @Test
  void sweepExpired_removesFailedJobsAfter24h() throws Exception {
    doAnswer(
            inv -> {
              throw new IOException("boom");
            })
        .when(zipWriter)
        .write(anyList(), any(), any(), any(), anyList(), any(OutputStream.class));

    ExportJobStatus status = service.submit(java.util.List.of(), null, null, null, "alice");
    awaitStatus(status.id(), JobStatus.FAILED);

    clock.advance(Duration.ofHours(23));
    service.sweepExpired();
    assertThat(service.getJob(status.id())).isPresent();

    clock.advance(Duration.ofHours(2));
    service.sweepExpired();
    assertThat(service.getJob(status.id())).isEmpty();
  }

  @Test
  void shutdown_deletesRemainingTempFiles() throws Exception {
    doAnswer(
            inv -> {
              OutputStream out = inv.getArgument(5);
              out.write(new byte[] {1});
              return null;
            })
        .when(zipWriter)
        .write(anyList(), any(), any(), any(), anyList(), any(OutputStream.class));

    ExportJobStatus status = service.submit(java.util.List.of(), null, null, null, "alice");
    awaitStatus(status.id(), JobStatus.DONE);
    Path tempFile = service.fileOf(service.getJob(status.id()).orElseThrow());

    service.shutdown();

    assertThat(tempFile).doesNotExist();
    assertThat(service.getJob(status.id())).isEmpty();
  }

  private void awaitStatus(String jobId, JobStatus expected) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 5_000L;
    while (System.currentTimeMillis() < deadline) {
      ExportJob job = service.getJob(jobId).orElse(null);
      if (job != null && job.getStatus() == expected) {
        return;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("Job " + jobId + " did not reach " + expected + " within timeout");
  }

  private static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant start) {
      this.now = start;
    }

    void advance(Duration delta) {
      now = now.plus(delta);
    }

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }
}
