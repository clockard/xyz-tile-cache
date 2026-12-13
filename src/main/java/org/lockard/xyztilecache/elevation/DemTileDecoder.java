package org.lockard.xyztilecache.elevation;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;
import javax.imageio.ImageIO;

/**
 * Turns terrain-RGB tile bytes (PNG or WebP) into a {@link DemGrid}. JPEG is refused: lossy
 * compression scrambles the low-order channels, which turns into metres of noise.
 */
public final class DemTileDecoder {

  private DemTileDecoder() {}

  public static DemGrid decode(byte[] data, DemEncoding encoding) throws IOException {
    byte[] bytes = isGzip(data) ? gunzip(data) : data;
    if (isJpeg(bytes)) {
      throw new IOException("JPEG tiles cannot carry elevation; use a PNG or WebP DEM source.");
    }
    BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
    if (image == null) {
      throw new IOException("Unreadable DEM tile (not a PNG or WebP image).");
    }
    int w = image.getWidth();
    int h = image.getHeight();
    if (w != h) {
      throw new IOException("DEM tile is not square: " + w + "x" + h);
    }
    int[] argb = image.getRGB(0, 0, w, h, null, 0, w);
    float[] heights = new float[argb.length];
    for (int i = 0; i < argb.length; i++) {
      heights[i] = encoding.decode(argb[i]);
    }
    return new DemGrid(w, heights);
  }

  /** Encodes a grid back into a lossless PNG tile. */
  public static byte[] encodePng(DemGrid grid, DemEncoding encoding) throws IOException {
    int n = grid.size();
    BufferedImage image = new BufferedImage(n, n, BufferedImage.TYPE_INT_RGB);
    int[] argb = new int[n * n];
    float[] heights = grid.heights();
    for (int i = 0; i < argb.length; i++) {
      argb[i] = encoding.encode(heights[i]);
    }
    image.setRGB(0, 0, n, n, argb, 0, n);
    var out = new java.io.ByteArrayOutputStream();
    if (!ImageIO.write(image, "png", out)) {
      throw new IOException("No PNG writer available.");
    }
    return out.toByteArray();
  }

  private static boolean isGzip(byte[] data) {
    return data.length >= 2 && (data[0] & 0xff) == 0x1f && (data[1] & 0xff) == 0x8b;
  }

  private static boolean isJpeg(byte[] data) {
    return data.length >= 3
        && (data[0] & 0xff) == 0xff
        && (data[1] & 0xff) == 0xd8
        && (data[2] & 0xff) == 0xff;
  }

  private static byte[] gunzip(byte[] data) throws IOException {
    try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
      return in.readNBytes(64 * 1024 * 1024);
    }
  }
}
