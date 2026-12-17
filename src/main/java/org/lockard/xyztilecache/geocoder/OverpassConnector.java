package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.lockard.xyztilecache.cache.UpstreamThrottle;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.springframework.stereotype.Component;

/**
 * OSM data for an area straight from the Overpass API: one query per build for the named features,
 * house numbers and administrative boundaries (state level and below) in the area's bbox, answered
 * as OSM XML and read like any extract. Countries are left out (their relations are huge); the
 * pipeline names them from the bundled outlines. Offline, or if the query fails, a rebuild reuses
 * the last answer.
 */
@Component
public class OverpassConnector implements SourceConnector {

  private final XyzConfiguration configuration;
  private final OsmExtractFiles files;
  private final UpstreamThrottle throttle;
  private final Object spacing = new Object();
  private long lastQueryMillis;

  public OverpassConnector(
      XyzConfiguration configuration, OsmExtractFiles files, UpstreamThrottle throttle) {
    this.configuration = configuration;
    this.files = files;
    this.throttle = throttle;
  }

  private XyzConfiguration.Overpass settings() {
    return configuration.getGeocoder().getOverpass();
  }

  @Override
  public GeocoderArea.Source id() {
    return GeocoderArea.Source.OVERPASS;
  }

  @Override
  public String label() {
    return "OSM data for the area (Overpass)";
  }

  @Override
  public List<String> inputs() {
    return List.of("bbox");
  }

  @Override
  public boolean enabled() {
    return settings().getUrl() != null && !settings().getUrl().isBlank();
  }

  @Override
  public void validate(GeocoderArea area) {
    if (!enabled()) {
      throw new IllegalArgumentException("Overpass is not configured (xyz.geocoder.overpass.url).");
    }
    if (area.bbox() == null) {
      throw new IllegalArgumentException("bbox is required for OVERPASS areas.");
    }
    double km2 = areaKm2(area.bbox());
    if (km2 > settings().getMaxAreaKm2()) {
      throw new IllegalArgumentException(
          String.format(
              Locale.ROOT,
              "The area is about %,.0f km², more than Overpass areas may cover (%,.0f km²): zoom in, or use an OSM extract (e.g. from Geofabrik) for a large region.",
              km2,
              settings().getMaxAreaKm2()));
    }
  }

  @Override
  public Description describe(GeocoderArea area) {
    String host = URI.create(settings().getUrl()).getHost();
    List<String> warnings = new ArrayList<>();
    if (configuration.isOffline()) {
      warnings.add("Offline: only an answer already on disk can be used.");
    }
    return new Description(
        "Query & Index",
        String.format(
            Locale.ROOT,
            "Asks Overpass (%s) for the named places, addresses and boundaries in this area (about %,.0f km²), then indexes them. Overpass is a shared service: one query per build.",
            host,
            areaKm2(area.bbox())),
        warnings);
  }

  @Override
  public FeatureReader open(GeocoderArea area, Path workDir, BuildProgress progress)
      throws IOException, InterruptedException {
    validate(area);
    if (!configuration.isOffline()) awaitTurn(progress);
    progress.update("querying Overpass", 0, 0);
    Path answer =
        files.fetch(
            area.id(), request(area.bbox()), "Overpass", progress, OverpassConnector::checkAnswer);
    return files.reader(answer, area.bbox(), workDir, progress);
  }

  /** The Overpass QL for an area. */
  String query(GeocoderArea.GeoBox b) {
    String bbox =
        String.format(Locale.ROOT, "%.6f,%.6f,%.6f,%.6f", b.south(), b.west(), b.north(), b.east());
    return "[out:xml][timeout:%d][maxsize:536870912][bbox:%s];\n"
            .formatted(settings().getTimeoutSeconds(), bbox)
        + "(\n"
        + "  node[name];\n"
        + "  way[name];\n"
        + "  node[\"addr:housenumber\"];\n"
        + "  way[\"addr:housenumber\"];\n"
        + "  rel[name][type=multipolygon];\n"
        + "  rel[boundary=administrative][admin_level~\"^([4-9]|10)$\"];\n"
        + ");\n"
        + "(._;>;);\n"
        + "out body;\n";
  }

  private HttpRequest request(GeocoderArea.GeoBox bbox) {
    String ua = settings().getUserAgent();
    return HttpRequest.newBuilder(URI.create(settings().getUrl()))
        .timeout(Duration.ofSeconds(settings().getTimeoutSeconds() + 60L))
        .header("User-Agent", ua == null || ua.isBlank() ? throttle.userAgent() : ua)
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(
            HttpRequest.BodyPublishers.ofString(
                "data=" + URLEncoder.encode(query(bbox), StandardCharsets.UTF_8)))
        .build();
  }

  /** One query at a time, {@code minIntervalMs} apart, for the whole instance. */
  private void awaitTurn(BuildProgress progress) throws InterruptedException {
    synchronized (spacing) {
      long wait = lastQueryMillis + settings().getMinIntervalMs() - System.currentTimeMillis();
      while (wait > 0) {
        if (progress.cancelled()) throw new InterruptedException("Build cancelled.");
        Thread.sleep(Math.min(wait, 200));
        wait = lastQueryMillis + settings().getMinIntervalMs() - System.currentTimeMillis();
      }
      lastQueryMillis = System.currentTimeMillis();
    }
  }

  /**
   * Overpass reports a query that ran out of time or memory as a 200 with a {@code <remark>} near
   * the end: that is a failure, not an empty area.
   */
  static void checkAnswer(Path file) throws IOException {
    String tail;
    try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r")) {
      long length = f.length();
      int n = (int) Math.min(length, 16_384);
      byte[] bytes = new byte[n];
      f.seek(length - n);
      f.readFully(bytes);
      tail = new String(bytes, StandardCharsets.UTF_8);
    }
    int start = tail.indexOf("<remark>");
    if (start >= 0) {
      int end = tail.indexOf("</remark>", start);
      String remark = tail.substring(start + 8, end < 0 ? tail.length() : end).trim();
      String lower = remark.toLowerCase(Locale.ROOT);
      if (lower.contains("error") || lower.contains("timeout") || lower.contains("timed out")) {
        throw new IOException("Overpass could not answer: " + remark);
      }
    }
  }

  /** The bbox's area on the ground. */
  static double areaKm2(GeocoderArea.GeoBox b) {
    double midLat = Math.toRadians((b.north() + b.south()) / 2);
    double width = (b.east() - b.west()) * 111.32 * Math.cos(midLat);
    double height = (b.north() - b.south()) * 110.57;
    return Math.abs(width * height);
  }
}
