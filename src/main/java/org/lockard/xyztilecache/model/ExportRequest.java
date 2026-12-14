package org.lockard.xyztilecache.model;

import java.util.List;

public class ExportRequest {

  private List<String> layers;
  private BoundingBox boundingBox;
  private Integer minZoom;
  private Integer maxZoom;

  /** {@code zip} (default), {@code mbtiles} or {@code pmtiles}. */
  private String format;

  /**
   * Geocoder areas to include (zip only). Null: every built, readable area inside the bounding box
   * (all of them without one); empty: none.
   */
  private List<String> geocoderAreas;

  public List<String> getGeocoderAreas() {
    return geocoderAreas;
  }

  public void setGeocoderAreas(List<String> geocoderAreas) {
    this.geocoderAreas = geocoderAreas;
  }

  public String getFormat() {
    return format;
  }

  public void setFormat(String format) {
    this.format = format;
  }

  public List<String> getLayers() {
    return layers;
  }

  public void setLayers(List<String> layers) {
    this.layers = layers;
  }

  public BoundingBox getBoundingBox() {
    return boundingBox;
  }

  public void setBoundingBox(BoundingBox boundingBox) {
    this.boundingBox = boundingBox;
  }

  public Integer getMinZoom() {
    return minZoom;
  }

  public void setMinZoom(Integer minZoom) {
    this.minZoom = minZoom;
  }

  public Integer getMaxZoom() {
    return maxZoom;
  }

  public void setMaxZoom(Integer maxZoom) {
    this.maxZoom = maxZoom;
  }
}
