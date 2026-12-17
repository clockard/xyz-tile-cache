package org.lockard.xyztilecache.geocoder;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.LowerCaseFilter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.miscellaneous.ASCIIFoldingFilter;
import org.apache.lucene.analysis.miscellaneous.PerFieldAnalyzerWrapper;
import org.apache.lucene.analysis.ngram.EdgeNGramTokenFilter;
import org.apache.lucene.analysis.standard.StandardTokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.FeatureField;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.document.LatLonDocValuesField;
import org.apache.lucene.document.LatLonPoint;
import org.apache.lucene.document.LatLonShape;
import org.apache.lucene.document.ShapeField;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.geo.Circle;
import org.apache.lucene.geo.Line;
import org.apache.lucene.geo.Polygon;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause.Occur;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.Sort;
import org.apache.lucene.search.TermInSetQuery;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.BytesRef;
import tools.jackson.databind.json.JsonMapper;

/**
 * One area's gazetteer: a Lucene index of {@link GeoPlace}s with text, point and shape fields.
 * Read-only once built; a rebuild writes a new index and the caller swaps searchers.
 */
public final class GeocoderIndex implements Closeable {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  // Field names.
  static final String KEY = "key";
  static final String PLACE_ID = "place_id";
  static final String NAME = "name";
  static final String NAME_EXACT = "name_exact";
  static final String ALL = "all";
  static final String ALL_PREFIX = "all_prefix";
  static final String CLASS = "class";
  static final String LAYER = "layer";
  static final String COUNTRY = "country_code";
  static final String RANK = "rank";
  static final String LOCATION = "location";
  static final String SHAPE = "shape";
  static final String FEATURES = "features";
  static final String IMPORTANCE = "importance";
  static final String DATA = "data";
  static final String GEOMETRY = "geometry";

  /** A street further than this from a point inside a named lake or park loses to it. */
  static final double DETAIL_STREET_DISTANCE_M = 50;

  /** Longest prefix the edge n-grams cover; longer typed words match whole words only. */
  static final int MAX_PREFIX = 20;

  /** Words: Unicode tokens, lowercased, accents folded ("Zürich" = "zurich"). */
  static final Analyzer TEXT =
      new Analyzer() {
        @Override
        protected TokenStreamComponents createComponents(String fieldName) {
          Tokenizer tokenizer = new StandardTokenizer();
          TokenStream stream = new ASCIIFoldingFilter(new LowerCaseFilter(tokenizer));
          return new TokenStreamComponents(tokenizer, stream);
        }
      };

  /** Word prefixes, for matching a word still being typed. */
  static final Analyzer PREFIX =
      new Analyzer() {
        @Override
        protected TokenStreamComponents createComponents(String fieldName) {
          Tokenizer tokenizer = new StandardTokenizer();
          TokenStream stream = new ASCIIFoldingFilter(new LowerCaseFilter(tokenizer));
          stream = new EdgeNGramTokenFilter(stream, 2, MAX_PREFIX, true);
          return new TokenStreamComponents(tokenizer, stream);
        }
      };

  private final Directory directory;
  private final DirectoryReader reader;
  private final IndexSearcher searcher;

  private GeocoderIndex(Directory directory) throws IOException {
    this.directory = directory;
    this.reader = DirectoryReader.open(directory);
    this.searcher = new IndexSearcher(reader);
  }

  /**
   * Takes a reference for one query; false if the index is already closed (swapped out by a
   * rebuild). Pair with {@link #release()}.
   */
  public boolean tryAcquire() {
    return reader.tryIncRef();
  }

  public void release() {
    try {
      reader.decRef();
      if (reader.getRefCount() == 0) directory.close();
    } catch (IOException ignored) {
      // Nothing to recover: the files are deleted with the index directory.
    }
  }

  public static GeocoderIndex open(Path dir) throws IOException {
    return new GeocoderIndex(FSDirectory.open(dir));
  }

  public int size() {
    return reader.numDocs();
  }

  /** Drops the index's own reference: it closes once in-flight queries release theirs. */
  @Override
  public void close() {
    release();
  }

  // ── Writing ─────────────────────────────────────────────────────────────

  public static Writer writer(Path dir) throws IOException {
    return new Writer(dir);
  }

  /** Builds a fresh index in an empty directory. */
  public static final class Writer implements Closeable {
    private final Directory directory;
    private final IndexWriter writer;
    private long count;

    private Writer(Path dir) throws IOException {
      directory = FSDirectory.open(dir);
      IndexWriterConfig config =
          new IndexWriterConfig(new PerFieldAnalyzerWrapper(TEXT, Map.of(ALL_PREFIX, PREFIX)));
      config.setOpenMode(IndexWriterConfig.OpenMode.CREATE);
      config.setRAMBufferSizeMB(64);
      writer = new IndexWriter(directory, config);
    }

    public void add(GeoPlace place) throws IOException {
      writer.addDocument(toDocument(place));
      count++;
    }

    public long count() {
      return count;
    }

    /** Commits and closes; the index is complete once this returns. */
    @Override
    public void close() throws IOException {
      try {
        writer.forceMerge(1);
        writer.commit();
      } finally {
        writer.close();
        directory.close();
      }
    }

    /** Abandons the index (the caller deletes the directory). */
    public void abort() {
      try {
        writer.rollback();
      } catch (IOException ignored) {
        // The directory is about to be deleted.
      }
      try {
        directory.close();
      } catch (IOException ignored) {
        // Same.
      }
    }
  }

  static Document toDocument(GeoPlace p) {
    Document doc = new Document();
    doc.add(new StringField(KEY, p.key(), Field.Store.NO));
    doc.add(new StringField(PLACE_ID, Long.toString(p.placeId()), Field.Store.NO));
    StringBuilder all = new StringBuilder();
    Set<String> names = new HashSet<>();
    if (p.names() != null) names.addAll(p.names().values());
    if (p.name() != null) names.add(p.name());
    for (String n : names) {
      doc.add(new TextField(NAME, n, Field.Store.NO));
      doc.add(new StringField(NAME_EXACT, normalize(n), Field.Store.NO));
      all.append(n).append(' ');
    }
    if (p.address() != null) {
      p.address()
          .forEach(
              (k, v) -> {
                if (!"country_code".equals(k)) all.append(v).append(' ');
              });
    }
    String text = all.toString();
    doc.add(new TextField(ALL, text, Field.Store.NO));
    doc.add(new TextField(ALL_PREFIX, text, Field.Store.NO));
    doc.add(new StringField(CLASS, p.cls(), Field.Store.NO));
    doc.add(new StringField(LAYER, p.layer(), Field.Store.NO));
    if (p.countryCode() != null) doc.add(new StringField(COUNTRY, p.countryCode(), Field.Store.NO));
    doc.add(new IntPoint(RANK, p.placeRank()));
    doc.add(new LatLonPoint(LOCATION, lat(p.lat()), lon(p.lon())));
    doc.add(new LatLonDocValuesField(LOCATION, lat(p.lat()), lon(p.lon())));
    for (Field f : shapeFields(p)) doc.add(f);
    doc.add(new FeatureField(FEATURES, IMPORTANCE, (float) Math.max(p.importance(), 1e-5)));
    doc.add(new StoredField(DATA, new BytesRef(JSON.writeValueAsBytes(Stored.of(p)))));
    if (p.geometry() != null && !(p.geometry() instanceof Geometry.Point)) {
      doc.add(new StoredField(GEOMETRY, JSON.writeValueAsString(p.geometry().toGeoJson())));
    }
    return doc;
  }

  /** Lines and polygons as shapes (for reverse lookups); the point itself otherwise. */
  private static List<Field> shapeFields(GeoPlace p) {
    List<Field> out = new ArrayList<>();
    try {
      switch (p.geometry()) {
        case Geometry.Polygons polys -> {
          for (List<double[][]> polygon : polys.polygons()) {
            out.addAll(List.of(LatLonShape.createIndexableFields(SHAPE, lucenePolygon(polygon))));
          }
        }
        case Geometry.Lines lines -> {
          for (double[][] line : lines.lines()) {
            double[] lats = new double[line.length];
            double[] lons = new double[line.length];
            for (int i = 0; i < line.length; i++) {
              lons[i] = lon(line[i][0]);
              lats[i] = lat(line[i][1]);
            }
            out.addAll(List.of(LatLonShape.createIndexableFields(SHAPE, new Line(lats, lons))));
          }
        }
        case null, default -> {}
      }
    } catch (IllegalArgumentException e) {
      // Invalid geometry Lucene cannot tessellate (self-intersecting ring, ...): index the point.
      out.clear();
    }
    if (out.isEmpty()) {
      out.addAll(List.of(LatLonShape.createIndexableFields(SHAPE, lat(p.lat()), lon(p.lon()))));
    }
    return out;
  }

  /** Lucene refuses coordinates off the globe; data at the antimeridian can stray past it. */
  private static double lon(double v) {
    return Math.clamp(v, -180.0, 180.0);
  }

  private static double lat(double v) {
    return Math.clamp(v, -90.0, 90.0);
  }

  private static Polygon lucenePolygon(List<double[][]> rings) {
    Polygon[] holes = new Polygon[rings.size() - 1];
    for (int i = 1; i < rings.size(); i++) holes[i - 1] = luceneRing(rings.get(i));
    Polygon outer = luceneRing(rings.getFirst());
    return new Polygon(outer.getPolyLats(), outer.getPolyLons(), holes);
  }

  private static Polygon luceneRing(double[][] ring) {
    double[] lats = new double[ring.length];
    double[] lons = new double[ring.length];
    for (int i = 0; i < ring.length; i++) {
      lons[i] = lon(ring[i][0]);
      lats[i] = lat(ring[i][1]);
    }
    return new Polygon(lats, lons);
  }

  /** The analyzed words of {@code text}, space-joined: what exact-name matching compares. */
  static String normalize(String text) {
    return String.join(" ", tokens(text));
  }

  static List<String> tokens(String text) {
    List<String> out = new ArrayList<>();
    if (text == null) return out;
    try (TokenStream ts = TEXT.tokenStream(NAME, text)) {
      CharTermAttribute term = ts.addAttribute(CharTermAttribute.class);
      ts.reset();
      while (ts.incrementToken()) out.add(term.toString());
      ts.end();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out;
  }

  // ── Searching ───────────────────────────────────────────────────────────

  /** A result and how well it matched (text score, or metres for reverse lookups). */
  public record Hit(GeoPlace place, double score) {}

  /** Filters shared by search and reverse; null/empty = no restriction. */
  public record Filters(
      Set<String> layers,
      Set<String> countryCodes,
      Integer minRank,
      Integer maxRank,
      Set<String> classes,
      Collection<Long> excludePlaceIds,
      double[] viewbox, // minLon, minLat, maxLon, maxLat
      boolean bounded) {

    static Filters none() {
      return new Filters(null, null, null, null, null, null, null, false);
    }
  }

  /**
   * Free-text search: every word must match a name or an address part; the last may be a prefix.
   */
  public List<Hit> search(String query, Filters filters, int limit) throws IOException {
    List<String> words = tokens(query);
    if (words.isEmpty()) return List.of();
    String firstPart = query.contains(",") ? query.substring(0, query.indexOf(',')) : query;
    boolean typing = !query.endsWith(" ") && !query.endsWith(",");

    BooleanQuery.Builder q = new BooleanQuery.Builder();
    for (int i = 0; i < words.size(); i++) {
      String w = words.get(i);
      Query word = new TermQuery(new Term(ALL, w));
      if (i == words.size() - 1 && typing && w.length() <= MAX_PREFIX && w.length() >= 2) {
        word =
            new BooleanQuery.Builder()
                .add(word, Occur.SHOULD)
                .add(new BoostQuery(new TermQuery(new Term(ALL_PREFIX, w)), 0.3f), Occur.SHOULD)
                .build();
      }
      q.add(word, Occur.MUST);
      q.add(new BoostQuery(new TermQuery(new Term(NAME, w)), 1.5f), Occur.SHOULD);
    }
    q.add(
        new BoostQuery(new TermQuery(new Term(NAME_EXACT, normalize(firstPart))), 6f),
        Occur.SHOULD);
    // Importance decides among equally good name matches (the town "Vaduz" before a bus stop
    // or helipad of that name), as in Nominatim.
    q.add(FeatureField.newSaturationQuery(FEATURES, IMPORTANCE, 16f, 0.3f), Occur.SHOULD);
    if (filters.viewbox() != null && !filters.bounded()) {
      q.add(new BoostQuery(boxQuery(filters.viewbox()), 2f), Occur.SHOULD);
    }
    addFilters(q, filters, true);
    TopDocs top = searcher.search(q.build(), limit);
    return hits(top, true);
  }

  /** Every place in the index (for tests and diagnostics; unbounded). */
  List<GeoPlace> all() throws IOException {
    int n = Math.max(1, reader.numDocs());
    return hits(searcher.search(new org.apache.lucene.search.MatchAllDocsQuery(), n), false)
        .stream()
        .map(Hit::place)
        .toList();
  }

  /** Places with these keys ({@code N123}, ...). */
  public List<GeoPlace> lookup(Collection<String> keys) throws IOException {
    if (keys.isEmpty()) return List.of();
    List<BytesRef> terms = keys.stream().map(BytesRef::new).toList();
    TopDocs top = searcher.search(new TermInSetQuery(KEY, terms), keys.size());
    return hits(top, false).stream().map(Hit::place).toList();
  }

  /**
   * The best answer at {@code lat,lon} for a detail level up to {@code maxRank}: the nearest
   * street, address or POI (rank 26+) within a few hundred metres, unless the point is inside a
   * named lake, park or landuse (rank 22-25) and the street is further than {@link
   * #DETAIL_STREET_DISTANCE_M}; else the finest area containing the point, or a finer place node
   * nearby. The hit's score is its distance in metres (0 inside an area).
   */
  public Optional<Hit> reverse(double lat, double lon, int maxRank, Filters filters)
      throws IOException {
    int areaMax = Math.min(maxRank, 25);
    BooleanQuery.Builder q = new BooleanQuery.Builder();
    q.add(IntPoint.newRangeQuery(RANK, 1, areaMax), Occur.FILTER);
    q.add(
        LatLonShape.newPointQuery(
            SHAPE, ShapeField.QueryRelation.INTERSECTS, new double[] {lat, lon}),
        Occur.FILTER);
    addFilters(q, filters, false);
    Hit best = null;
    for (Hit h : hits(searcher.search(q.build(), 200), false)) {
      if (!(h.place().geometry() instanceof Geometry.Polygons polys) || !polys.contains(lat, lon)) {
        continue;
      }
      if (best == null || h.place().placeRank() > best.place().placeRank()) {
        best = new Hit(h.place(), 0);
      }
    }

    if (maxRank >= 26) {
      for (double radius : new double[] {100, 400, 1500}) {
        BooleanQuery.Builder near = new BooleanQuery.Builder();
        near.add(IntPoint.newRangeQuery(RANK, 26, maxRank), Occur.FILTER);
        near.add(
            new BooleanQuery.Builder()
                .add(LatLonPoint.newDistanceQuery(LOCATION, lat, lon, radius), Occur.SHOULD)
                .add(
                    LatLonShape.newDistanceQuery(
                        SHAPE, ShapeField.QueryRelation.INTERSECTS, new Circle(lat, lon, radius)),
                    Occur.SHOULD)
                .build(),
            Occur.FILTER);
        addFilters(near, filters, false);
        Optional<Hit> street = nearest(searcher.search(near.build(), 200), lat, lon, radius);
        if (street.isPresent()) {
          // Inside a named lake, park or landuse well away from any street: that is the answer.
          boolean insideDetail = best != null && best.place().placeRank() >= 22;
          if (!insideDetail || street.get().score() <= DETAIL_STREET_DISTANCE_M) return street;
          return Optional.of(best);
        }
      }
    }
    if (best != null && best.place().placeRank() >= 22) return Optional.of(best);

    // A settlement or district drawn as a point, finer than the finest containing area and within
    // the distance it stands for (a village 2 km away, not 15).
    int minRank = best == null ? 1 : best.place().placeRank() + 1;
    if (minRank <= areaMax) {
      BooleanQuery.Builder near = new BooleanQuery.Builder();
      near.add(IntPoint.newRangeQuery(RANK, minRank, areaMax), Occur.FILTER);
      near.add(new TermQuery(new Term(CLASS, "place")), Occur.FILTER);
      near.add(LatLonPoint.newDistanceQuery(LOCATION, lat, lon, 20_000), Occur.FILTER);
      addFilters(near, filters, false);
      TopDocs top =
          searcher.search(
              near.build(), 20, new Sort(LatLonDocValuesField.newDistanceSort(LOCATION, lat, lon)));
      Hit place = null;
      for (Hit h : hits(top, false)) {
        double d = Geometry.haversine(lat, lon, h.place().lat(), h.place().lon());
        OsmTags.PlaceType type = OsmTags.PLACES.get(h.place().type());
        double reach = type != null && type.radius() > 0 ? type.radius() : 1_000;
        if (d > reach) continue;
        if (place == null || h.place().placeRank() > place.place().placeRank()) {
          place = new Hit(h.place(), d);
        }
      }
      if (place != null) return Optional.of(place);
    }
    return Optional.ofNullable(best);
  }

  private Optional<Hit> nearest(TopDocs top, double lat, double lon, double radius)
      throws IOException {
    Hit best = null;
    for (Hit h : hits(top, false)) {
      GeoPlace p = h.place();
      double d =
          p.geometry() != null
              ? p.geometry().distanceMeters(lat, lon)
              : Geometry.haversine(lat, lon, p.lat(), p.lon());
      if (d > radius) continue;
      // An address or POI only loses to a street that is clearly closer.
      double effective = p.placeRank() >= 30 ? d * 0.8 : d;
      if (best == null || effective < best.score()) best = new Hit(p, effective);
    }
    if (best == null) return Optional.empty();
    GeoPlace p = best.place();
    return Optional.of(new Hit(p, p.placeRank() >= 30 ? best.score() / 0.8 : best.score()));
  }

  private static void addFilters(BooleanQuery.Builder q, Filters f, boolean ranks) {
    if (f.layers() != null && !f.layers().isEmpty()) {
      q.add(termSet(LAYER, f.layers()), Occur.FILTER);
    }
    if (f.countryCodes() != null && !f.countryCodes().isEmpty()) {
      q.add(termSet(COUNTRY, f.countryCodes()), Occur.FILTER);
    }
    if (f.classes() != null && !f.classes().isEmpty()) {
      q.add(termSet(CLASS, f.classes()), Occur.FILTER);
    }
    if (ranks && (f.minRank() != null || f.maxRank() != null)) {
      q.add(
          IntPoint.newRangeQuery(
              RANK, f.minRank() == null ? 0 : f.minRank(), f.maxRank() == null ? 30 : f.maxRank()),
          Occur.FILTER);
    }
    if (f.excludePlaceIds() != null && !f.excludePlaceIds().isEmpty()) {
      q.add(
          termSet(PLACE_ID, f.excludePlaceIds().stream().map(String::valueOf).toList()),
          Occur.MUST_NOT);
    }
    if (f.viewbox() != null && f.bounded()) {
      q.add(boxQuery(f.viewbox()), Occur.FILTER);
    }
  }

  private static Query termSet(String field, Collection<String> values) {
    return new TermInSetQuery(field, values.stream().map(BytesRef::new).toList());
  }

  private static Query boxQuery(double[] box) {
    return LatLonPoint.newBoxQuery(LOCATION, box[1], box[3], box[0], box[2]);
  }

  private List<Hit> hits(TopDocs top, boolean scored) throws IOException {
    StoredFields stored = searcher.storedFields();
    List<Hit> out = new ArrayList<>(top.scoreDocs.length);
    for (ScoreDoc sd : top.scoreDocs) {
      Document doc = stored.document(sd.doc);
      out.add(new Hit(fromDocument(doc), scored ? sd.score : 0));
    }
    return out;
  }

  static GeoPlace fromDocument(Document doc) {
    BytesRef data = doc.getBinaryValue(DATA);
    Stored s =
        JSON.readValue(
            new String(data.bytes, data.offset, data.length, StandardCharsets.UTF_8), Stored.class);
    String geometry = doc.get(GEOMETRY);
    Geometry g =
        geometry != null
            ? Geometry.fromGeoJson(JSON.readTree(geometry))
            : new Geometry.Point(s.lon(), s.lat());
    return s.toPlace(g);
  }

  /** The stored form of a {@link GeoPlace} (its geometry is stored separately, as GeoJSON). */
  record Stored(
      String key,
      String cls,
      String type,
      String name,
      Map<String, String> names,
      Map<String, String> address,
      String addressType,
      Map<String, String> extratags,
      double lat,
      double lon,
      double[] bbox,
      int placeRank,
      double importance,
      String countryCode,
      String layer) {

    static Stored of(GeoPlace p) {
      return new Stored(
          p.key(),
          p.cls(),
          p.type(),
          p.name(),
          p.names(),
          p.address(),
          p.addressType(),
          p.extratags(),
          p.lat(),
          p.lon(),
          p.bbox(),
          p.placeRank(),
          p.importance(),
          p.countryCode(),
          p.layer());
    }

    GeoPlace toPlace(Geometry geometry) {
      return new GeoPlace(
          key,
          cls,
          type,
          name,
          names == null ? Map.of() : names,
          address == null ? new LinkedHashMap<>() : address,
          addressType,
          extratags == null ? Map.of() : extratags,
          lat,
          lon,
          bbox,
          placeRank,
          importance,
          countryCode,
          layer,
          geometry);
    }
  }
}
