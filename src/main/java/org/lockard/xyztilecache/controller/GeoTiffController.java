package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.elevation.DemDetector;
import org.lockard.xyztilecache.elevation.DemEncoding;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.ResolutionRange;
import org.lockard.xyztilecache.service.GeoTiffTiler;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
class GeoTiffController {

  private static final Logger LOGGER = LoggerFactory.getLogger(GeoTiffController.class);
  private static final Pattern SAFE_NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}");

  private final XyzConfiguration configuration;
  private final LayerStore layerStore;
  private final GeoTiffTiler tiler;
  private final TileInventoryStore inventory;

  GeoTiffController(
      XyzConfiguration configuration,
      LayerStore layerStore,
      GeoTiffTiler tiler,
      TileInventoryStore inventory) {
    this.configuration = configuration;
    this.layerStore = layerStore;
    this.tiler = tiler;
    this.inventory = inventory;
  }

  @PostMapping(value = "/layers/geotiff", consumes = "multipart/form-data")
  ResponseEntity<?> uploadGeoTiff(
      @RequestParam("name") String rawName,
      @RequestParam("file") MultipartFile file,
      @Nullable @RequestParam(value = "allowedUsers", required = false) String allowedUsersRaw,
      @Nullable @RequestParam(value = "allowedGroups", required = false) String allowedGroupsRaw,
      @RequestParam(value = "elevation", defaultValue = "auto") String elevationRaw,
      @Nullable @RequestParam(value = "encoding", required = false) String encodingRaw) {
    String name = rawName == null ? "" : rawName.trim();
    Boolean elevationRequested = parseElevation(elevationRaw);
    if (elevationRequested == null && !"auto".equalsIgnoreCase(elevationRaw.trim())) {
      return ResponseEntity.badRequest().body("elevation must be 'auto', 'true' or 'false'.");
    }
    DemEncoding requestedEncoding =
        encodingRaw == null || encodingRaw.isBlank()
            ? DemEncoding.TERRARIUM
            : DemEncoding.parse(encodingRaw).orElse(null);
    if (requestedEncoding == null) {
      return ResponseEntity.badRequest().body("encoding must be 'terrarium' or 'mapbox'.");
    }
    if (!SAFE_NAME.matcher(name).matches()) {
      return ResponseEntity.badRequest()
          .body(
              "Layer name must be 1-64 chars of letters, digits, '.', '-' or '_' "
                  + "(starting with a letter or digit).");
    }
    if (file == null || file.isEmpty()) {
      return ResponseEntity.badRequest().body("file is required");
    }
    if (layerStore.getLayers().containsKey(name)) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body("Layer '" + name + "' already exists.");
    }

    Path baseDir = Paths.get(configuration.getBaseTileDirectory()).toAbsolutePath().normalize();
    Path outputDir = baseDir.resolve(name).normalize();
    if (!outputDir.startsWith(baseDir)) {
      return ResponseEntity.badRequest().body("Invalid layer name.");
    }
    if (Files.exists(outputDir)) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body("Tile directory for '" + name + "' already exists. Remove it first.");
    }

    Path tempFile;
    try {
      tempFile = Files.createTempFile("upload-", ".tif");
      file.transferTo(tempFile.toFile());
    } catch (IOException e) {
      LOGGER.error("Failed to save uploaded GeoTIFF.", e);
      return ResponseEntity.internalServerError().body("Failed to save uploaded file.");
    }

    // Elevation or imagery: as requested, or (elevation=auto) from what the file holds.
    DemEncoding encoding;
    String detected;
    try {
      if (elevationRequested != null) {
        encoding = elevationRequested ? requestedEncoding : null;
        detected = (elevationRequested ? "elevation" : "imagery") + "; requested";
      } else {
        DemDetector.Detection d = tiler.detect(tempFile, file.getOriginalFilename());
        encoding = d.elevation() ? requestedEncoding : null;
        detected = (d.elevation() ? "elevation" : "imagery") + "; " + d.reason();
        LOGGER.info("GeoTIFF '{}' detected as {}.", name, detected);
      }
    } catch (IOException e) {
      LOGGER.error("Could not inspect GeoTIFF for layer '{}'.", name, e);
      deleteQuietly(tempFile);
      return ResponseEntity.unprocessableContent()
          .body("Could not read the GeoTIFF: " + e.getMessage());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      deleteQuietly(tempFile);
      return ResponseEntity.internalServerError().body("Inspection was interrupted.");
    }

    GeoTiffTiler.Result tilingResult;
    try {
      tilingResult =
          encoding != null
              ? tiler.tileElevation(tempFile, outputDir, encoding)
              : tiler.tile(tempFile, outputDir);
    } catch (IOException e) {
      LOGGER.error("Tiling failed for layer '{}'.", name, e);
      deleteRecursively(outputDir);
      return ResponseEntity.unprocessableContent().body("Tiling failed: " + e.getMessage());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      deleteRecursively(outputDir);
      return ResponseEntity.internalServerError().body("Tiling was interrupted.");
    } finally {
      try {
        Files.deleteIfExists(tempFile);
      } catch (IOException e) {
        LOGGER.warn("Failed to delete temp upload {}.", tempFile, e);
      }
    }

    Layer layer =
        new org.lockard.xyztilecache.model.LocalLayer(
            name,
            name,
            null,
            tilingResult.maxZoom(),
            0,
            0,
            parseCommaSeparated(allowedUsersRaw),
            parseCommaSeparated(allowedGroupsRaw),
            encoding == null ? null : encoding.id(),
            encoding == null || tilingResult.sourceResolution() == null
                ? null
                : ResolutionRange.of(tilingResult.sourceResolution()));

    try {
      layerStore.addLayer(layer);
    } catch (IllegalArgumentException e) {
      deleteRecursively(outputDir);
      return ResponseEntity.status(HttpStatus.CONFLICT).body(e.getMessage());
    } catch (IOException e) {
      LOGGER.error("Failed to persist layer '{}'.", name, e);
      deleteRecursively(outputDir);
      return ResponseEntity.internalServerError().body("Failed to persist layer.");
    }

    Layer registered = layerStore.getLayers().get(name);
    if (registered != null) {
      // gdal2tiles wrote the whole pyramid outside the TileWriter path, so report the totals it
      // measured rather than a delta.
      inventory.recordAbsolute(name, tilingResult.tileCount(), tilingResult.totalBytes());
    }
    // ASCII only: the reason can quote the uploaded file name, and header values must be ASCII.
    return ResponseEntity.status(HttpStatus.CREATED)
        .header("X-GeoTIFF-Detected", detected.replaceAll("[^\\x20-\\x7e]", "?"))
        .body(registered);
  }

  /** true/false for an explicit choice, null for auto (or an invalid value). */
  private static Boolean parseElevation(String raw) {
    return switch (raw == null ? "auto" : raw.trim().toLowerCase(java.util.Locale.ROOT)) {
      case "true", "yes", "elevation", "dem" -> Boolean.TRUE;
      case "false", "no", "imagery", "image" -> Boolean.FALSE;
      default -> null;
    };
  }

  private static void deleteQuietly(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      LOGGER.warn("Failed to delete temp upload {}.", file, e);
    }
  }

  private static List<String> parseCommaSeparated(@Nullable String raw) {
    if (raw == null || raw.isBlank()) return List.of();
    return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
  }

  private static void deleteRecursively(Path root) {
    if (!Files.exists(root)) return;
    try (var paths = Files.walk(root)) {
      paths
          .sorted(java.util.Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.delete(p);
                } catch (IOException e) {
                  LOGGER.warn("Failed to delete {}.", p, e);
                }
              });
    } catch (IOException e) {
      LOGGER.warn("Failed to walk {} for cleanup.", root, e);
    }
  }
}
