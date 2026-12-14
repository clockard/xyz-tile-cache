package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Country polygons for gazetteers built from vector tiles, whose place labels carry no country:
 * Natural Earth's 1:10m admin-0 countries (public domain), simplified to about 1 km ({@code
 * geocoder/countries.geojson.gz}, made by {@code scripts/geocoder-countries.py}). Loaded on first
 * use.
 */
@Component
public class CountryBoundaries {

  static final String RESOURCE = "geocoder/countries.geojson.gz";

  /** One country: ISO 3166-1 alpha-2 (lowercase, may be null), English name, Wikidata id. */
  public record Country(String iso, String name, String wikidata, Geometry.Polygons geometry) {}

  private volatile List<Country> countries;

  public List<Country> countries() {
    List<Country> loaded = countries;
    if (loaded == null) {
      synchronized (this) {
        if (countries == null) countries = load();
        loaded = countries;
      }
    }
    return loaded;
  }

  private static List<Country> load() {
    try (InputStream in = new GZIPInputStream(new ClassPathResource(RESOURCE).getInputStream())) {
      JsonNode root = JsonMapper.builder().build().readTree(in);
      List<Country> out = new ArrayList<>();
      for (JsonNode f : root.get("features")) {
        JsonNode p = f.get("properties");
        if (!(Geometry.fromGeoJson(f.get("geometry")) instanceof Geometry.Polygons polys)) continue;
        out.add(new Country(text(p, "iso"), text(p, "name"), text(p, "wikidata"), polys));
      }
      return List.copyOf(out);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String text(JsonNode p, String key) {
    JsonNode n = p.get(key);
    return n == null || n.isNull() ? null : n.asString();
  }
}
