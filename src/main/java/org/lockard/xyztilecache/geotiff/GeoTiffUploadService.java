package org.lockard.xyztilecache.geotiff;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.lockard.xyztilecache.cache.TileStorage;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.elevation.DemEncoding;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LocalLayer;
import org.lockard.xyztilecache.model.ResolutionRange;
import org.lockard.xyztilecache.store.LayerAlreadyExistsException;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.lockard.xyztilecache.tools.FileOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Turns an uploaded GeoTIFF into a LOCAL layer: imagery is tiled by gdal2tiles, elevation (as
 * requested, or detected with {@link DemDetector}) into terrain-RGB tiles. Nothing is left behind
 * when any step fails.
 */
@Service
public class GeoTiffUploadService {

  private static final Logger LOGGER = LoggerFactory.getLogger(GeoTiffUploadService.class);

  /** Longest display name accepted when a separate {@code id} is given. */
  static final int MAX_NAME_LENGTH = 200;

  /** The uploaded bytes, written where the service asks. */
  @FunctionalInterface
  public interface Content {
    void writeTo(Path target) throws IOException;
  }

  /**
   * An upload request.
   *
   * @param id the layer id (directory name, tile URLs); null or blank = {@code name}
   * @param name the display name; also the id when {@code id} is absent
   * @param elevation {@code auto}, or true/false (also yes/no, elevation/imagery, dem/image)
   * @param encoding {@code terrarium} (default) or {@code mapbox}, for elevation
   */
  public record Request(
      @Nullable String id,
      String name,
      String fileName,
      Content content,
      List<String> allowedUsers,
      List<String> allowedGroups,
      String elevation,
      String encoding) {}

  /** The created layer and how its kind was decided (for {@code X-GeoTIFF-Detected}). */
  public record Uploaded(Layer layer, String detected) {}

  private final XyzConfiguration configuration;
  private final LayerStore layerStore;
  private final GeoTiffTiler tiler;
  private final TileStorage storage;
  private final TileInventoryStore inventory;

  public GeoTiffUploadService(
      XyzConfiguration configuration,
      LayerStore layerStore,
      GeoTiffTiler tiler,
      TileStorage storage,
      TileInventoryStore inventory) {
    this.configuration = configuration;
    this.layerStore = layerStore;
    this.tiler = tiler;
    this.storage = storage;
    this.inventory = inventory;
  }

  public Uploaded upload(Request request) throws IOException {
    String name = request.name() == null ? "" : request.name().trim();
    boolean idGiven = request.id() != null && !request.id().isBlank();
    String id = idGiven ? request.id().trim() : name;
    String elevationRaw = request.elevation() == null ? "auto" : request.elevation().trim();
    Boolean elevationRequested = parseElevation(elevationRaw);
    if (elevationRequested == null && !"auto".equalsIgnoreCase(elevationRaw)) {
      throw new IllegalArgumentException("elevation must be 'auto', 'true' or 'false'.");
    }
    DemEncoding requestedEncoding =
        request.encoding() == null || request.encoding().isBlank()
            ? DemEncoding.TERRARIUM
            : DemEncoding.parse(request.encoding())
                .orElseThrow(
                    () ->
                        new IllegalArgumentException("encoding must be 'terrarium' or 'mapbox'."));
    if (idGiven && (name.isEmpty() || name.length() > MAX_NAME_LENGTH)) {
      throw new IllegalArgumentException(
          "Layer name must be 1-" + MAX_NAME_LENGTH + " characters.");
    }
    if (!LayerStore.SAFE_LAYER_ID.matcher(id).matches()) {
      throw new IllegalArgumentException(
          "Layer id must be 1-64 chars of letters, digits, '.', '-' or '_' "
              + "(starting with a letter or digit).");
    }
    if (layerStore.getLayers().containsKey(id)) {
      throw new LayerAlreadyExistsException("Layer '" + id + "' already exists.");
    }
    Path baseDir = storage.baseDir().toAbsolutePath().normalize();
    Path outputDir = baseDir.resolve(id).normalize();
    if (!outputDir.startsWith(baseDir)) {
      throw new IllegalArgumentException("Invalid layer id.");
    }
    if (Files.exists(outputDir)) {
      throw new IllegalStateException(
          "Tile directory for '" + id + "' already exists. Remove it first.");
    }
    if (FileOps.lowOnSpace(baseDir, configuration.getMinFreeDiskBytes())) {
      throw new ResponseStatusException(
          HttpStatus.INSUFFICIENT_STORAGE, "Not enough free disk space for this upload.");
    }

    // Staged under the base directory: the system temp dir is often a small tmpfs.
    Path uploads = Files.createDirectories(baseDir.resolve(".uploads"));
    Path tempFile = Files.createTempFile(uploads, "upload-", ".tif");
    try {
      request.content().writeTo(tempFile);
      DemEncoding encoding;
      String detected;
      if (elevationRequested != null) {
        encoding = elevationRequested ? requestedEncoding : null;
        detected = (elevationRequested ? "elevation" : "imagery") + "; requested";
      } else {
        DemDetector.Detection d = inspect(() -> tiler.detect(tempFile, request.fileName()));
        encoding = d.elevation() ? requestedEncoding : null;
        detected = (d.elevation() ? "elevation" : "imagery") + "; " + d.reason();
        LOGGER.info("GeoTIFF '{}' detected as {}.", id, detected);
      }
      GeoTiffTiler.Result result = tile(tempFile, uploads, outputDir, encoding);
      Layer layer =
          new LocalLayer(
              id,
              name,
              null,
              result.maxZoom(),
              0,
              0,
              request.allowedUsers(),
              request.allowedGroups(),
              encoding == null ? null : encoding.id(),
              encoding == null || result.sourceResolution() == null
                  ? null
                  : ResolutionRange.of(result.sourceResolution()));
      try {
        layerStore.addLayer(layer);
      } catch (IOException | RuntimeException e) {
        FileOps.deleteTreeQuietly(outputDir);
        throw e;
      }
      // gdal2tiles wrote the whole pyramid outside the TileWriter path, so record the totals it
      // measured rather than a delta.
      inventory.recordAbsolute(id, result.tileCount(), result.totalBytes());
      return new Uploaded(layerStore.getLayers().get(id), detected);
    } finally {
      Files.deleteIfExists(tempFile);
    }
  }

  /**
   * Tiles into a directory under {@code uploads} that this server names, then moves it to {@code
   * outputDir}: the GDAL command lines never carry the caller's layer id, and the layer directory
   * appears only when its pyramid is complete.
   */
  private GeoTiffTiler.Result tile(Path input, Path uploads, Path outputDir, DemEncoding encoding)
      throws IOException {
    Path staging = Files.createDirectory(uploads.resolve("tiles-" + UUID.randomUUID()));
    try {
      GeoTiffTiler.Result result =
          encoding != null
              ? tiler.tileElevation(input, staging, encoding)
              : tiler.tile(input, staging);
      Files.move(staging, outputDir);
      return result;
    } catch (IOException e) {
      throw new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_CONTENT, "Tiling failed: " + e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Tiling was interrupted.", e);
    } finally {
      FileOps.deleteTreeQuietly(staging); // gone already when the move succeeded
    }
  }

  private interface Inspection {
    DemDetector.Detection run() throws IOException, InterruptedException;
  }

  private static DemDetector.Detection inspect(Inspection inspection) throws IOException {
    try {
      return inspection.run();
    } catch (IOException e) {
      throw new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_CONTENT, "Could not read the GeoTIFF: " + e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Inspection was interrupted.", e);
    }
  }

  /** true/false for an explicit choice, null for auto (or an invalid value). */
  private static Boolean parseElevation(String raw) {
    return switch (raw.toLowerCase(Locale.ROOT)) {
      case "true", "yes", "elevation", "dem" -> Boolean.TRUE;
      case "false", "no", "imagery", "image" -> Boolean.FALSE;
      default -> null;
    };
  }
}
