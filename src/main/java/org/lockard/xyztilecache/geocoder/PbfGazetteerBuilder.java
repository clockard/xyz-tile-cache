package org.lockard.xyztilecache.geocoder;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds a gazetteer from an OSM extract (PBF or XML). GDAL's {@code ogr2ogr} reads the extract
 * (its OSM driver assembles ways and multipolygons) into GeoJSON sequences for the {@code points},
 * {@code lines} and {@code multipolygons} layers, keeping only features with a name or a house
 * number inside the area. Pass 1 collects the administrative areas, place nodes and streets that
 * addresses are built from; pass 2 classifies and indexes every feature.
 */
public class PbfGazetteerBuilder {

  private static final Logger LOGGER = LoggerFactory.getLogger(PbfGazetteerBuilder.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final List<String> LAYERS = List.of("multipolygons", "points", "lines");
  private static final int LOG_TAIL_LINES = 40;

  /** Most points kept in a stored geometry (after simplification). */
  static final int MAX_GEOMETRY_POINTS = 2000;

  private final String ogr2ogr;
  private final Path osmconf;

  public PbfGazetteerBuilder(String ogr2ogr, Path osmconf) {
    this.ogr2ogr = ogr2ogr;
    this.osmconf = osmconf;
  }

  /** Raised when {@code ogr2ogr} is not installed. */
  public static class ToolUnavailableException extends IOException {
    ToolUnavailableException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * Indexes {@code source} (within {@code bbox}) into {@code writer}, using {@code workDir} for
   * intermediate files.
   *
   * @param bbox the area to read; null = the whole extract
   */
  public BuildResult build(
      Path source,
      GeocoderArea.GeoBox bbox,
      Path workDir,
      GeocoderIndex.Writer writer,
      BuildProgress progress)
      throws IOException, InterruptedException {
    Map<String, Path> files = new LinkedHashMap<>();
    int step = 0;
    for (String layer : LAYERS) {
      progress.update("extracting " + layer, step++, LAYERS.size());
      Path out = workDir.resolve(layer + ".geojsonl");
      extract(source, bbox, layer, out, workDir, progress);
      files.put(layer, out);
    }

    // Pass 1: what addresses are made of.
    AddressResolver resolver = new AddressResolver();
    Map<String, List<PlaceNode>> placeNodes = new HashMap<>();
    forEach(
        files.get("points"),
        f -> {
          String place = f.tags().get("place");
          String name = f.tags().get("name");
          if (place == null || name == null || !OsmTags.PLACES.containsKey(place)) return;
          OsmTags.PlaceType type = OsmTags.PLACES.get(place);
          double[] p = f.geometry().representativePoint();
          resolver.addPlace(
              new AddressResolver.PlacePoint(
                  name, type.addressKey(), type.rank(), p[1], p[0], type.radius()));
          placeNodes
              .computeIfAbsent(name, k -> new ArrayList<>())
              .add(new PlaceNode(f.key(), p, f.tags()));
        });

    // Place nodes that label an area of the same name are folded into that area (Nominatim's
    // "linked places"): one result for the city, at its label point, with the node's names.
    Map<String, PlaceNode> labels = new HashMap<>();
    Set<String> linkedNodes = new HashSet<>();
    forEach(
        files.get("multipolygons"),
        f -> {
          if (!(f.geometry() instanceof Geometry.Polygons polys)) return;
          OsmTags.Kind kind = OsmTags.classify(f.tags(), true);
          if (kind == null || !("boundary".equals(kind.cls()) || "place".equals(kind.cls()))) {
            if (kind != null && "highway".equals(kind.cls())) {
              resolver.addStreet(
                  new AddressResolver.Street(f.tags().get("name"), simplify(polys, 30)));
            }
            return;
          }
          String name = f.tags().get("name");
          for (PlaceNode node : placeNodes.getOrDefault(name, List.of())) {
            if (polys.contains(node.point()[1], node.point()[0]) && linkedNodes.add(node.key())) {
              labels.put(f.key(), node);
              break;
            }
          }
          resolver.addArea(
              new AddressResolver.Area(
                  name,
                  kind.addressType(),
                  kind.rank(),
                  (Geometry.Polygons) simplify(polys, kind.rank()),
                  OsmTags.countryCode(f.tags())));
        });
    forEach(
        files.get("lines"),
        f -> {
          String name = f.tags().get("name");
          if (name != null
              && f.tags().containsKey("highway")
              && f.geometry() instanceof Geometry.Lines) {
            resolver.addStreet(new AddressResolver.Street(name, f.geometry()));
          }
        });
    LOGGER.info(
        "Gazetteer pass 1: {} areas, {} place names, {} linked place nodes.",
        resolver.areaCount(),
        placeNodes.size(),
        linkedNodes.size());

    // Pass 2: index.
    BuildResult.Tally tally = new BuildResult.Tally();
    step = 0;
    for (Map.Entry<String, Path> e : files.entrySet()) {
      progress.update("indexing " + e.getKey(), step++, files.size());
      forEach(
          e.getValue(),
          f -> {
            if (linkedNodes.contains(f.key())) return;
            GeoPlace place = toPlace(f, resolver, labels.get(f.key()));
            if (place != null) {
              writer.add(place);
              tally.add(place);
              if (tally.count() % 10_000 == 0) {
                progress.update("indexing " + e.getKey() + " (" + tally.count() + " places)", 0, 0);
              }
            }
          });
      if (progress.cancelled()) throw new InterruptedException("Build cancelled.");
    }
    return tally.result();
  }

  /** A place node, kept from pass 1 so an area it labels can take its position and names. */
  private record PlaceNode(String key, double[] point, Map<String, String> tags) {}

  static GeoPlace toPlace(Feature f, AddressResolver resolver, PlaceNode label) {
    boolean area = f.geometry() instanceof Geometry.Polygons;
    Map<String, String> tags = f.tags();
    if (label != null) {
      tags = new LinkedHashMap<>(tags);
      for (Map.Entry<String, String> t : label.tags().entrySet())
        tags.putIfAbsent(t.getKey(), t.getValue());
    }
    OsmTags.Kind kind = OsmTags.classify(tags, area);
    if (kind == null) return null;
    Geometry geometry =
        f.geometry() instanceof Geometry.Point ? f.geometry() : simplify(f.geometry(), kind.rank());
    double[] point = label != null ? label.point() : f.geometry().representativePoint();
    String name = tags.get("name");
    Map<String, String> address =
        resolver.resolve(
            point[1],
            point[0],
            kind.rank(),
            kind.addressType(),
            name,
            OsmTags.addressTags(tags),
            geometry);
    String countryCode = address.get("country_code");
    if (countryCode == null) {
      countryCode = OsmTags.countryCode(tags);
      if (countryCode != null) address.put("country_code", countryCode);
    }
    return new GeoPlace(
        f.key(),
        kind.cls(),
        kind.type(),
        name,
        OsmTags.names(tags),
        address,
        kind.addressType(),
        OsmTags.extratags(tags, kind.cls()),
        point[1],
        point[0],
        nominatimBbox(geometry, kind),
        kind.rank(),
        kind.importance(),
        countryCode,
        kind.layer(),
        geometry);
  }

  /** {@code [minLat, maxLat, minLon, maxLon]}; points get a box sized to what they stand for. */
  static double[] nominatimBbox(Geometry g, OsmTags.Kind kind) {
    double[] b = g.bbox();
    if (g instanceof Geometry.Point) {
      OsmTags.PlaceType place = "place".equals(kind.cls()) ? OsmTags.PLACES.get(kind.type()) : null;
      double pad = place != null && place.radius() > 0 ? place.radius() / 2 / 111_320.0 : 0.0001;
      return new double[] {b[1] - pad, b[3] + pad, b[0] - pad, b[2] + pad};
    }
    return new double[] {b[1], b[3], b[0], b[2]};
  }

  /** Coarser geometry for larger features, capped at {@link #MAX_GEOMETRY_POINTS}. */
  static Geometry simplify(Geometry g, int rank) {
    double tolerance = rank <= 12 ? 0.002 : rank <= 20 ? 0.0005 : 0.00002;
    Geometry out = g.simplify(tolerance);
    while (out.pointCount() > MAX_GEOMETRY_POINTS && tolerance < 1) {
      tolerance *= 3;
      out = g.simplify(tolerance);
    }
    return out;
  }

  // ── ogr2ogr ─────────────────────────────────────────────────────────────

  private void extract(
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

  /** One feature of the extract. */
  record Feature(String key, Map<String, String> tags, Geometry geometry) {}

  @FunctionalInterface
  interface FeatureConsumer {
    void accept(Feature feature) throws IOException;
  }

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
        Feature f = parse(JSON.readTree(line), layer);
        if (f != null) consumer.accept(f);
      }
    }
  }

  static Feature parse(JsonNode feature, String layerFile) {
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
    return new Feature(key, tags(props.get("all_tags")), geometry);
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
