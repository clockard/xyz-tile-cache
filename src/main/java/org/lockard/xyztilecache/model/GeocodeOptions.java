package org.lockard.xyztilecache.model;

/**
 * Optional {@code geocode} block of a preload request: also make the preloaded area searchable
 * through {@code /nominatim/*}. {@code VECTOR_TILES} harvests names from {@code layerId}'s tiles
 * once the preload has fetched them; {@code PBF_URL} builds from an OSM extract right away.
 */
public class GeocodeOptions {

  private String source = "VECTOR_TILES";
  private String layerId;
  private String pbfUrl;
  private Integer vectorMaxZoom;

  public String getSource() {
    return source;
  }

  public void setSource(String source) {
    this.source = source;
  }

  public String getLayerId() {
    return layerId;
  }

  public void setLayerId(String layerId) {
    this.layerId = layerId;
  }

  public String getPbfUrl() {
    return pbfUrl;
  }

  public void setPbfUrl(String pbfUrl) {
    this.pbfUrl = pbfUrl;
  }

  public Integer getVectorMaxZoom() {
    return vectorMaxZoom;
  }

  public void setVectorMaxZoom(Integer vectorMaxZoom) {
    this.vectorMaxZoom = vectorMaxZoom;
  }
}
