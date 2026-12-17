package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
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
import org.springframework.stereotype.Component;

/**
 * Turns the named features of any source into a gazetteer, the same way for every source. Pass 1
 * collects what addresses are made of: administrative and place areas, place points, streets, and,
 * for sources without boundaries, the bundled country outlines. Pass 2 classifies each feature
 * ({@link OsmTags}), builds its address ({@link AddressResolver}) and indexes it. Sources differ
 * only in their {@link FeatureReader.Capabilities}, never by name.
 */
@Component
public class GazetteerPipeline {

  private static final Logger LOGGER = LoggerFactory.getLogger(GazetteerPipeline.class);

  /** Most points kept in a stored geometry (after simplification). */
  static final int MAX_GEOMETRY_POINTS = 2000;

  /** A region's label point stands for the region within this distance (same country only). */
  static final double STATE_REACH_M = 400_000;

  private final CountryBoundaries countries;

  public GazetteerPipeline(CountryBoundaries countries) {
    this.countries = countries;
  }

  /** A place node, kept from pass 1 so an area it labels can take its position and names. */
  record PlaceNode(String key, double[] point, Map<String, String> tags) {}

  private record AreaCandidate(
      SourceFeature feature, Geometry.Polygons polygons, OsmTags.Kind kind) {}

  public BuildResult run(FeatureReader reader, GeocoderIndex.Writer writer, BuildProgress progress)
      throws IOException, InterruptedException {
    boolean boundaries = reader.capabilities().adminBoundaries();

    // Pass 1: what addresses are made of.
    progress.update("collecting places", 0, 0);
    AddressResolver resolver = new AddressResolver();
    List<SourceFeature> placePoints = new ArrayList<>();
    Map<String, List<PlaceNode>> placeNodes = new HashMap<>();
    List<AreaCandidate> areas = new ArrayList<>();
    Map<String, SourceFeature> countryLabels = new LinkedHashMap<>();
    reader.forEach(
        f -> {
          Map<String, String> tags = f.tags();
          String name = tags.get("name");
          String place = tags.get("place");
          if ("country".equals(place) && name != null && tags.get("wikidata") != null) {
            countryLabels.putIfAbsent(tags.get("wikidata"), f);
          }
          if (f.geometry() instanceof Geometry.Point point) {
            if (place != null && name != null && OsmTags.PLACES.containsKey(place)) {
              placePoints.add(f);
              placeNodes
                  .computeIfAbsent(name, k -> new ArrayList<>())
                  .add(new PlaceNode(f.key(), point.representativePoint(), tags));
            }
          } else if (f.geometry() instanceof Geometry.Polygons polys) {
            OsmTags.Kind kind = OsmTags.classify(tags, true);
            if (kind != null && ("boundary".equals(kind.cls()) || "place".equals(kind.cls()))) {
              areas.add(new AreaCandidate(f, polys, kind));
            } else if (kind != null && "highway".equals(kind.cls())) {
              resolver.addStreet(new AddressResolver.Street(name, simplify(polys, 30)));
            }
          } else if (f.geometry() instanceof Geometry.Lines
              && name != null
              && tags.containsKey("highway")) {
            resolver.addStreet(new AddressResolver.Street(name, f.geometry()));
          }
        });

    // Countries: from the source's boundaries, else the bundled outlines.
    Map<String, String> countryCodeOf = new HashMap<>();
    if (!boundaries) {
      for (CountryBoundaries.Country c : countries.countries()) {
        SourceFeature label = c.wikidata() == null ? null : countryLabels.get(c.wikidata());
        if (label != null && c.iso() != null) {
          countryCodeOf.put(label.key(), c.iso().toUpperCase(Locale.ROOT));
        }
        // Named as the source names it (its language), else Natural Earth's English name.
        String name = label != null ? label.tags().get("name") : c.name();
        if (name != null) {
          resolver.addArea(new AddressResolver.Area(name, "country", 4, c.geometry(), c.iso()));
        }
      }
    }

    // Place nodes that label an area of the same name are folded into that area (Nominatim's
    // "linked places"): one result for the city, at its label point, with the node's names.
    Map<String, PlaceNode> labels = new HashMap<>();
    Set<String> linkedNodes = new HashSet<>();
    for (AreaCandidate a : areas) {
      String name = a.feature().tags().get("name");
      for (PlaceNode node : placeNodes.getOrDefault(name, List.of())) {
        if (a.polygons().contains(node.point()[1], node.point()[0])
            && linkedNodes.add(node.key())) {
          labels.put(a.feature().key(), node);
          break;
        }
      }
      resolver.addArea(
          new AddressResolver.Area(
              name,
              a.kind().addressType(),
              a.kind().rank(),
              (Geometry.Polygons) simplify(a.polygons(), a.kind().rank()),
              OsmTags.countryCode(a.feature().tags())));
    }

    for (SourceFeature f : placePoints) {
      OsmTags.PlaceType type = OsmTags.PLACES.get(f.tags().get("place"));
      if (!boundaries && "country".equals(type.addressKey())) {
        continue; // countries come from the outlines
      }
      double reach =
          !boundaries && "state".equals(type.addressKey()) ? STATE_REACH_M : type.radius();
      double[] p = f.geometry().representativePoint();
      resolver.addPlace(
          new AddressResolver.PlacePoint(
              f.tags().get("name"),
              type.addressKey(),
              type.rank(),
              p[1],
              p[0],
              reach,
              boundaries ? null : resolver.countryAt(p[1], p[0])));
    }
    LOGGER.info(
        "Gazetteer pass 1: {} areas, {} place points, {} linked place nodes.",
        resolver.areaCount(),
        placePoints.size(),
        linkedNodes.size());

    // Pass 2: index.
    BuildResult.Tally tally = new BuildResult.Tally();
    progress.update("indexing", 0, 0);
    reader.forEach(
        f -> {
          if (f.contextOnly() || linkedNodes.contains(f.key())) return;
          SourceFeature feature = f;
          String iso = countryCodeOf.get(f.key());
          if (iso != null) {
            Map<String, String> tags = new LinkedHashMap<>(f.tags());
            tags.put("ISO3166-1", iso);
            feature = new SourceFeature(f.key(), tags, f.geometry(), f.contextOnly());
          }
          GeoPlace place = toPlace(feature, resolver, labels.get(f.key()));
          if (place != null) {
            writer.add(place);
            tally.add(place);
            if (tally.count() % 10_000 == 0) {
              progress.update("indexing (" + tally.count() + " places)", 0, 0);
            }
          }
        });
    if (progress.cancelled()) throw new InterruptedException("Build cancelled.");
    return tally.result();
  }

  static GeoPlace toPlace(SourceFeature f, AddressResolver resolver, PlaceNode label) {
    boolean area = f.geometry() instanceof Geometry.Polygons;
    Map<String, String> tags = f.tags();
    if (label != null) {
      tags = new LinkedHashMap<>(tags);
      for (Map.Entry<String, String> t : label.tags().entrySet()) {
        tags.putIfAbsent(t.getKey(), t.getValue());
      }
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
}
