package org.lockard.xyztilecache.geocoder;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads an OSM extract (PBF or XML) with GDAL's {@code ogr2ogr}: its OSM driver assembles ways and
 * multipolygons into GeoJSON sequences for the {@code points}, {@code lines} and {@code
 * multipolygons} layers, keeping only features with a name or a house number inside the bbox. OSM
 * extracts carry administrative boundaries, and every feature keeps its OSM id.
 */
public final class OsmFileReader implements FeatureReader {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final List<String> LAYERS = List.of("multipolygons", "points", "lines");
  private static final int LOG_TAIL_LINES = 40;

  private final List<Path> files;

  private OsmFileReader(List<Path> files) {
    this.files = files;
  }

  /** Raised when {@code ogr2ogr} is not installed. */
  public static class ToolUnavailableException extends IOException {
    ToolUnavailableException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * Converts {@code source} (within {@code bbox}; null = all of it) into GeoJSON sequences in
   * {@code workDir}, ready to read.
   */
  public static OsmFileReader open(
      String ogr2ogr,
      Path osmconf,
      Path source,
      GeocoderArea.GeoBox bbox,
      Path workDir,
      BuildProgress progress)
      throws IOException, InterruptedException {
    List<Path> files = new ArrayList<>();
    int step = 0;
    for (String layer : LAYERS) {
      progress.update("extracting " + layer, step++, LAYERS.size());
      Path out = workDir.resolve(layer + ".geojsonl");
      extract(ogr2ogr, osmconf, source, bbox, layer, out, workDir, progress);
      files.add(out);
    }
    return new OsmFileReader(files);
  }

  @Override
  public Capabilities capabilities() {
    return new Capabilities(true, false);
  }

  @Override
  public void forEach(FeatureConsumer consumer) throws IOException {
    for (Path file : files) {
      forEach(file, consumer);
    }
  }

  // ── ogr2ogr ─────────────────────────────────────────────────────────────

  private static void extract(
      String ogr2ogr,
      Path osmconf,
      Path source,
      GeocoderArea.GeoBox bbox,
      String layer,
      Path out,
      Path workDir,
      BuildProgress progress)
      throws IOException, InterruptedException {
    List<String> cmd = new ArrayList<>();
    cmd.add(ogr2ogr);
    cmd.addAll(List.of("-f", "GeoJSONSeq", "-oo", "CONFIG_FILE=" + osmconf.toAbsolutePath()));
    if (bbox != null) {
      cmd.addAll(
          List.of(
              "-spat", fmt(bbox.west()), fmt(bbox.south()), fmt(bbox.east()), fmt(bbox.north())));
    }
    cmd.addAll(
        List.of(
            "-where",
            "all_tags LIKE '%\"name%' OR all_tags LIKE '%\"addr:housenumber\"%'",
            "-lco",
            "COORDINATE_PRECISION=7",
            "--config",
            "CPL_TMPDIR",
            workDir.toAbsolutePath().toString(),
            out.toAbsolutePath().toString(),
            source.toAbsolutePath().toString(),
            layer));
    Process process;
    try {
      process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
    } catch (IOException e) {
      throw new ToolUnavailableException(
          "'" + ogr2ogr + "' (GDAL) is not available; building from OSM extracts requires it.", e);
    }
    progress.attach(process);
    List<String> tail = new ArrayList<>();
    try (BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        tail.add(line);
        if (tail.size() > LOG_TAIL_LINES) tail.removeFirst();
      }
    }
    int exit = process.waitFor();
    if (progress.cancelled()) throw new InterruptedException("Build cancelled.");
    if (exit != 0 || !Files.exists(out)) {
      throw new IOException(
          "ogr2ogr (%s) exited %d: %s".formatted(layer, exit, String.join("\n", tail).trim()));
    }
  }

  private static String fmt(double v) {
    return String.format(Locale.ROOT, "%.7f", v);
  }

  // ── GeoJSON sequence reading ────────────────────────────────────────────

  static void forEach(Path file, FeatureConsumer consumer) throws IOException {
    if (!Files.exists(file)) return;
    String layer = file.getFileName().toString();
    try (InputStream in = Files.newInputStream(file);
        BufferedReader reader =
            new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        // GeoJSONSeq may prefix records with the RS character.
        line = line.replace("\u001e", "").trim();
        if (line.isEmpty()) continue;
        SourceFeature f = parse(JSON.readTree(line), layer);
        if (f != null) consumer.accept(f);
      }
    }
  }

  static SourceFeature parse(JsonNode feature, String layerFile) {
    JsonNode props = feature.get("properties");
    if (props == null) return null;
    Geometry geometry = Geometry.fromGeoJson(feature.get("geometry"));
    if (geometry == null) return null;
    String key;
    String osmId = text(props.get("osm_id"));
    String wayId = text(props.get("osm_way_id"));
    if (layerFile.startsWith("points")) {
      key = "N" + osmId;
    } else if (layerFile.startsWith("lines")) {
      key = "W" + osmId;
    } else {
      key = osmId != null ? "R" + osmId : "W" + wayId;
    }
    if (key.endsWith("null")) return null;
    return new SourceFeature(key, tags(props.get("all_tags")), geometry);
  }

  private static String text(JsonNode n) {
    return n == null || n.isNull() ? null : n.asString();
  }

  /** {@code all_tags} as written by GDAL: a JSON object, a JSON string, or an hstore string. */
  static Map<String, String> tags(JsonNode node) {
    Map<String, String> out = new LinkedHashMap<>();
    if (node == null || node.isNull()) return out;
    if (node.isString()) {
      String s = node.asString().trim();
      if (s.startsWith("{")) {
        return tags(JSON.readTree(s));
      }
      return hstore(s);
    }
    for (Map.Entry<String, JsonNode> e : node.properties()) {
      out.put(e.getKey(), e.getValue().asString());
    }
    return out;
  }

  /** Parses {@code "k"=>"v","k2"=>"v2"} with backslash escapes. */
  static Map<String, String> hstore(String s) {
    Map<String, String> out = new LinkedHashMap<>();
    int i = 0;
    while (i < s.length()) {
      int[] end = new int[1];
      String k = quoted(s, i, end);
      if (k == null) break;
      i = s.indexOf("=>", end[0]);
      if (i < 0) break;
      String v = quoted(s, i + 2, end);
      if (v == null) break;
      out.put(k, v);
      i = end[0];
      while (i < s.length() && (s.charAt(i) == ',' || s.charAt(i) == ' ')) i++;
    }
    return out;
  }

  private static String quoted(String s, int from, int[] end) {
    int start = s.indexOf('"', from);
    if (start < 0) return null;
    StringBuilder sb = new StringBuilder();
    for (int i = start + 1; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '\\' && i + 1 < s.length()) {
        sb.append(s.charAt(++i));
      } else if (c == '"') {
        end[0] = i + 1;
        return sb.toString();
      } else {
        sb.append(c);
      }
    }
    return null;
  }
}
