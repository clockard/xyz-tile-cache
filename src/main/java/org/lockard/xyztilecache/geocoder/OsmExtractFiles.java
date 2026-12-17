package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.lockard.xyztilecache.cache.UpstreamThrottle;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/**
 * An area's OSM extract on disk ({@code source.osm.pbf} or {@code source.osm} in its directory),
 * however it arrived: downloaded, uploaded or queried. Checks what it receives, guards free disk
 * space, and opens the {@link OsmFileReader} over it.
 */
@Component
public class OsmExtractFiles {

  private static final Logger LOGGER = LoggerFactory.getLogger(OsmExtractFiles.class);

  static final String PBF_FILE = "source.osm.pbf";
  static final String XML_FILE = "source.osm";

  private final XyzConfiguration configuration;
  private final GeocoderService geocoder;
  private final UpstreamThrottle throttle;
  private final HttpClient http =
      HttpClient.newBuilder()
          .followRedirects(HttpClient.Redirect.NORMAL)
          .connectTimeout(Duration.ofSeconds(30))
          .build();

  public OsmExtractFiles(
      XyzConfiguration configuration, GeocoderService geocoder, UpstreamThrottle throttle) {
    this.configuration = configuration;
    this.geocoder = geocoder;
    this.throttle = throttle;
  }

  /** The area's extract on disk, if any. */
  public Optional<Path> sourceFile(String id) {
    Path dir = geocoder.areaDir(id);
    for (String name : List.of(PBF_FILE, XML_FILE)) {
      if (Files.isRegularFile(dir.resolve(name))) return Optional.of(dir.resolve(name));
    }
    return Optional.empty();
  }

  /** Opens the reader over an extract, clipped to {@code bbox} (null = all of it). */
  public OsmFileReader reader(
      Path source, GeocoderArea.GeoBox bbox, Path workDir, BuildProgress progress)
      throws IOException, InterruptedException {
    Path osmconf;
    String configured = configuration.getGeocoder().getOsmconf();
    if (configured != null && !configured.isBlank()) {
      osmconf = Paths.get(configured);
    } else {
      osmconf = workDir.resolve("osmconf.ini");
      try (InputStream in = new ClassPathResource("geocoder/osmconf.ini").getInputStream()) {
        Files.copy(in, osmconf, StandardCopyOption.REPLACE_EXISTING);
      }
    }
    return OsmFileReader.open(
        configuration.getGeocoder().getOgr2ogrCommand(), osmconf, source, bbox, workDir, progress);
  }

  /**
   * Fetches an extract with {@code request} (replacing the area's previous one once complete).
   * Offline, or if the fetch fails, the extract already on disk is used.
   *
   * @param what for messages, e.g. the URL
   */
  public Path fetch(String id, HttpRequest request, String what, BuildProgress progress)
      throws IOException, InterruptedException {
    Optional<Path> existing = sourceFile(id);
    if (configuration.isOffline()) {
      return existing.orElseThrow(
          () -> new IOException("Offline mode: cannot download " + what + "."));
    }
    Path dir = geocoder.areaDir(id);
    Files.createDirectories(dir);
    Path tmp = dir.resolve("download.tmp");
    try {
      HttpResponse<InputStream> response =
          http.send(request, HttpResponse.BodyHandlers.ofInputStream());
      try (InputStream in = response.body()) {
        if (response.statusCode() != 200) {
          throw new IOException(
              "Download of " + what + " answered HTTP " + response.statusCode() + ".");
        }
        long total = response.headers().firstValueAsLong("Content-Length").orElse(0);
        copy(in, tmp, total, progress, "downloading");
      }
      return install(id, tmp);
    } catch (IOException e) {
      Files.deleteIfExists(tmp);
      if (progress.cancelled()) throw new InterruptedException("Build cancelled.");
      if (existing.isPresent()) {
        LOGGER.warn(
            "Download of {} failed ({}); building from the previous extract.",
            what,
            e.getMessage());
        return existing.get();
      }
      throw e;
    }
  }

  /** A GET with the cache's User-Agent. */
  public HttpRequest get(String url) {
    return HttpRequest.newBuilder(URI.create(url))
        .GET()
        .header("User-Agent", throttle.userAgent())
        .build();
  }

  /**
   * Stores an uploaded extract.
   *
   * @throws IllegalArgumentException if it is not an OSM PBF or XML file
   */
  public Path receive(String id, InputStream in) throws IOException {
    Path dir = geocoder.areaDir(id);
    Files.createDirectories(dir);
    Path tmp = dir.resolve("upload.tmp");
    try {
      copy(in, tmp, 0, BuildProgress.NONE, null);
      return install(id, tmp);
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  private void copy(InputStream in, Path target, long total, BuildProgress progress, String phase)
      throws IOException {
    Path base = Paths.get(configuration.getBaseTileDirectory());
    byte[] buffer = new byte[1 << 16];
    long written = 0;
    try (OutputStream out = Files.newOutputStream(target)) {
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
        written += read;
        if ((written & ((1 << 24) - 1)) < read) {
          if (Files.getFileStore(base).getUsableSpace() < configuration.getMinFreeDiskBytes()) {
            throw new IOException("Not enough free disk space for the extract.");
          }
          if (progress.cancelled()) throw new IOException("Build cancelled.");
          if (phase != null) progress.update(phase, written, total);
        }
      }
    }
  }

  /** Moves a verified extract into place as {@code source.osm.pbf} or {@code source.osm}. */
  private Path install(String id, Path tmp) throws IOException {
    String kind = sniff(tmp);
    Path dir = geocoder.areaDir(id);
    Path target = dir.resolve(kind.equals("pbf") ? PBF_FILE : XML_FILE);
    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    Files.deleteIfExists(dir.resolve(kind.equals("pbf") ? XML_FILE : PBF_FILE));
    return target;
  }

  /**
   * {@code pbf} or {@code xml}, from the first bytes.
   *
   * @throws IllegalArgumentException for anything else
   */
  static String sniff(Path file) throws IOException {
    byte[] head;
    try (InputStream in = Files.newInputStream(file)) {
      head = in.readNBytes(64);
    }
    // PBF: a 4-byte big-endian BlobHeader length, then field 1 (type) = "OSMHeader".
    if (head.length > 16 && head[4] == 0x0A && head[5] == 9) {
      String type = new String(head, 6, 9, StandardCharsets.US_ASCII);
      if (type.equals("OSMHeader")) return "pbf";
    }
    String text = new String(head, StandardCharsets.UTF_8).replace("﻿", "").stripLeading();
    if (text.startsWith("<?xml") || text.startsWith("<osm")) return "xml";
    if (head.length > 2 && (head[0] & 0xff) == 0x1f && (head[1] & 0xff) == 0x8b
        || head.length > 2 && head[0] == 'B' && head[1] == 'Z' && head[2] == 'h') {
      throw new IllegalArgumentException(
          "Compressed .osm files are not supported; use an .osm.pbf extract (or uncompress it).");
    }
    throw new IllegalArgumentException("Not an OSM extract: expected an .osm.pbf or .osm file.");
  }
}
