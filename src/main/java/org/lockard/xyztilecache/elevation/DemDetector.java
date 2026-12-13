package org.lockard.xyztilecache.elevation;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Decides whether an uploaded GeoTIFF is elevation data or imagery from its {@code gdalinfo -json
 * -approx_stats} description. DEMs rarely say so explicitly (USGS 3DEP files carry no vertical CRS,
 * unit or description), so besides explicit hints the decision rests on the data's shape: one band
 * of real numbers with values in the range of heights on Earth.
 */
public final class DemDetector {

  /** Lowest and highest plausible heights in metres (Challenger Deep, Everest, with margin). */
  static final double MIN_HEIGHT = -12_000;

  static final double MAX_HEIGHT = 9_000;

  private static final Pattern HINT =
      Pattern.compile(
          "(^|[^a-z])(dem|dtm|dsm|elev|elevation|height|heights|altitude|bathymetry|topo|srtm|lidar)([^a-z]|$)");

  private static final Set<String> LENGTH_UNITS =
      Set.of("m", "metre", "metres", "meter", "meters", "ft", "foot", "feet", "us survey foot");

  private DemDetector() {}

  /**
   * @param elevation true for a DEM
   * @param reason short human-readable explanation, e.g. "single-band Float32, ~788 to 1501"
   */
  public record Detection(boolean elevation, String reason) {}

  /**
   * @param info {@code gdalinfo -json} output, ideally with {@code -approx_stats}
   * @param fileName the uploaded file's name, used only as a hint (may be null)
   */
  public static Detection detect(JsonNode info, String fileName) {
    JsonNode bands = info.path("bands");
    if (bands.size() != 1) {
      return new Detection(false, bands.size() + " bands");
    }
    JsonNode band = bands.get(0);
    String type = band.path("type").asString("");
    if (band.has("colorTable") || "Palette".equals(band.path("colorInterpretation").asString(""))) {
      return new Detection(false, "paletted image");
    }
    if (type.equals("Byte") || type.equals("Int8")) {
      return new Detection(false, "single-band " + type + " image");
    }

    String strong = strongHint(info, band);
    if (strong != null) {
      return new Detection(true, strong);
    }

    Double min = number(band, "minimum");
    Double max = number(band, "maximum");
    boolean hasStats = min != null && max != null;
    // Approximate statistics (from overviews), so the range is marked as such.
    String range = hasStats ? ", ~%.0f to %.0f".formatted(min, max) : ", no statistics";
    boolean plausible = hasStats && min >= MIN_HEIGHT && max <= MAX_HEIGHT && max >= min;
    // A name or description saying "DEM" decides it, unless the values cannot be heights.
    String weak = weakHint(band, fileName);
    if (weak != null && (plausible || !hasStats)) {
      return new Detection(true, weak + range);
    }
    boolean unitInterval = plausible && min >= -1 && max <= 1;
    boolean real = type.startsWith("Float") || type.startsWith("CFloat");
    if (real && plausible && !unitInterval) {
      return new Detection(true, "single-band " + type + range);
    }
    if (type.equals("Int16") && plausible) {
      return new Detection(true, "single-band Int16" + range);
    }
    String why =
        unitInterval
            ? " with values in -1..1 (an index such as NDVI, not heights)"
            : plausible ? " without elevation hints" : " outside the range of heights";
    return new Detection(false, "single-band " + type + range + why);
  }

  /** A vertical CRS or a length unit on the band: elevation whatever the values. */
  private static String strongHint(JsonNode info, JsonNode band) {
    String wkt = info.path("coordinateSystem").path("wkt").asString("");
    int vert = wkt.indexOf("VERTCRS[\"");
    if (vert >= 0) {
      int start = vert + "VERTCRS[\"".length();
      int end = wkt.indexOf('"', start);
      return "vertical CRS " + (end > start ? wkt.substring(start, end) : "present");
    }
    String unit = band.path("unit").asString("").trim().toLowerCase(Locale.ROOT);
    if (LENGTH_UNITS.contains(unit)) {
      return "band unit '" + unit + "'";
    }
    return null;
  }

  /** A DEM word in the band description or the file name. */
  private static String weakHint(JsonNode band, String fileName) {
    String description = band.path("description").asString("").toLowerCase(Locale.ROOT);
    if (HINT.matcher(description).find()) {
      return "band description '" + band.path("description").asString("") + "'";
    }
    String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT).replace('_', ' ');
    if (HINT.matcher(name).find()) {
      return "file name '" + fileName + "'";
    }
    return null;
  }

  private static Double number(JsonNode band, String field) {
    JsonNode n = band.path(field);
    return n.isNumber() ? n.asDouble() : null;
  }
}
