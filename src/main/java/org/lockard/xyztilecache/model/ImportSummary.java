package org.lockard.xyztilecache.model;

import java.util.List;

public record ImportSummary(
    List<String> layersAdded,
    List<String> layersSkipped,
    long tilesWritten,
    long pmtilesImported,
    List<String> geocoderAreasImported) {

  public ImportSummary(
      List<String> layersAdded,
      List<String> layersSkipped,
      long tilesWritten,
      long pmtilesImported) {
    this(layersAdded, layersSkipped, tilesWritten, pmtilesImported, List.of());
  }

  public ImportSummary(List<String> layersAdded, List<String> layersSkipped, long tilesWritten) {
    this(layersAdded, layersSkipped, tilesWritten, 0L);
  }
}
