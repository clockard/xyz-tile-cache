package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import org.lockard.xyztilecache.export.PackageSection;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.ExportRequest;
import org.lockard.xyztilecache.tools.FileOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Geocoder areas in tile packages: {@code _geocoder/{id}/area.json} and the area's built index as
 * {@code _geocoder/{id}/index/*}, so a field instance imports a searchable area without GDAL or the
 * source tiles. An imported area replaces a local one only if it was built later.
 */
@Component
public class GeocoderPackage implements PackageSection {

  private static final Logger LOGGER = LoggerFactory.getLogger(GeocoderPackage.class);
  private static final Pattern INDEX_FILE = Pattern.compile("[A-Za-z0-9._-]{1,128}");
  private static final long MAX_AREA_JSON = 1 << 20;

  private final GeocoderAreaStore store;
  private final GeocoderService geocoder;
  private final ObjectMapper objectMapper;

  public GeocoderPackage(
      GeocoderAreaStore store, GeocoderService geocoder, ObjectMapper objectMapper) {
    this.store = store;
    this.geocoder = geocoder;
    this.objectMapper = objectMapper;
  }

  @Override
  public String directory() {
    return GeocoderService.ROOT_DIR;
  }

  // ── Export ──────────────────────────────────────────────────────────────

  /** Geocoder areas ride along in zip packages: those inside the bbox, or the ones named. */
  @Override
  public Optional<PackageSection.Export> exportFor(
      ExportRequest request, boolean zip, Authentication auth) {
    if (!zip && request.getGeocoderAreas() == null) return Optional.empty();
    List<GeocoderArea> areas =
        forExport(request.getGeocoderAreas(), request.getBoundingBox(), auth);
    if (areas.isEmpty()) return Optional.empty();
    if (!zip) {
      throw new IllegalArgumentException("Geocoder areas can only be exported in the zip format.");
    }
    return Optional.of(export(areas));
  }

  /**
   * The areas an export carries. {@code requested} null: every built area the caller may read that
   * lies inside {@code bbox} (all of them without one).
   *
   * @throws NoSuchElementException for a requested area that does not exist or is not readable
   * @throws IllegalArgumentException for a requested area that has not been built
   */
  public List<GeocoderArea> forExport(
      List<String> requested, BoundingBox bbox, Authentication auth) {
    if (requested == null) {
      GeocoderArea.GeoBox box =
          bbox == null
              ? null
              : new GeocoderArea.GeoBox(bbox.west(), bbox.south(), bbox.east(), bbox.north());
      return geocoder.readableAreas(auth).stream()
          .filter(a -> box == null || (a.bbox() != null && box.covers(a.bbox())))
          .toList();
    }
    List<GeocoderArea> out = new ArrayList<>();
    for (String id : requested) {
      GeocoderArea area =
          store
              .find(id)
              .filter(a -> geocoder.canRead(a, auth))
              .orElseThrow(
                  () -> new NoSuchElementException("Geocoder area '" + id + "' not found."));
      if (area.builtAt() == null || geocoder.currentIndexDir(id).isEmpty()) {
        throw new IllegalArgumentException("Geocoder area '" + id + "' has not been built.");
      }
      out.add(area);
    }
    return out;
  }

  public Export export(List<GeocoderArea> areas) {
    return zos -> {
      for (GeocoderArea area : areas) {
        Path index = geocoder.currentIndexDir(area.id()).orElse(null);
        if (index == null) continue;
        String prefix = directory() + "/" + area.id() + "/";
        zos.putNextEntry(new ZipEntry(prefix + "area.json"));
        try {
          zos.write(objectMapper.writeValueAsBytes(area.withPreload(null)));
        } catch (JacksonException e) {
          throw new IOException(e.getMessage(), e);
        }
        zos.closeEntry();
        try (Stream<Path> files = Files.list(index)) {
          for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
            zos.putNextEntry(new ZipEntry(prefix + "index/" + file.getFileName()));
            Files.copy(file, zos);
            zos.closeEntry();
          }
        }
      }
    };
  }

  // ── Import ──────────────────────────────────────────────────────────────

  @Override
  public ImportSession beginImport(Authentication auth) {
    return new Session();
  }

  private final class Session implements ImportSession {
    private final String token = "import-" + UUID.randomUUID();
    private final Map<String, Path> staging = new LinkedHashMap<>();

    private Path staging(String id) throws IOException {
      Path dir = staging.get(id);
      if (dir == null) {
        dir = geocoder.areaDir(id).resolve(token);
        Files.createDirectories(dir.resolve("index"));
        staging.put(id, dir);
      }
      return dir;
    }

    @Override
    public void entry(String path, EntryCopier copier) throws IOException {
      String[] parts = path.split("/");
      if (parts.length < 2 || !GeocoderArea.SAFE_ID.matcher(parts[0]).matches()) {
        throw new IllegalArgumentException("Invalid geocoder entry: " + path);
      }
      Path dir = staging(parts[0]);
      if (parts.length == 2 && parts[1].equals("area.json")) {
        long size = copier.copyTo(dir.resolve("area.json"));
        if (size > MAX_AREA_JSON) {
          throw new IllegalArgumentException("Geocoder entry too large: " + path);
        }
      } else if (parts.length == 3
          && parts[1].equals("index")
          && INDEX_FILE.matcher(parts[2]).matches()) {
        copier.copyTo(dir.resolve("index").resolve(parts[2]));
      } else {
        throw new IllegalArgumentException("Invalid geocoder entry: " + path);
      }
    }

    @Override
    public List<String> finish() throws IOException {
      List<String> imported = new ArrayList<>();
      try {
        for (Map.Entry<String, Path> e : staging.entrySet()) {
          if (install(e.getKey(), e.getValue())) imported.add(e.getKey());
        }
      } finally {
        abort();
      }
      return imported;
    }

    private boolean install(String id, Path dir) throws IOException {
      Path json = dir.resolve("area.json");
      if (!Files.isRegularFile(json)) {
        LOGGER.warn("Geocoder area {} in package has no area.json; skipped.", id);
        return false;
      }
      GeocoderArea area;
      try {
        area = objectMapper.readValue(json.toFile(), GeocoderArea.class);
      } catch (JacksonException ex) {
        throw new IllegalArgumentException("Invalid area.json for geocoder area " + id + ".");
      }
      if (!id.equals(area.id()) || area.builtAt() == null) {
        throw new IllegalArgumentException("Invalid area.json for geocoder area " + id + ".");
      }
      GeocoderArea existing = store.find(id).orElse(null);
      if (existing != null
          && existing.builtAt() != null
          && !area.builtAt().isAfter(existing.builtAt())) {
        LOGGER.info("Geocoder area {} in package is not newer than the local one; skipped.", id);
        return false;
      }
      Path indexDir = geocoder.newIndexDir(id);
      Files.delete(indexDir);
      Files.move(dir.resolve("index"), indexDir);
      try {
        GeocoderIndex.open(indexDir).close();
      } catch (IOException ex) {
        FileOps.deleteTree(indexDir);
        throw new IllegalArgumentException(
            "Geocoder area " + id + ": the packaged index is unreadable.");
      }
      geocoder.activate(id, indexDir);
      store.put(area.withStatus(GeocoderArea.Status.READY, null).withPreload(null));
      LOGGER.info("Imported geocoder area {} ({} places).", id, area.featureCount());
      return true;
    }

    @Override
    public void abort() {
      for (Path dir : staging.values()) {
        try {
          FileOps.deleteTree(dir);
        } catch (IOException e) {
          LOGGER.debug("Could not delete {}: {}", dir, e.getMessage());
        }
      }
      staging.clear();
    }
  }
}
