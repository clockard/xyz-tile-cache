package org.lockard.xyztilecache.geocoder;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/**
 * Answers geocoding queries from the gazetteers of every READY area the caller may read. Each area
 * keeps its index under {@code _geocoder/{id}/index-<n>/}, named by the {@code current} file; a
 * rebuild or import writes a new directory, flips {@code current} and retires the old searcher once
 * its in-flight queries finish.
 */
@Service
public class GeocoderService {

  private static final Logger LOGGER = LoggerFactory.getLogger(GeocoderService.class);

  /** Under the base tile directory. The underscore keeps it out of the layer-id namespace. */
  public static final String ROOT_DIR = "_geocoder";

  static final String CURRENT_FILE = "current";

  /** Reverse-geocoding detail by zoom: Nominatim's zoom → address rank table. */
  private static final int[] ZOOM_RANK = {
    4, 4, 4, 4, 4, 8, 8, 8, 12, 12, 16, 16, 18, 20, 22, 25, 26, 27, 30
  };

  private final XyzConfiguration configuration;
  private final GeocoderAreaStore store;
  private final LayerAccessService access;
  private final Map<String, Opened> open = new ConcurrentHashMap<>();

  private record Opened(String dirName, GeocoderIndex index) {}

  public GeocoderService(
      XyzConfiguration configuration, GeocoderAreaStore store, LayerAccessService access) {
    this.configuration = configuration;
    this.store = store;
    this.access = access;
  }

  @PreDestroy
  void closeAll() {
    open.values().forEach(o -> o.index().close());
    open.clear();
  }

  // ── Directories ─────────────────────────────────────────────────────────

  public Path root() {
    return Paths.get(configuration.getBaseTileDirectory())
        .toAbsolutePath()
        .normalize()
        .resolve(ROOT_DIR);
  }

  public Path areaDir(String id) {
    if (!GeocoderArea.SAFE_ID.matcher(id).matches()) {
      throw new IllegalArgumentException("Invalid geocoder area id: " + id);
    }
    return root().resolve(id);
  }

  /** A fresh, empty directory for a new index of {@code id}. */
  public Path newIndexDir(String id) throws IOException {
    Path dir =
        areaDir(id).resolve("index-" + System.currentTimeMillis() + "-" + System.nanoTime() % 1000);
    Files.createDirectories(dir);
    return dir;
  }

  /** The index directory {@code current} names; empty if the area has never been built. */
  public Optional<Path> currentIndexDir(String id) {
    Path pointer = areaDir(id).resolve(CURRENT_FILE);
    try {
      if (!Files.exists(pointer)) return Optional.empty();
      String name = Files.readString(pointer, StandardCharsets.UTF_8).trim();
      Path dir = areaDir(id).resolve(name).normalize();
      if (!name.startsWith("index-") || !dir.startsWith(areaDir(id)) || !Files.isDirectory(dir)) {
        return Optional.empty();
      }
      return Optional.of(dir);
    } catch (IOException e) {
      return Optional.empty();
    }
  }

  /**
   * Makes {@code indexDir} the area's index: flips {@code current}, swaps the searcher and deletes
   * older index directories.
   */
  public void activate(String id, Path indexDir) throws IOException {
    Path dir = areaDir(id);
    Path tmp = dir.resolve(CURRENT_FILE + ".tmp");
    Files.writeString(tmp, indexDir.getFileName().toString(), StandardCharsets.UTF_8);
    Files.move(
        tmp,
        dir.resolve(CURRENT_FILE),
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE);
    Opened previous = open.remove(id);
    if (previous != null) previous.index().close();
    try (Stream<Path> children = Files.list(dir)) {
      for (Path child : children.toList()) {
        String name = child.getFileName().toString();
        if (name.startsWith("index-") && !child.equals(indexDir)) {
          deleteTree(child);
        }
      }
    }
  }

  /** Closes and deletes everything of an area. */
  public void drop(String id) {
    Opened previous = open.remove(id);
    if (previous != null) previous.index().close();
    try {
      deleteTree(areaDir(id));
    } catch (IOException e) {
      LOGGER.warn("Could not delete geocoder area directory {}: {}", id, e.getMessage());
    }
  }

  static void deleteTree(Path dir) throws IOException {
    if (!Files.exists(dir)) return;
    try (Stream<Path> walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  // ── Access ──────────────────────────────────────────────────────────────

  public boolean canRead(GeocoderArea area, Authentication auth) {
    return access.canRead(area.allowedUsers(), area.allowedGroups(), auth);
  }

  /**
   * Built areas the caller may query. An area that is being rebuilt, or whose rebuild failed, keeps
   * answering from its previous index.
   */
  public List<GeocoderArea> readableAreas(Authentication auth) {
    return store.list().stream().filter(a -> a.builtAt() != null && canRead(a, auth)).toList();
  }

  /** Newest build time among the readable areas. */
  public Optional<Instant> dataUpdated(Authentication auth) {
    return readableAreas(auth).stream()
        .map(GeocoderArea::builtAt)
        .filter(java.util.Objects::nonNull)
        .max(Comparator.naturalOrder());
  }

  // ── Queries ─────────────────────────────────────────────────────────────

  /** A search, already validated. {@code viewbox} is {@code [minLon, minLat, maxLon, maxLat]}. */
  public record SearchParams(
      String query,
      int limit,
      double[] viewbox,
      boolean bounded,
      Set<String> countryCodes,
      Set<String> layers,
      String featureType,
      Set<Long> excludePlaceIds,
      boolean dedupe) {}

  public List<GeoPlace> search(SearchParams params, Authentication auth) throws IOException {
    GeocoderIndex.Filters filters = searchFilters(params);
    List<GeocoderIndex.Hit> hits = new ArrayList<>();
    for (GeocoderArea area : readableAreas(auth)) {
      if (params.bounded()
          && params.viewbox() != null
          && !area.bbox().intersects(params.viewbox())) {
        continue;
      }
      try (Lease lease = lease(area)) {
        if (lease == null) continue;
        hits.addAll(
            rescore(
                params.query(),
                lease.index().search(params.query(), filters, params.limit() * 3 + 5)));
      }
    }
    hits.sort(Comparator.comparingDouble(GeocoderIndex.Hit::score).reversed());
    List<GeoPlace> out = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (GeocoderIndex.Hit h : hits) {
      GeoPlace p = h.place();
      if (!seen.add(p.key())) continue;
      if (params.dedupe() && !seen.add(dedupeKey(p))) continue;
      out.add(p);
      if (out.size() >= params.limit()) break;
    }
    return out;
  }

  /**
   * Scores comparable across areas. Lucene's text scores depend on each index's word statistics (a
   * word rare in a country-sized index outscores the same match in a small world index), so they
   * only count relative to the area's best hit; how well the place's own name matches the query and
   * its importance decide between areas.
   */
  static List<GeocoderIndex.Hit> rescore(String query, List<GeocoderIndex.Hit> hits) {
    if (hits.isEmpty()) return hits;
    double top = hits.getFirst().score();
    String firstPart = query.contains(",") ? query.substring(0, query.indexOf(',')) : query;
    String wanted = GeocoderIndex.normalize(firstPart);
    List<String> words = GeocoderIndex.tokens(firstPart);
    List<GeocoderIndex.Hit> out = new ArrayList<>(hits.size());
    for (GeocoderIndex.Hit h : hits) {
      GeoPlace p = h.place();
      boolean exact = false;
      Set<String> nameWords = new HashSet<>();
      List<String> names = new ArrayList<>();
      if (p.name() != null) names.add(p.name());
      if (p.names() != null) names.addAll(p.names().values());
      for (String n : names) {
        if (GeocoderIndex.normalize(n).equals(wanted)) exact = true;
        nameWords.addAll(GeocoderIndex.tokens(n));
      }
      long covered = words.stream().filter(nameWords::contains).count();
      double cover = words.isEmpty() ? 0 : (double) covered / words.size();
      double relative = top > 0 ? h.score() / top : 0;
      double score = (exact ? 2 : 0) + cover + 2 * p.importance() + 0.5 * relative;
      out.add(new GeocoderIndex.Hit(p, score));
    }
    return out;
  }

  /**
   * Street segments (and other split features) of the same name in the same place are one result,
   * as in Nominatim's {@code dedupe=1}.
   */
  private static String dedupeKey(GeoPlace p) {
    if (p.name() == null) return "key:" + p.key();
    Map<String, String> a = p.address();
    String where = "";
    // A river or lake crosses towns: one result per region, not per town along it.
    boolean water =
        "waterway".equals(p.cls()) || ("natural".equals(p.cls()) && "water".equals(p.type()));
    List<String> scope =
        water
            ? List.of("county", "state", "country")
            : List.of("suburb", "city", "town", "village", "hamlet", "postcode");
    for (String k : scope) {
      if (a.get(k) != null) where += k + "=" + a.get(k) + ";";
    }
    return "dup:" + p.cls() + "|" + p.type() + "|" + p.name() + "|" + where;
  }

  private static GeocoderIndex.Filters searchFilters(SearchParams p) {
    Integer minRank = null;
    Integer maxRank = null;
    Set<String> classes = null;
    if (p.featureType() != null) {
      classes = Set.of("place", "boundary");
      switch (p.featureType()) {
        case "country" -> {
          minRank = 4;
          maxRank = 4;
        }
        case "state" -> {
          minRank = 5;
          maxRank = 9;
        }
        case "city" -> {
          minRank = 10;
          maxRank = 16;
        }
        case "settlement" -> {
          minRank = 8;
          maxRank = 20;
        }
        default ->
            throw new IllegalArgumentException(
                "featureType must be one of country, state, city, settlement.");
      }
    }
    return new GeocoderIndex.Filters(
        p.layers(),
        p.countryCodes(),
        minRank,
        maxRank,
        classes,
        p.excludePlaceIds(),
        p.viewbox(),
        p.bounded());
  }

  /** Address rank a reverse query at {@code zoom} may answer with. */
  public static int maxRankForZoom(int zoom) {
    return ZOOM_RANK[Math.clamp(zoom, 0, ZOOM_RANK.length - 1)];
  }

  public Optional<GeoPlace> reverse(
      double lat, double lon, int zoom, Set<String> layers, Authentication auth)
      throws IOException {
    int maxRank = maxRankForZoom(zoom);
    GeocoderIndex.Filters filters =
        new GeocoderIndex.Filters(layers, null, null, null, null, null, null, false);
    GeocoderIndex.Hit street = null;
    GeocoderIndex.Hit area = null;
    for (GeocoderArea a : readableAreas(auth)) {
      if (!a.bbox().contains(lat, lon)) continue;
      try (Lease lease = lease(a)) {
        if (lease == null) continue;
        Optional<GeocoderIndex.Hit> hit = lease.index().reverse(lat, lon, maxRank, filters);
        if (hit.isEmpty()) continue;
        GeocoderIndex.Hit h = hit.get();
        if (h.place().placeRank() >= 26) {
          // Streets, addresses, POIs: the nearest.
          if (street == null || h.score() < street.score()) street = h;
        } else if (area == null
            || h.place().placeRank() > area.place().placeRank()
            || (h.place().placeRank() == area.place().placeRank() && h.score() < area.score())) {
          // Areas and places: the most detailed.
          area = h;
        }
      }
    }
    GeocoderIndex.Hit best = street != null ? street : area;
    return Optional.ofNullable(best).map(GeocoderIndex.Hit::place);
  }

  /** Places by key ({@code N123}, {@code W4}, {@code R5}), in the order asked. */
  public List<GeoPlace> lookup(List<String> keys, Authentication auth) throws IOException {
    Map<String, GeoPlace> found = new LinkedHashMap<>();
    for (GeocoderArea a : readableAreas(auth)) {
      List<String> missing = keys.stream().filter(k -> !found.containsKey(k)).toList();
      if (missing.isEmpty()) break;
      try (Lease lease = lease(a)) {
        if (lease == null) continue;
        for (GeoPlace p : lease.index().lookup(missing)) found.putIfAbsent(p.key(), p);
      }
    }
    return keys.stream().map(found::get).filter(java.util.Objects::nonNull).toList();
  }

  // ── Index handles ───────────────────────────────────────────────────────

  /** One query's hold on an area's index. */
  public record Lease(GeocoderIndex index) implements AutoCloseable {
    @Override
    public void close() {
      index.release();
    }
  }

  /** The area's current index, opened (or reopened after a rebuild) on demand; null if none. */
  Lease lease(GeocoderArea area) {
    for (int attempt = 0; attempt < 3; attempt++) {
      Optional<Path> dir = currentIndexDir(area.id());
      if (dir.isEmpty()) return null;
      String name = dir.get().getFileName().toString();
      Opened opened =
          open.compute(
              area.id(),
              (id, existing) -> {
                if (existing != null && existing.dirName().equals(name)) return existing;
                if (existing != null) existing.index().close();
                try {
                  return new Opened(name, GeocoderIndex.open(dir.get()));
                } catch (IOException e) {
                  LOGGER.warn("Cannot open geocoder index of area {}: {}", id, e.getMessage());
                  return null;
                }
              });
      if (opened == null) return null;
      if (opened.index().tryAcquire()) return new Lease(opened.index());
      // Swapped out between lookup and acquire: try again with the new one.
    }
    return null;
  }
}
