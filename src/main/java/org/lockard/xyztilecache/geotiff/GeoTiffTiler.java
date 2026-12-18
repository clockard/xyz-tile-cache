package org.lockard.xyztilecache.geotiff;

import java.io.IOException;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalInt;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.elevation.DemEncoding;
import org.lockard.xyztilecache.tools.ExternalTool;
import org.lockard.xyztilecache.tools.FileOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Runs {@code gdal2tiles.py} to convert a GeoTIFF into an XYZ tile pyramid. */
@Component
public class GeoTiffTiler {

  private static final Logger LOGGER = LoggerFactory.getLogger(GeoTiffTiler.class);

  private final String tileCommand;
  private final String infoCommand;
  private final String translateCommand;
  private final String warpCommand;
  private final XyzConfiguration configuration;

  /** DEM tile edge in pixels. */
  static final int DEM_TILE_SIZE = 256;

  /** Highest zoom an uploaded DEM is tiled to, whatever its native resolution. */
  static final int MAX_DEM_ZOOM = 20;

  /** Largest single warped level (raw Float32) an upload may need. */
  static final long MAX_DEM_LEVEL_BYTES = 8L * 1024 * 1024 * 1024;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Autowired
  public GeoTiffTiler(XyzConfiguration configuration) {
    this(configuration, "gdal2tiles.py", "gdalinfo", "gdal_translate", "gdalwarp");
  }

  public GeoTiffTiler(
      XyzConfiguration configuration,
      String tileCommand,
      String infoCommand,
      String translateCommand) {
    this(configuration, tileCommand, infoCommand, translateCommand, "gdalwarp");
  }

  public GeoTiffTiler(
      XyzConfiguration configuration,
      String tileCommand,
      String infoCommand,
      String translateCommand,
      String warpCommand) {
    this.configuration = configuration;
    this.tileCommand = tileCommand;
    this.infoCommand = infoCommand;
    this.translateCommand = translateCommand;
    this.warpCommand = warpCommand;
  }

  /** Tiling result: highest zoom level produced and total bytes written under outputDir. */
  /**
   * @param sourceResolution for an elevation upload, the source's ground resolution in metres per
   *     pixel (at its centre latitude); null for imagery
   */
  public record Result(int maxZoom, long totalBytes, long tileCount, Double sourceResolution) {
    public Result(int maxZoom, long totalBytes, long tileCount) {
      this(maxZoom, totalBytes, tileCount, null);
    }

    Result withSourceResolution(double metres) {
      return new Result(maxZoom, totalBytes, tileCount, metres);
    }
  }

  /**
   * Tiles the GeoTIFF at {@code input} into {@code outputDir} as XYZ tiles. The output directory
   * must not already contain z-level subdirs; gdal2tiles is invoked with {@code --xyz} so the
   * y-axis matches XYZ convention. If any band is not 8-bit, the input is first auto-scaled to a
   * Byte VRT via {@code gdal_translate -of VRT -ot Byte -scale} since gdal2tiles only accepts 8-bit
   * input.
   */
  public Result tile(Path input, Path outputDir) throws IOException, InterruptedException {
    Path safeInput = input.toAbsolutePath().normalize();
    Path safeOutput = validateTrustedOutputPath(outputDir);
    Files.createDirectories(safeOutput);
    Path tileInput = safeInput;
    Path vrt = null;
    try {
      if (!isAllByte(safeInput)) {
        LOGGER.info("Input {} is not 8-bit; auto-scaling to Byte VRT for gdal2tiles.", safeInput);
        vrt = Files.createTempFile(workDir(), "upload-", ".vrt");
        translateToByteVrt(safeInput, vrt);
        tileInput = vrt.toAbsolutePath().normalize();
      }
      runGdal2Tiles(tileInput, safeOutput);
    } finally {
      if (vrt != null) {
        try {
          Files.deleteIfExists(vrt);
        } catch (IOException e) {
          LOGGER.warn("Failed to delete temp VRT {}.", vrt, e);
        }
      }
    }
    return summarize(safeOutput);
  }

  /**
   * Tiles a DEM GeoTIFF (band 1, heights in metres) into terrain-RGB PNG tiles under {@code
   * outputDir}, keeping real heights instead of the greyscale rescale {@link #tile} applies.
   *
   * <p>gdalwarp reprojects to EPSG:3857 once per zoom level, onto the exact pixel grid of the
   * level's tiles, as a raw Float32 ENVI file that {@link DemRasterCutter} slices into tiles. The
   * max zoom is the first whose pixels are no larger than the source's (capped at {@value
   * #MAX_DEM_ZOOM}); the max level is resampled bilinearly, coarser levels by averaging. Pixels the
   * source has no data for decode to null; tiles with no data at all are not written.
   */
  public Result tileElevation(Path input, Path outputDir, DemEncoding encoding)
      throws IOException, InterruptedException {
    Path safeInput = input.toAbsolutePath().normalize();
    Path safeOutput = validateTrustedOutputPath(outputDir);
    Files.createDirectories(safeOutput);
    Path work = Files.createTempDirectory(workDir(), "dem-");
    double groundResolution;
    try {
      Path vrt = work.resolve("mercator.vrt");
      ExternalTool.runOrThrow(
          List.of(
              warpCommand,
              "-t_srs",
              "EPSG:3857",
              "-of",
              "VRT",
              "-overwrite",
              safeInput.toString(),
              vrt.toString()),
          "gdalwarp");
      MercatorExtent extent = readExtent(vrt);
      int maxZoom = demMaxZoom(extent.resolution());
      groundResolution = extent.groundResolution();
      LOGGER.info(
          "Tiling DEM {} ({} m/px in EPSG:3857) to zoom 0-{}.",
          safeInput.getFileName(),
          extent.resolution(),
          maxZoom);
      for (int z = maxZoom; z >= 0; z--) {
        warpLevel(safeInput, work, extent, z, z == maxZoom, safeOutput, encoding);
      }
    } finally {
      FileOps.deleteTreeQuietly(work);
    }
    return summarize(safeOutput).withSourceResolution(groundResolution);
  }

  /**
   * Whether {@code input} is elevation data (tile with {@link #tileElevation}) or imagery (tile
   * with {@link #tile}), from its {@code gdalinfo -json -approx_stats} description; see {@link
   * DemDetector}. {@code fileName} is the name it was uploaded under, used as a hint.
   */
  public DemDetector.Detection detect(Path input, String fileName)
      throws IOException, InterruptedException {
    List<String> out =
        capture(
            List.of(
                infoCommand,
                "-json",
                "-approx_stats",
                input.toAbsolutePath().normalize().toString()),
            "gdalinfo");
    try {
      return DemDetector.detect(JSON.readTree(String.join("\n", out)), fileName);
    } catch (JacksonException e) {
      throw new IOException("Unreadable gdalinfo -json output.", e);
    }
  }

  /** Bounds (metres) and pixel size of the input once reprojected to EPSG:3857. */
  record MercatorExtent(double minX, double minY, double maxX, double maxY, double resolution) {

    /**
     * The pixel size on the ground at the extent's centre: Web Mercator stretches distances by
     * 1/cos(latitude), so a 1 m lidar pixel at 47N is ~1.46 m in EPSG:3857 metres.
     */
    double groundResolution() {
      double centreY = (minY + maxY) / 2;
      double lat = Math.atan(Math.sinh(centreY / 6378137.0));
      return resolution * Math.cos(lat);
    }
  }

  MercatorExtent readExtent(Path vrt) throws IOException, InterruptedException {
    List<String> out =
        capture(List.of(infoCommand, "-json", vrt.toAbsolutePath().toString()), "gdalinfo");
    JsonNode info;
    try {
      info = JSON.readTree(String.join("\n", out));
    } catch (JacksonException e) {
      throw new IOException("Unreadable gdalinfo -json output.", e);
    }
    JsonNode gt = info.path("geoTransform");
    JsonNode size = info.path("size");
    if (gt.size() != 6 || size.size() != 2) {
      throw new IOException("gdalinfo -json gave no geoTransform/size.");
    }
    double minX = gt.get(0).asDouble();
    double maxY = gt.get(3).asDouble();
    double maxX = minX + gt.get(1).asDouble() * size.get(0).asInt();
    double minY = maxY + gt.get(5).asDouble() * size.get(1).asInt();
    double res = Math.abs(gt.get(1).asDouble());
    if (!(res > 0) || !(maxX > minX) || !(maxY > minY)) {
      throw new IOException("DEM has an empty or invalid extent.");
    }
    return new MercatorExtent(minX, minY, maxX, maxY, res);
  }

  /** First zoom whose pixel size is no larger than {@code resolution} metres. */
  static int demMaxZoom(double resolution) {
    double worldPerPixel = 2 * XyzUtil.ORIGIN_SHIFT / DEM_TILE_SIZE;
    int z = (int) Math.ceil(Math.log(worldPerPixel / resolution) / Math.log(2) - 1e-9);
    return Math.clamp(z, 0, MAX_DEM_ZOOM);
  }

  private void warpLevel(
      Path input,
      Path work,
      MercatorExtent e,
      int z,
      boolean finest,
      Path outputDir,
      DemEncoding encoding)
      throws IOException, InterruptedException {
    double os = XyzUtil.ORIGIN_SHIFT;
    int n = 1 << z;
    double span = 2 * os / n;
    int tx0 = Math.clamp((long) Math.floor((e.minX() + os) / span), 0, n - 1);
    int tx1 = Math.clamp((long) Math.ceil((e.maxX() + os) / span) - 1, tx0, n - 1);
    int ty0 = Math.clamp((long) Math.floor((os - e.maxY()) / span), 0, n - 1);
    int ty1 = Math.clamp((long) Math.ceil((os - e.minY()) / span) - 1, ty0, n - 1);
    int width = (tx1 - tx0 + 1) * DEM_TILE_SIZE;
    int height = (ty1 - ty0 + 1) * DEM_TILE_SIZE;
    if ((long) width * height * Float.BYTES > MAX_DEM_LEVEL_BYTES) {
      throw new IOException(
          "DEM is too large to tile at zoom %d (%dx%d px); clip or downsample it first."
              .formatted(z, width, height));
    }
    Path raster = work.resolve("z" + z + ".bil");
    ExternalTool.runOrThrow(
        List.of(
            warpCommand,
            "-t_srs",
            "EPSG:3857",
            "-te",
            Double.toString(-os + tx0 * span),
            Double.toString(os - (ty1 + 1) * span),
            Double.toString(-os + (tx1 + 1) * span),
            Double.toString(os - ty0 * span),
            "-ts",
            Integer.toString(width),
            Integer.toString(height),
            "-r",
            finest ? "bilinear" : "average",
            "-ot",
            "Float32",
            "-dstnodata",
            Float.toString(DemRasterCutter.NODATA),
            "-of",
            "ENVI",
            "-co",
            "SUFFIX=ADD",
            "-overwrite",
            input.toString(),
            raster.toString()),
        "gdalwarp");
    Path header = raster.resolveSibling(raster.getFileName() + ".hdr");
    var order =
        Files.exists(header) ? DemRasterCutter.enviByteOrder(header) : ByteOrder.nativeOrder();
    DemRasterCutter.cut(
        raster, width, height, order, DEM_TILE_SIZE, z, tx0, ty0, outputDir, encoding);
    Files.deleteIfExists(raster);
    Files.deleteIfExists(header);
  }

  /** Stdout of a GDAL command (stderr dropped), without writing .aux.xml sidecars. */
  private static List<String> capture(List<String> cmd, String label)
      throws IOException, InterruptedException {
    ProcessBuilder pb = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD);
    // No .aux.xml sidecars (gdalinfo -approx_stats would otherwise write one next to the input).
    pb.environment().put("GDAL_PAM_ENABLED", "NO");
    ExternalTool.Result result = ExternalTool.run(pb, label, p -> {}, Integer.MAX_VALUE);
    if (!result.ok()) {
      throw new IOException("%s exited %d.".formatted(label, result.exit()));
    }
    return result.output();
  }

  private boolean isAllByte(Path input) throws IOException, InterruptedException {
    List<String> lines =
        ExternalTool.runOrThrow(
                List.of(infoCommand, input.toAbsolutePath().normalize().toString()), "gdalinfo")
            .output();
    boolean sawBand = false;
    for (String line : lines) {
      if (line.startsWith("Band ")) {
        sawBand = true;
        if (!line.contains("Type=Byte")) {
          return false;
        }
      }
    }
    return sawBand;
  }

  private void translateToByteVrt(Path input, Path vrt) throws IOException, InterruptedException {
    List<String> cmd =
        List.of(
            translateCommand,
            "-of",
            "VRT",
            "-ot",
            "Byte",
            "-scale",
            input.toAbsolutePath().normalize().toString(),
            vrt.toAbsolutePath().normalize().toString());
    LOGGER.info("Running {}.", String.join(" ", cmd));
    ExternalTool.runOrThrow(cmd, "gdal_translate");
  }

  private void runGdal2Tiles(Path input, Path outputDir) throws IOException, InterruptedException {
    Path safeOutput = validateTrustedOutputPath(outputDir);
    List<String> cmd =
        List.of(
            tileCommand,
            "--xyz",
            "-w",
            "none",
            "--zoom=0-",
            "--processes=" + Math.max(1, Runtime.getRuntime().availableProcessors() - 1),
            input.toAbsolutePath().normalize().toString(),
            safeOutput.toString());
    LOGGER.info("Running {}.", String.join(" ", cmd));
    ExternalTool.runOrThrow(cmd, "gdal2tiles.py");
  }

  /**
   * Where intermediate files go: under the base directory, as large as the output and on the same
   * disk (the system temp directory is often a small tmpfs).
   */
  private Path workDir() throws IOException {
    return Files.createDirectories(Path.of(configuration.getBaseTileDirectory(), ".uploads"));
  }

  private Path validateTrustedOutputPath(Path outputDir) {
    Path safeOutput = outputDir.toAbsolutePath().normalize();
    Path baseDir = Path.of(configuration.getBaseTileDirectory()).toAbsolutePath().normalize();
    if (!safeOutput.startsWith(baseDir)) {
      throw new IllegalArgumentException(
          "Output path is outside configured base directory: " + safeOutput);
    }
    return safeOutput;
  }

  public static Result summarize(Path outputDir) throws IOException {
    OptionalInt maxZoom;
    try (var entries = Files.list(outputDir)) {
      maxZoom =
          entries
              .filter(Files::isDirectory)
              .map(p -> p.getFileName().toString())
              .filter(name -> name.chars().allMatch(Character::isDigit))
              .mapToInt(Integer::parseInt)
              .max();
    }
    if (maxZoom.isEmpty()) {
      throw new IOException("gdal2tiles produced no zoom-level directories under " + outputDir);
    }

    long totalBytes = 0;
    long tileCount = 0;
    try (var paths = Files.walk(outputDir)) {
      var files = paths.filter(Files::isRegularFile).sorted(Comparator.naturalOrder()).toList();
      for (Path f : files) {
        totalBytes += Files.size(f);
        if (f.getFileName().toString().endsWith(".png")) {
          tileCount++;
        }
      }
    }
    return new Result(maxZoom.getAsInt(), totalBytes, tileCount);
  }
}
