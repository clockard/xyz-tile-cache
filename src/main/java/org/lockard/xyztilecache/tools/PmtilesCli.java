package org.lockard.xyztilecache.tools;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.lockard.xyztilecache.model.BoundingBox;

/** Command lines for the {@code pmtiles} CLI, with their arguments validated. */
public final class PmtilesCli {

  private PmtilesCli() {}

  /**
   * {@code pmtiles extract} of {@code bbox} (zooms {@code minZoom}..{@code maxZoom}) from {@code
   * source} (a local archive or an http(s) URL) into {@code output}.
   *
   * @param command the CLI ({@code xyz.pmtilesCommand})
   */
  public static ProcessBuilder extract(
      String command, String source, Path output, BoundingBox bbox, int minZoom, int maxZoom) {
    requireValidBoundingBox(bbox);
    requireValidMaxZoom(maxZoom);
    if (minZoom < 0 || minZoom > maxZoom) {
      throw new IllegalArgumentException("minZoom out of supported range");
    }
    List<String> cmd = new ArrayList<>();
    cmd.add(command);
    cmd.add("extract");
    cmd.add(source);
    cmd.add(safePathArg(output.toAbsolutePath().normalize()));
    cmd.add(
        "--bbox="
            + String.format(
                Locale.US,
                "%f,%f,%f,%f",
                bbox.getWest(),
                bbox.getSouth(),
                bbox.getEast(),
                bbox.getNorth()));
    if (minZoom > 0) cmd.add("--minzoom=" + minZoom);
    cmd.add("--maxzoom=" + maxZoom);
    return new ProcessBuilder(cmd).redirectErrorStream(true);
  }

  /** A path safe to hand to the CLI: no shell metacharacters, no spaces. */
  public static String safePathArg(Path path) {
    String s = path.toString();
    if (!s.matches("[a-zA-Z0-9/._-]+")) {
      throw new IllegalArgumentException("Path contains unsafe characters: " + s);
    }
    return s;
  }

  public static BoundingBox requireValidBoundingBox(BoundingBox bbox) {
    if (bbox == null) {
      throw new IllegalArgumentException("boundingBox is required");
    }
    double west = bbox.getWest();
    double south = bbox.getSouth();
    double east = bbox.getEast();
    double north = bbox.getNorth();
    if (!Double.isFinite(west)
        || !Double.isFinite(south)
        || !Double.isFinite(east)
        || !Double.isFinite(north)) {
      throw new IllegalArgumentException("boundingBox contains non-finite values");
    }
    if (west < -180 || east > 180 || south < -90 || north > 90 || west >= east || south >= north) {
      throw new IllegalArgumentException("boundingBox is out of range");
    }
    return bbox;
  }

  public static int requireValidMaxZoom(int maxZoom) {
    if (maxZoom < 0 || maxZoom > 22) {
      throw new IllegalArgumentException("maxZoom out of supported range");
    }
    return maxZoom;
  }
}
