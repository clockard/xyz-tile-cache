package org.lockard.xyztilecache.geocoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Pure functions of the geocoder: geometry, tag rules, vector schemas, formats, MVT decoding. */
class GeocoderUnitTest {

  static final JsonMapper JSON = JsonMapper.builder().build();

  static Geometry geo(String json) {
    return Geometry.fromGeoJson(JSON.readTree(json));
  }

  // ── Geometry ────────────────────────────────────────────────────────────

  @Test
  void parsesEveryGeoJsonType() {
    assertThat(geo("{\"type\":\"Point\",\"coordinates\":[1,2]}"))
        .isEqualTo(new Geometry.Point(1, 2));
    assertThat(geo("{\"type\":\"MultiPoint\",\"coordinates\":[[3,4],[5,6]]}"))
        .isEqualTo(new Geometry.Point(3, 4));
    assertThat(geo("{\"type\":\"LineString\",\"coordinates\":[[0,0],[1,1]]}"))
        .isInstanceOf(Geometry.Lines.class);
    assertThat(geo("{\"type\":\"MultiLineString\",\"coordinates\":[[[0,0],[1,1]],[[2,2]]]}"))
        .isInstanceOfSatisfying(Geometry.Lines.class, l -> assertThat(l.lines()).hasSize(1));
    assertThat(geo("{\"type\":\"Polygon\",\"coordinates\":[[[0,0],[1,0],[1,1],[0,1]]]}"))
        .isInstanceOfSatisfying(
            Geometry.Polygons.class,
            p -> assertThat(p.polygons().getFirst().getFirst()).hasNumberOfRows(5)); // closed
    assertThat(
            geo(
                "{\"type\":\"MultiPolygon\",\"coordinates\":[[[[0,0],[1,0],[1,1],[0,0]]],[[[5,5],[6,5]]]]}"))
        .isInstanceOfSatisfying(Geometry.Polygons.class, p -> assertThat(p.polygons()).hasSize(1));
    assertThat(
            geo(
                "{\"type\":\"GeometryCollection\",\"geometries\":[{\"type\":\"Bogus\"},{\"type\":\"Point\",\"coordinates\":[7,8]}]}"))
        .isEqualTo(new Geometry.Point(7, 8));
    assertThat(geo("{\"type\":\"GeometryCollection\"}")).isNull();
    assertThat(geo("{\"type\":\"Point\",\"coordinates\":[1]}")).isNull();
    assertThat(geo("{\"type\":\"MultiPoint\",\"coordinates\":[]}")).isNull();
    assertThat(geo("{\"type\":\"LineString\",\"coordinates\":[[0,0]]}")).isNull();
    assertThat(geo("{\"type\":\"MultiLineString\",\"coordinates\":[[[0,0]]]}")).isNull();
    assertThat(geo("{\"type\":\"Polygon\",\"coordinates\":[[[0,0],[1,0]]]}")).isNull();
    assertThat(geo("{\"type\":\"MultiPolygon\",\"coordinates\":[]}")).isNull();
    assertThat(geo("{\"type\":\"Circle\"}")).isNull();
    assertThat(geo("{}")).isNull();
    assertThat(Geometry.fromGeoJson(null)).isNull();
  }

  @Test
  void polygonsWithHolesAndConcaveShapes() {
    // A square with a hole in the middle: the centroid is in the hole.
    Geometry.Polygons donut =
        (Geometry.Polygons)
            geo(
                "{\"type\":\"Polygon\",\"coordinates\":[[[0,0],[10,0],[10,10],[0,10],[0,0]],"
                    + "[[3,3],[7,3],[7,7],[3,7],[3,3]]]}");
    assertThat(donut.contains(5, 5)).isFalse();
    assertThat(donut.contains(1, 1)).isTrue();
    double[] p = donut.representativePoint();
    assertThat(donut.contains(p[1], p[0])).isTrue();
    assertThat(donut.distanceMeters(5, 5)).isGreaterThan(200_000);
    assertThat(donut.distanceMeters(1, 1)).isZero();
    assertThat(donut.toGeoJson()).containsEntry("type", "Polygon");
    assertThat(donut.pointCount()).isEqualTo(10);
    // A U shape: the centroid falls in the notch.
    Geometry.Polygons u =
        (Geometry.Polygons)
            geo(
                "{\"type\":\"Polygon\",\"coordinates\":[[[0,0],[9,0],[9,9],[6,9],[6,2],[3,2],[3,9],[0,9],[0,0]]]}");
    double[] q = u.representativePoint();
    assertThat(u.contains(q[1], q[0])).isTrue();
    // Multi: the larger part wins; GeoJSON is a MultiPolygon.
    Geometry.Polygons two =
        (Geometry.Polygons)
            geo(
                "{\"type\":\"MultiPolygon\",\"coordinates\":[[[[0,0],[1,0],[1,1],[0,1],[0,0]]],"
                    + "[[[10,10],[14,10],[14,14],[10,14],[10,10]]]]}");
    assertThat(two.representativePoint()[0]).isBetween(10.0, 14.0);
    assertThat(two.toGeoJson()).containsEntry("type", "MultiPolygon");
    assertThat(two.bbox()).containsExactly(0, 0, 14, 14);
    // Degenerate ring: centroid of the bbox.
    Geometry.Polygons flat =
        new Geometry.Polygons(
            List.of(List.<double[][]>of(new double[][] {{0, 0}, {1, 0}, {2, 0}, {0, 0}})));
    assertThat(flat.representativePoint()).isNotNull();
  }

  @Test
  void linesAndSimplification() {
    Geometry.Lines lines =
        new Geometry.Lines(
            List.of(
                new double[][] {{0, 0}, {0.5, 0.00001}, {1, 0}}, new double[][] {{5, 5}, {5, 5}}));
    assertThat(lines.representativePoint()[0])
        .isCloseTo(0.5, org.assertj.core.data.Offset.offset(0.01));
    assertThat(lines.toGeoJson()).containsEntry("type", "MultiLineString");
    Geometry simple = lines.simplify(0.001);
    assertThat(simple.pointCount()).isEqualTo(4);
    assertThat(lines.simplify(0).pointCount()).isEqualTo(5);
    assertThat(lines.distanceMeters(0.001, 0.5)).isLessThan(200);
    assertThat(
            new Geometry.Lines(List.<double[][]>of(new double[][] {{0, 0}})).distanceMeters(0, 0))
        .isZero();
    Geometry.Point point = new Geometry.Point(1, 2);
    assertThat(point.simplify(1)).isSameAs(point);
    assertThat(point.pointCount()).isEqualTo(1);
    assertThat(point.bbox()).containsExactly(1, 2, 1, 2);
    Geometry.Polygons square =
        (Geometry.Polygons)
            geo(
                "{\"type\":\"Polygon\",\"coordinates\":[[[0,0],[0.5,0.000001],[1,0],[1,1],[0,1],[0,0]],[[0.2,0.2],[0.2000001,0.2],[0.2,0.2000001],[0.2,0.2]]]}");
    Geometry.Polygons simplified = (Geometry.Polygons) square.simplify(0.01);
    assertThat(simplified.polygons().getFirst().getFirst()).hasNumberOfRows(5);
  }

  @Test
  void geoBox() {
    GeocoderArea.GeoBox box = new GeocoderArea.GeoBox(0, 0, 10, 10);
    assertThat(box.contains(5, 5)).isTrue();
    assertThat(box.contains(11, 5)).isFalse();
    assertThat(box.covers(new GeocoderArea.GeoBox(1, 1, 2, 2))).isTrue();
    assertThat(box.covers(new GeocoderArea.GeoBox(-1, 1, 2, 2))).isFalse();
    assertThat(box.intersects(new double[] {9, 9, 20, 20})).isTrue();
    assertThat(box.intersects(new double[] {11, 0, 20, 20})).isFalse();
    assertThat(box.validated()).isSameAs(box);
    for (GeocoderArea.GeoBox bad :
        List.of(
            new GeocoderArea.GeoBox(-181, 0, 1, 1),
            new GeocoderArea.GeoBox(0, -91, 1, 1),
            new GeocoderArea.GeoBox(1, 0, 1, 1),
            new GeocoderArea.GeoBox(0, 1, 1, 1),
            new GeocoderArea.GeoBox(0, 0, 181, 1),
            new GeocoderArea.GeoBox(0, 0, 1, 91))) {
      assertThatThrownBy(bad::validated).isInstanceOf(IllegalArgumentException.class);
    }
  }

  // ── OSM tags ────────────────────────────────────────────────────────────

  static OsmTags.Kind kind(boolean area, String... kv) {
    Map<String, String> tags = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) tags.put(kv[i], kv[i + 1]);
    return OsmTags.classify(tags, area);
  }

  @Test
  void classifiesTags() {
    assertThat(
            kind(true, "name", "X", "boundary", "administrative", "admin_level", "4").addressType())
        .isEqualTo("state");
    assertThat(
            kind(
                    true,
                    "name",
                    "X",
                    "boundary",
                    "administrative",
                    "admin_level",
                    "8",
                    "place",
                    "town")
                .addressType())
        .isEqualTo("town");
    // Out-of-range or missing level: not a boundary, nothing else either.
    assertThat(kind(true, "name", "X", "boundary", "administrative", "admin_level", "x")).isNull();
    assertThat(kind(false, "name", "X", "boundary", "administrative", "admin_level", "4")).isNull();
    assertThat(kind(false, "name", "X", "place", "hamlet").rank()).isEqualTo(20);
    assertThat(kind(false, "name", "X", "place", "unknown_type")).isNull();
    assertThat(kind(false, "name", "A1", "highway", "motorway").rank()).isEqualTo(26);
    assertThat(kind(false, "name", "Lane", "highway", "service").rank()).isEqualTo(27);
    OsmTags.Kind stop = kind(false, "name", "Stop", "highway", "bus_stop");
    assertThat(stop.layer()).isEqualTo("poi");
    assertThat(kind(false, "name", "Central", "railway", "station").rank()).isEqualTo(30);
    assertThat(kind(false, "name", "Line", "railway", "rail").rank()).isEqualTo(26);
    assertThat(kind(false, "name", "Hotel", "tourism", "hotel").importance()).isGreaterThan(0.15);
    assertThat(kind(false, "name", "No", "amenity", "no")).isNull();
    assertThat(kind(true, "name", "Lake", "natural", "water").rank()).isEqualTo(22);
    assertThat(kind(false, "name", "River", "waterway", "river").rank()).isEqualTo(22);
    assertThat(kind(false, "name", "Peak", "natural", "peak").rank()).isEqualTo(30);
    assertThat(kind(true, "name", "Farmland", "landuse", "farmland").rank()).isEqualTo(22);
    assertThat(kind(false, "name", "Tower", "man_made", "tower").layer()).isEqualTo("manmade");
    assertThat(kind(false, "addr:housenumber", "1").type()).isEqualTo("house");
    assertThat(kind(false, "shop", "bakery")).isNull(); // unnamed
    assertThat(kind(false, "name", "Thing", "foo", "bar")).isNull();
  }

  @Test
  void tagHelpers() {
    assertThat(OsmTags.withPopularity(0.5, Map.of("population", "1,000,000", "wikipedia", "en:X")))
        .isGreaterThan(0.6);
    assertThat(OsmTags.withPopularity(0.5, Map.of("population", "lots"))).isEqualTo(0.5);
    assertThat(OsmTags.withPopularity(2, Map.of())).isEqualTo(1.0);
    assertThat(
            OsmTags.addressTags(
                Map.of("addr:place", "Farm", "addr:country", "DE", "addr:state", " ")))
        .containsEntry("road", "Farm")
        .containsEntry("country_code", "de")
        .doesNotContainKey("state");
    assertThat(OsmTags.addressTags(Map.of("addr:country", "Germany"))).isEmpty();
    assertThat(OsmTags.countryCode(Map.of("ISO3166-1:alpha2", "FR"))).isEqualTo("fr");
    assertThat(OsmTags.countryCode(Map.of("ISO3166-1", "France"))).isNull();
    assertThat(OsmTags.names(Map.of("name", "A", "alt_name:de", "B", "old_name", " ", "note", "x")))
        .containsOnlyKeys("name", "alt_name:de");
    Map<String, String> many = new LinkedHashMap<>();
    for (int i = 0; i < 60; i++) many.put("k" + i, "v");
    assertThat(OsmTags.extratags(many, "amenity")).hasSize(40);
    assertThat(OsmTags.parseInt(null, 7)).isEqualTo(7);
    for (int level = 2; level <= 12; level++) assertThat(OsmTags.adminKey(level)).isNotBlank();
  }

  // ── Vector schemas ──────────────────────────────────────────────────────

  static Map<String, String> vt(String layer, Object... kv) {
    Map<String, Object> props = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) props.put((String) kv[i], kv[i + 1]);
    return VectorSchema.tags(layer, props);
  }

  @Test
  void mapsVectorSchemas() {
    assertThat(vt("places", "kind", "region", "name", "R")).containsEntry("place", "state");
    assertThat(vt("places", "pmap:kind", "locality", "name", "T")).containsEntry("place", "town");
    assertThat(vt("places", "kind", "neighbourhood", "kind_detail", "quarter", "name", "Q"))
        .containsEntry("place", "quarter");
    assertThat(vt("places", "kind", "macrohood", "name", "M")).containsEntry("place", "suburb");
    assertThat(vt("places", "kind", "neighbourhood", "name", "N"))
        .containsEntry("place", "neighbourhood");
    assertThat(vt("places", "kind", "locality", "name", "P", "population", 5000L))
        .containsEntry("population", "5000");
    assertThat(vt("places", "kind", "ocean", "name", "O")).isNull();
    assertThat(vt("pois", "kind", "unknown_kind", "name", "U"))
        .containsEntry("amenity", "unknown_kind");
    assertThat(vt("pois", "name", "Nothing")).containsEntry("amenity", "yes");
    for (String[] road :
        new String[][] {{"highway", "motorway"}, {"path", "path"}, {"other", "road"}}) {
      assertThat(vt("roads", "kind", road[0], "name", "R")).containsEntry("highway", road[1]);
    }
    assertThat(vt("roads", "name", "R")).containsEntry("highway", "road");
    assertThat(vt("water", "kind", "river", "name", "W")).containsEntry("waterway", "river");
    assertThat(vt("water", "kind", "bay", "name", "W")).containsEntry("natural", "bay");
    assertThat(vt("water", "name", "W")).containsEntry("natural", "water");
    assertThat(vt("transit", "name", "Station")).containsEntry("railway", "station");
    assertThat(vt("landuse", "kind", "park", "name", "Park")).containsEntry("leisure", "park");
    assertThat(vt("landuse", "kind", "farmland", "name", "F")).containsEntry("landuse", "farmland");
    assertThat(vt("natural", "kind", "scree", "name", "S")).containsEntry("natural", "scree");
    assertThat(vt("landcover", "name", "L")).containsEntry("natural", "yes");
    assertThat(vt("earth", "name", "E")).isNull();
    assertThat(vt("buildings", "addr_housenumber", "5", "addr_street", "Elm"))
        .containsEntry("addr:street", "Elm");
    assertThat(vt("buildings", "name", "Hall")).containsEntry("building", "yes");
    assertThat(vt("place", "class", "continent", "name", "C")).isNull();
    assertThat(vt("place", "name", "C")).isNull();
    assertThat(vt("place", "class", "city", "name", "C", "iso_a2", "XX"))
        .doesNotContainKey("ISO3166-1");
    assertThat(vt("poi", "class", "shop", "name", "S")).containsEntry("shop", "shop");
    assertThat(vt("transportation_name", "class", "rail", "name", "Line"))
        .containsEntry("railway", "rail");
    assertThat(vt("transportation_name", "class", "service", "subclass", "driveway", "name", "D"))
        .containsEntry("highway", "driveway");
    assertThat(vt("transportation_name", "class", "primary", "name", "P"))
        .containsEntry("highway", "primary");
    assertThat(vt("transportation_name", "name", "P")).containsEntry("highway", "road");
    assertThat(vt("housenumber")).isNull();
    assertThat(vt("water_name", "class", "lake", "name", "L")).containsEntry("natural", "water");
    assertThat(vt("waterway", "name", "R")).containsEntry("waterway", "river");
    assertThat(vt("mountain_peak", "name", "P", "ele", 1200L)).containsEntry("ele", "1200");
    assertThat(vt("aerodrome_label", "name", "A")).containsEntry("aeroway", "aerodrome");
    assertThat(vt("park", "class", "nature_reserve", "name", "N"))
        .containsEntry("leisure", "nature_reserve");
    assertThat(vt("park", "name", "N")).containsEntry("leisure", "park");
    assertThat(vt("custom", "class", "thing", "name", "T")).containsEntry("custom", "thing");
    assertThat(vt("custom", "name", "T", "name_int", "Int", "name:latin", "L", "name_en", "E"))
        .containsEntry("int_name", "Int")
        .containsEntry("name:en", "E")
        .doesNotContainKey("name:latin");
  }

  // ── Formats ─────────────────────────────────────────────────────────────

  static GeoPlace place(String key, String name) {
    Map<String, String> address = new LinkedHashMap<>();
    if (name != null) address.put("amenity", name);
    address.put("house_number", "1");
    address.put("road", "Road");
    address.put("neighbourhood", "Nb");
    address.put("suburb", "Sub");
    address.put("town", "Town");
    address.put("county", "County");
    address.put("state", "State");
    address.put("postcode", "123");
    address.put("country", "Land");
    address.put("country_code", "ld");
    return new GeoPlace(
        key,
        "amenity",
        "cafe",
        name,
        name == null ? Map.of() : Map.of("name", name, "name:fr", name + " FR"),
        address,
        "amenity",
        Map.of("wifi", "yes"),
        1,
        2,
        new double[] {0.9, 1.1, 1.9, 2.1},
        30,
        0.2,
        "ld",
        "poi",
        new Geometry.Point(2, 1));
  }

  static NominatimFormatter.Options opts(NominatimFormatter.Format f, boolean details) {
    return new NominatimFormatter.Options(
        f, details, details, details, details, List.of("fr"), "q", "L");
  }

  @Test
  @SuppressWarnings("unchecked")
  void formats() {
    GeoPlace cafe = place("N5", "Cafe");
    GeoPlace harvested = place("Xabc", null);
    Map<String, Object> geojson =
        (Map<String, Object>)
            NominatimFormatter.list(
                List.of(cafe, harvested), opts(NominatimFormatter.Format.GEOJSON, true));
    List<Map<String, Object>> features = (List<Map<String, Object>>) geojson.get("features");
    Map<String, Object> props = (Map<String, Object>) features.getFirst().get("properties");
    assertThat(props)
        .containsKeys("address", "extratags", "namedetails")
        .containsEntry("name", "Cafe FR");
    assertThat((Map<String, Object>) features.get(1).get("properties"))
        .doesNotContainKey("osm_type");
    Map<String, Object> gj =
        (Map<String, Object>)
            NominatimFormatter.single(
                Optional.of(cafe), opts(NominatimFormatter.Format.GEOCODEJSON, true));
    Map<String, Object> g =
        (Map<String, Object>)
            ((Map<String, Object>)
                    ((List<Map<String, Object>>) gj.get("features")).getFirst().get("properties"))
                .get("geocoding");
    assertThat(g)
        .containsEntry("osm_type", "N")
        .containsEntry("locality", "Nb")
        .containsEntry("district", "Sub")
        .containsEntry("city", "Town")
        .containsEntry("county", "County")
        .containsEntry("postcode", "123")
        .containsKey("extra");
    assertThat(
            NominatimFormatter.single(
                Optional.of(cafe), opts(NominatimFormatter.Format.GEOJSON, false)))
        .isInstanceOf(Map.class);
    Map<String, Object> json =
        (Map<String, Object>)
            NominatimFormatter.single(
                Optional.of(harvested), opts(NominatimFormatter.Format.JSON, true));
    assertThat(json).doesNotContainKey("osm_type").containsEntry("name", "").containsKey("geojson");
    assertThat((String) json.get("display_name")).startsWith("1, Road");
    assertThat(NominatimFormatter.error(400, "x")).containsKey("error");
    assertThat(NominatimFormatter.Format.parse(null, NominatimFormatter.Format.JSON))
        .isEqualTo(NominatimFormatter.Format.JSON);
    assertThat(NominatimFormatter.Format.GEOCODEJSON.parameter()).isEqualTo("geocodejson");
    // geocodejson types by rank
    for (int rank : new int[] {4, 8, 12, 16, 20, 24, 26, 30}) {
      GeoPlace p =
          new GeoPlace(
              "N1",
              "place",
              "x",
              "P",
              Map.of(),
              Map.of(),
              "x",
              Map.of(),
              0,
              0,
              new double[] {0, 0, 0, 0},
              rank,
              0.1,
              null,
              "address",
              null);
      Map<String, Object> out =
          (Map<String, Object>)
              NominatimFormatter.list(
                  List.of(p), opts(NominatimFormatter.Format.GEOCODEJSON, false));
      assertThat(out).containsKey("features");
    }
  }

  @Test
  void resultsFromDifferentAreasCompareByNameAndImportance() {
    GeoPlace street =
        new GeoPlace(
            "W1",
            "highway",
            "residential",
            "Moscow",
            Map.of("name", "Moscow"),
            Map.of(),
            "road",
            Map.of(),
            14,
            121,
            new double[] {0, 0, 0, 0},
            27,
            0.1,
            "ph",
            "address",
            null);
    GeoPlace city =
        new GeoPlace(
            "X1",
            "place",
            "city",
            "Москва",
            Map.of("name", "Москва", "name:en", "Moscow"),
            Map.of(),
            "city",
            Map.of(),
            55.7,
            37.6,
            new double[] {0, 0, 0, 0},
            16,
            0.88,
            "ru",
            "address",
            null);
    GeoPlace streetPart =
        new GeoPlace(
            "W2",
            "highway",
            "tertiary",
            "Moscow Street",
            Map.of(),
            Map.of(),
            "road",
            Map.of(),
            14,
            121,
            new double[] {0, 0, 0, 0},
            26,
            0.2,
            "ph",
            "address",
            null);
    // A big index scores its rare word far higher than the small world index does.
    List<GeocoderIndex.Hit> big =
        GeocoderService.rescore(
            "Moscow",
            List.of(new GeocoderIndex.Hit(street, 40), new GeocoderIndex.Hit(streetPart, 30)));
    List<GeocoderIndex.Hit> small =
        GeocoderService.rescore("Moscow", List.of(new GeocoderIndex.Hit(city, 5)));
    assertThat(small.getFirst().score()).isGreaterThan(big.getFirst().score());
    assertThat(big.getFirst().score()).isGreaterThan(big.get(1).score());
    assertThat(GeocoderService.rescore("x", List.of())).isEmpty();
  }

  static SourceFeature river(String key, double x0, double x1) {
    return new SourceFeature(
        key,
        Map.of("name", "Dry Creek", "waterway", "river"),
        new Geometry.Lines(List.<double[][]>of(new double[][] {{x0, 0}, {x1, 0}})),
        false);
  }

  @Test
  void joinsPiecesOfOneFeatureButNotNamesakes() {
    // Two touching pieces, and a namesake 1 degree away.
    List<List<SourceFeature>> c =
        GazetteerPipeline.clusters(
            List.of(river("a", 0, 0.1), river("b", 0.1, 0.2), river("far", 1.3, 1.4)));
    assertThat(c).hasSize(2);
    assertThat(c.stream().mapToInt(List::size)).containsExactlyInAnyOrder(2, 1);
    // A piece that bridges two clusters joins all three.
    assertThat(
            GazetteerPipeline.clusters(
                List.of(river("a", 0, 0.1), river("c", 0.3, 0.4), river("bridge", 0.1, 0.3))))
        .hasSize(1);
    SourceFeature joined =
        GazetteerPipeline.join(List.of(river("a", 0, 0.1), river("b", 0.1, 0.2)));
    assertThat(joined.key()).isEqualTo("a");
    assertThat(((Geometry.Lines) joined.geometry()).lines()).hasSize(2);
    assertThat(OsmTags.waterImportance("waterway", "river", false))
        .isGreaterThan(OsmTags.PLACES.get("hamlet").importance());
    assertThat(OsmTags.waterImportance("waterway", "canal", false)).isLessThan(0.15);
    assertThat(OsmTags.waterImportance("natural", "peak", false)).isEqualTo(0.15);
  }

  // ── MVT edge cases ──────────────────────────────────────────────────────

  @Test
  void mvtValueTypesAndUnknownFields() throws Exception {
    // Layer "l": one point feature with tags of every value type, plus unknown fields of each wire
    // type.
    java.io.ByteArrayOutputStream layer = new java.io.ByteArrayOutputStream();
    field(layer, 1, "l".getBytes());
    java.io.ByteArrayOutputStream feature = new java.io.ByteArrayOutputStream();
    varint(feature, 2 << 3); // unpacked tags: key 0 value 0
    varint(feature, 0);
    varint(feature, 2 << 3);
    varint(feature, 0);
    varint(feature, 1 << 3);
    varint(feature, 9);
    varint(feature, 3 << 3);
    varint(feature, 1);
    field(feature, 4, new byte[] {9, 2, 2}); // MoveTo(1) 1,1
    varint(feature, (9 << 3) | 1); // unknown fixed64
    feature.write(new byte[8]);
    varint(feature, (10 << 3) | 5); // unknown fixed32
    feature.write(new byte[4]);
    field(layer, 2, feature.toByteArray());
    field(layer, 3, "k".getBytes());
    for (byte[] value :
        new byte[][] {
          {0x15, 0, 0, (byte) 0x80, 0x3f}, // float 1.0
          {0x19, 0, 0, 0, 0, 0, 0, (byte) 0xf0, 0x3f}, // double 1.0
          {0x28, 7}, // uint 7
          {0x30, 3}, // sint -2
          {0x38, 1}, // bool true
          {0x58, 1} // unknown field: skipped, null value
        }) {
      field(layer, 4, value);
    }
    varint(layer, 5 << 3);
    varint(layer, 0); // extent 0 → default
    varint(layer, (11 << 3)); // unknown varint
    varint(layer, 1);
    java.io.ByteArrayOutputStream tile = new java.io.ByteArrayOutputStream();
    field(tile, 3, layer.toByteArray());
    varint(tile, 1 << 3); // unknown top-level field
    varint(tile, 1);
    List<MvtReader.Layer> layers = MvtReader.read(tile.toByteArray());
    assertThat(layers.getFirst().extent()).isEqualTo(4096);
    MvtReader.Feature f = layers.getFirst().features().getFirst();
    assertThat(f.id()).isEqualTo(9);
    assertThat(f.tags()).containsEntry("k", 1.0f);
    assertThatThrownBy(() -> MvtReader.read(new byte[] {(byte) 0x0b}))
        .isInstanceOf(java.io.IOException.class);
    assertThatThrownBy(() -> MvtReader.read(new byte[] {(byte) 0x80}))
        .isInstanceOf(java.io.IOException.class);
    // Corrupt command stops decoding; an unclosed ring is still returned.
    assertThat(MvtReader.geometry(new int[] {9, 2, 2, 18, 2, 2, 4, 4, 5}, MvtReader.POLYGON))
        .hasSize(1);
    assertThat(MvtReader.ringArea(new int[][] {{0, 0}, {10, 0}, {10, 10}, {0, 0}})).isPositive();
  }

  private static void field(java.io.ByteArrayOutputStream out, int n, byte[] b) {
    varint(out, (n << 3) | 2);
    varint(out, b.length);
    out.writeBytes(b);
  }

  private static void varint(java.io.ByteArrayOutputStream out, long v) {
    while ((v & ~0x7fL) != 0) {
      out.write((int) ((v & 0x7f) | 0x80));
      v >>>= 7;
    }
    out.write((int) v);
  }

  // ── PBF builder helpers ─────────────────────────────────────────────────

  @Test
  void parsesGdalOutputVariants() {
    assertThat(OsmFileReader.hstore("\"a\"=>\"1\",\"b\\\"q\"=>\"x\\\\y\""))
        .containsEntry("a", "1")
        .containsEntry("b\"q", "x\\y");
    assertThat(OsmFileReader.hstore("\"a\"=>")).isEmpty();
    assertThat(OsmFileReader.hstore("\"a\"")).isEmpty();
    assertThat(OsmFileReader.tags(JSON.readTree("\"{\\\"name\\\":\\\"X\\\"}\"")))
        .containsEntry("name", "X");
    assertThat(OsmFileReader.tags(JSON.readTree("\"\\\"name\\\"=>\\\"Y\\\"\"")))
        .containsEntry("name", "Y");
    assertThat(OsmFileReader.tags(null)).isEmpty();
    assertThat(OsmFileReader.parse(JSON.readTree("{\"type\":\"Feature\"}"), "points")).isNull();
    assertThat(
            OsmFileReader.parse(
                JSON.readTree("{\"properties\":{\"osm_id\":\"1\"},\"geometry\":null}"), "points"))
        .isNull();
    assertThat(
            OsmFileReader.parse(
                JSON.readTree(
                    "{\"properties\":{},\"geometry\":{\"type\":\"Point\",\"coordinates\":[0,0]}}"),
                "points"))
        .isNull();
    SourceFeature way =
        OsmFileReader.parse(
            JSON.readTree(
                "{\"properties\":{\"osm_way_id\":\"7\",\"osm_id\":null},\"geometry\":{\"type\":\"Point\",\"coordinates\":[0,0]}}"),
            "multipolygons.geojsonl");
    assertThat(way.key()).isEqualTo("W7");
    // A big geometry is simplified until it fits.
    double[][] ring = new double[5001][];
    for (int i = 0; i < 5000; i++) {
      double a = 2 * Math.PI * i / 5000;
      ring[i] = new double[] {Math.cos(a), Math.sin(a)};
    }
    ring[5000] = ring[0];
    Geometry big = new Geometry.Polygons(List.of(List.<double[][]>of(ring)));
    assertThat(GazetteerPipeline.simplify(big, 30).pointCount())
        .isLessThanOrEqualTo(GazetteerPipeline.MAX_GEOMETRY_POINTS);
    OsmTags.Kind city = new OsmTags.Kind("place", "city", 16, 0.6, "address", "city");
    double[] bbox = GazetteerPipeline.nominatimBbox(new Geometry.Point(0, 0), city);
    assertThat(bbox[1] - bbox[0]).isGreaterThan(0.1);
  }
}
