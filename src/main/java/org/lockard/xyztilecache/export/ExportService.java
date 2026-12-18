package org.lockard.xyztilecache.export;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.ExportJob;
import org.lockard.xyztilecache.model.ExportJobStatus;
import org.lockard.xyztilecache.model.ExportRequest;
import org.lockard.xyztilecache.model.JobStatus;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.tools.FileOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ExportService {

  private static final Logger LOGGER = LoggerFactory.getLogger(ExportService.class);
  private static final DateTimeFormatter FILENAME_TS =
      DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
  private static final Duration FAILED_RETENTION = Duration.ofHours(24);
  static final String STAGING_DIR = ".exports";

  private final ZipPackageWriter zipWriter;
  private final XyzConfiguration configuration;
  private final Clock clock;
  private final TileArchiveExporter archiveExporter;
  private final LayerStore layerStore;
  private final LayerAccessService access;
  private final List<PackageSection> sections;

  private final ConcurrentHashMap<String, ExportJob> jobs = new ConcurrentHashMap<>();
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

  @Autowired
  public ExportService(
      ZipPackageWriter zipWriter,
      TileArchiveExporter archiveExporter,
      XyzConfiguration configuration,
      LayerStore layerStore,
      LayerAccessService access,
      List<PackageSection> sections) {
    this(
        zipWriter, archiveExporter, configuration, layerStore, access, sections, Clock.systemUTC());
  }

  ExportService(
      ZipPackageWriter zipWriter,
      TileArchiveExporter archiveExporter,
      XyzConfiguration configuration,
      LayerStore layerStore,
      LayerAccessService access,
      List<PackageSection> sections,
      Clock clock) {
    this.layerStore = layerStore;
    this.access = access;
    this.sections = List.copyOf(sections);
    this.zipWriter = zipWriter;
    this.archiveExporter = archiveExporter;
    this.configuration = configuration;
    this.clock = clock;
  }

  /**
   * Enqueues the export {@code request} describes for {@code auth}: its layers must exist and be
   * readable; package sections (e.g. geocoder areas) add what they carry.
   */
  public ExportJobStatus submit(ExportRequest request, Authentication auth) throws IOException {
    if (request == null || request.getLayers() == null || request.getLayers().isEmpty()) {
      throw new IllegalArgumentException("layers must be specified");
    }
    TileArchiveExporter.Format format = TileArchiveExporter.Format.parse(request.getFormat());
    List<Layer> layers = new ArrayList<>();
    for (String id : request.getLayers()) {
      if (id == null || id.isBlank()) {
        throw new IllegalArgumentException("Layer id must not be blank.");
      }
      Layer layer =
          layerStore.getLayer(id).orElseThrow(() -> new NoSuchElementException("Layer not found"));
      access.requireRead(layer);
      layers.add(layer);
    }
    boolean zip = format == TileArchiveExporter.Format.ZIP;
    List<PackageSection.Export> extras = new ArrayList<>();
    for (PackageSection section : sections) {
      section.exportFor(request, zip, auth).ifPresent(extras::add);
    }
    return submit(
        layers,
        request.getBoundingBox(),
        request.getMinZoom(),
        request.getMaxZoom(),
        format,
        extras,
        auth.getName());
  }

  /**
   * The export job {@code id} of {@code auth}: 404 when there is none, 403 when it is someone
   * else's.
   */
  public ExportJob findOwned(String id, Authentication auth) {
    ExportJob job = getJob(id).orElseThrow(NoSuchElementException::new);
    if (!job.getOwnerName().equals(auth.getName())) {
      throw new AccessDeniedException("Export " + id + " belongs to another user.");
    }
    return job;
  }

  /**
   * Enqueues an export job and returns its initial status. The job runs asynchronously; callers
   * poll {@link #getJob(String)} until the status transitions to DONE or FAILED.
   */
  public ExportJobStatus submit(
      List<Layer> layers, BoundingBox bbox, Integer minZoom, Integer maxZoom, String ownerName)
      throws IOException {
    return submit(layers, bbox, minZoom, maxZoom, TileArchiveExporter.Format.ZIP, ownerName);
  }

  /**
   * As {@link #submit(List, BoundingBox, Integer, Integer, String)} in a package format: a zip in
   * this cache's own layout, or one MBTiles / PMTiles file per layer (a single layer downloads as
   * that file, several as a zip of them).
   */
  public ExportJobStatus submit(
      List<Layer> layers,
      BoundingBox bbox,
      Integer minZoom,
      Integer maxZoom,
      TileArchiveExporter.Format format,
      String ownerName)
      throws IOException {
    return submit(layers, bbox, minZoom, maxZoom, format, List.of(), ownerName);
  }

  /**
   * As {@link #submit(List, BoundingBox, Integer, Integer, TileArchiveExporter.Format, String)},
   * with extra package content (zip format only).
   */
  public ExportJobStatus submit(
      List<Layer> layers,
      BoundingBox bbox,
      Integer minZoom,
      Integer maxZoom,
      TileArchiveExporter.Format format,
      List<PackageSection.Export> extras,
      String ownerName)
      throws IOException {
    if (!extras.isEmpty() && format != TileArchiveExporter.Format.ZIP) {
      throw new IllegalArgumentException("Geocoder areas can only be exported in the zip format.");
    }
    List<PackageSection.Export> resolvedExtras = List.copyOf(extras);
    for (Layer layer : layers) {
      TileArchiveExporter.requireExportable(layer, format);
    }
    String jobId = UUID.randomUUID().toString();
    Instant createdAt = clock.instant();
    boolean bareFile = format != TileArchiveExporter.Format.ZIP && layers.size() == 1;
    String extension = bareFile ? format.extension() : "zip";
    String stem = bareFile ? layers.getFirst().effectiveId() : "tile-export";
    String filename = stem + "-" + FILENAME_TS.format(createdAt) + "." + extension;
    Path tempFile = Files.createTempFile(stagingDir(), "tile-export-", "." + extension);
    ExportJob job = new ExportJob(jobId, filename, tempFile, ownerName, createdAt);
    jobs.put(jobId, job);

    List<Layer> resolvedLayers = List.copyOf(layers);
    executor.submit(
        () -> {
          job.setStatus(JobStatus.RUNNING);
          try {
            if (format == TileArchiveExporter.Format.ZIP) {
              try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(tempFile))) {
                zipWriter.write(resolvedLayers, bbox, minZoom, maxZoom, resolvedExtras, out);
              }
            } else if (bareFile) {
              archiveExporter.write(
                  resolvedLayers.getFirst(), bbox, minZoom, maxZoom, format, tempFile);
            } else {
              writeArchiveZip(resolvedLayers, bbox, minZoom, maxZoom, format, tempFile);
            }
            job.setStatus(JobStatus.DONE);
          } catch (Exception e) {
            LOGGER.error("Export job {} failed", jobId, e);
            job.setError(e.getMessage());
            job.setStatus(JobStatus.FAILED);
            try {
              Files.deleteIfExists(tempFile);
            } catch (IOException ex) {
              LOGGER.warn("Failed to delete temp file for failed export job {}", jobId);
            }
          }
        });

    return statusFor(job);
  }

  /**
   * Where export files are written while they wait for download: {@code {base}/.exports}. Not the
   * system temp dir, which is often a small tmpfs, and exports can be several GB. Refuses (507)
   * when free space is already below {@code xyz.minFreeDiskBytes}.
   */
  Path stagingDir() throws IOException {
    Path dir = Path.of(configuration.getBaseTileDirectory(), STAGING_DIR);
    Files.createDirectories(dir);
    if (FileOps.lowOnSpace(dir, configuration.getMinFreeDiskBytes())) {
      throw new ResponseStatusException(
          HttpStatus.INSUFFICIENT_STORAGE, "Not enough free disk space for an export.");
    }
    return dir;
  }

  /**
   * Export jobs live only in memory, so files staged by an earlier run can never be downloaded:
   * remove them.
   */
  @PostConstruct
  void clearStaleStaging() {
    FileOps.deleteTreeQuietly(Path.of(configuration.getBaseTileDirectory(), STAGING_DIR));
  }

  /** One archive per layer, each written to a temp file and stored in the zip. */
  private void writeArchiveZip(
      List<Layer> layers,
      BoundingBox bbox,
      Integer minZoom,
      Integer maxZoom,
      TileArchiveExporter.Format format,
      Path zip)
      throws IOException {
    try (ZipOutputStream zos =
        new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(zip)))) {
      for (Layer layer : layers) {
        Path part =
            Files.createTempFile(zip.getParent(), "tile-export-part-", "." + format.extension());
        try {
          archiveExporter.write(layer, bbox, minZoom, maxZoom, format, part);
          zos.putNextEntry(new ZipEntry(layer.effectiveId() + "." + format.extension()));
          Files.copy(part, zos);
          zos.closeEntry();
        } finally {
          Files.deleteIfExists(part);
        }
      }
    }
  }

  public List<ExportJobStatus> listForOwner(String ownerName) {
    return jobs.values().stream()
        .filter(j -> j.getOwnerName().equals(ownerName))
        .map(this::statusFor)
        .toList();
  }

  public Optional<ExportJob> getJob(String id) {
    return Optional.ofNullable(jobs.get(id));
  }

  public ExportJobStatus statusFor(ExportJob job) {
    return new ExportJobStatus(job, expiresAt(job));
  }

  /** Removes the job from the map and returns the temp file for streaming. */
  public Path claimDownload(String id) {
    ExportJob job = jobs.remove(id);
    if (job == null) {
      return null;
    }
    return job.getTempFile();
  }

  /**
   * Removes finished jobs whose retention window has passed and deletes their temp files. Runs on a
   * fixed delay so abandoned downloads don't accumulate.
   */
  @Scheduled(fixedDelayString = "${xyz.exportSweepSeconds:300}000")
  public void sweepExpired() {
    Instant now = clock.instant();
    Iterator<Map.Entry<String, ExportJob>> it = jobs.entrySet().iterator();
    while (it.hasNext()) {
      ExportJob job = it.next().getValue();
      Duration retention = retentionFor(job.getStatus());
      if (retention == null) {
        continue;
      }
      if (Duration.between(job.getCreatedAt(), now).compareTo(retention) >= 0) {
        it.remove();
        try {
          Files.deleteIfExists(job.getTempFile());
        } catch (IOException e) {
          LOGGER.warn("Failed to delete expired export temp file {}", job.getTempFile(), e);
        }
        LOGGER.info("Swept expired export job {} ({})", job.getId(), job.getStatus());
      }
    }
  }

  @PreDestroy
  public void shutdown() {
    executor.shutdownNow();
    for (ExportJob job : jobs.values()) {
      try {
        Files.deleteIfExists(job.getTempFile());
      } catch (IOException e) {
        LOGGER.warn("Failed to delete export temp file on shutdown {}", job.getTempFile(), e);
      }
    }
    jobs.clear();
  }

  private Instant expiresAt(ExportJob job) {
    Duration retention = retentionFor(job.getStatus());
    return retention == null ? null : job.getCreatedAt().plus(retention);
  }

  private Duration retentionFor(JobStatus status) {
    return switch (status) {
      case DONE -> Duration.ofMinutes(configuration.getExportRetentionMinutes());
      case FAILED -> FAILED_RETENTION;
      default -> null;
    };
  }
}
