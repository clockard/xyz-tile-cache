package org.lockard.xyztilecache.geotiff;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.lockard.xyztilecache.elevation.DemEncoding;
import org.lockard.xyztilecache.elevation.DemGrid;
import org.lockard.xyztilecache.elevation.DemTileDecoder;

/**
 * Cuts a raw Float32 raster that is already aligned to the Web Mercator tile grid (as {@code
 * gdalwarp -of ENVI} writes it) into terrain-RGB PNG tiles. The raster is streamed one row of tiles
 * at a time, so memory stays at {@code width * tileSize} floats however large the input is.
 */
public final class DemRasterCutter {

  /** Value gdalwarp is told to write where the source has no data. */
  public static final float NODATA = -32768f;

  private DemRasterCutter() {}

  /** What one level produced. */
  public record LevelResult(long tiles, long bytes) {}

  /**
   * Writes the tiles of one zoom level.
   *
   * @param raster raw band-sequential Float32 file; band 1 is read
   * @param width raster width in pixels, a multiple of {@code tileSize}
   * @param height raster height in pixels, a multiple of {@code tileSize}
   * @param order byte order of the raster
   * @param z zoom level
   * @param tileX0 tile column of the raster's left edge
   * @param tileY0 tile row of the raster's top edge (XYZ)
   * @param outputDir layer directory; tiles go to {@code z/x/y.png} under it
   */
  public static LevelResult cut(
      Path raster,
      int width,
      int height,
      ByteOrder order,
      int tileSize,
      int z,
      int tileX0,
      int tileY0,
      Path outputDir,
      DemEncoding encoding)
      throws IOException {
    if (width % tileSize != 0 || height % tileSize != 0) {
      throw new IOException(
          "Raster %dx%d is not a whole number of %d px tiles.".formatted(width, height, tileSize));
    }
    long expected = (long) width * height * Float.BYTES;
    if (Files.size(raster) < expected) {
      throw new IOException("Raster file is shorter than %d bytes.".formatted(expected));
    }
    int cols = width / tileSize;
    int rows = height / tileSize;
    long tiles = 0;
    long bytes = 0;
    ByteBuffer band = ByteBuffer.allocate(width * tileSize * Float.BYTES).order(order);
    try (FileChannel ch = FileChannel.open(raster, StandardOpenOption.READ)) {
      for (int row = 0; row < rows; row++) {
        band.clear();
        long pos = (long) row * tileSize * width * Float.BYTES;
        while (band.hasRemaining()) {
          int n = ch.read(band, pos + band.position());
          if (n < 0) {
            throw new IOException("Unexpected end of raster.");
          }
        }
        band.flip();
        var floats = band.asFloatBuffer();
        for (int col = 0; col < cols; col++) {
          float[] h = new float[tileSize * tileSize];
          boolean any = false;
          for (int r = 0; r < tileSize; r++) {
            int base = r * width + col * tileSize;
            for (int c = 0; c < tileSize; c++) {
              float v = floats.get(base + c);
              if (v == NODATA || Float.isNaN(v) || Float.isInfinite(v)) {
                v = Float.NaN;
              } else {
                any = true;
              }
              h[r * tileSize + c] = v;
            }
          }
          if (!any) {
            continue;
          }
          byte[] png = DemTileDecoder.encodePng(new DemGrid(tileSize, h), encoding);
          Path file =
              outputDir
                  .resolve(Integer.toString(z))
                  .resolve(Integer.toString(tileX0 + col))
                  .resolve((tileY0 + row) + ".png");
          Files.createDirectories(file.getParent());
          Files.write(file, png);
          tiles++;
          bytes += png.length;
        }
      }
    }
    return new LevelResult(tiles, bytes);
  }

  /** Byte order from an ENVI header ({@code byte order = 0} little, {@code 1} big endian). */
  public static ByteOrder enviByteOrder(Path header) throws IOException {
    for (String line : Files.readAllLines(header)) {
      String l = line.trim().toLowerCase(java.util.Locale.ROOT);
      if (l.startsWith("byte order")) {
        return l.endsWith("1") ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN;
      }
    }
    return ByteOrder.nativeOrder();
  }
}
