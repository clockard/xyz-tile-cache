package org.lockard.xyztilecache.config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerPolicy;
import org.lockard.xyztilecache.model.LocalLayer;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.model.ResolutionRange;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileSourceInfo;
import org.lockard.xyztilecache.model.WmsLayer;
import org.lockard.xyztilecache.model.WmtsKvpLayer;
import org.lockard.xyztilecache.model.WmtsRestLayer;
import org.lockard.xyztilecache.model.XyzLayer;

/**
 * Flat mutable POJO for binding {@code xyz.layers[*]} from {@code application.yml}.
 *
 * <p>Spring Boot's property binder can't dispatch into a sealed Layer hierarchy directly, so we
 * bind YAML into this DTO and convert to the polymorphic {@link Layer} model via {@link #toLayer()}
 * at startup.
 */
public class LayerProperties {

  private Layer.SourceType sourceType = Layer.SourceType.XYZ;
  private String id;
  private String name;
  private String urlTemplate;
  private String attribution;
  private int maxZoom = 22;
  private int initZoom = 0;
  private int tileExpirationMinutes = 0;
  private List<String> allowedUsers = new ArrayList<>();
  private List<String> allowedGroups = new ArrayList<>();
  private Map<String, String> headers = new HashMap<>();
  private String timeFormat = "yyyy-MM-dd'T'HH:mm:ss'Z'";

  // XYZ TileJSON metadata (optional; vector .pbf and raster-dem sources)
  private Integer minZoom;
  private Integer tileSize;
  private String encoding;

  /** Elevation layers: resolution range (metres) of the data behind the tiles. */
  private ResolutionRange sourceResolution;

  private String scheme;

  /** Full TileJSON metadata as written in layers.json / exported layer.json (wins over above). */
  private TileSourceInfo sourceInfo;

  // STYLE specifics (tileSize above is shared; urlTemplate is the style URL)
  private List<String> excludedSources = new ArrayList<>();
  private List<String> excludedLayers = new ArrayList<>();
  private java.util.Map<String, String> styles;
  private String format;
  private int scale = 1;

  // WMTS KVP specifics
  private String wmtsLayerName;
  private String wmtsTileMatrixSet = "EPSG:3857";
  private String wmtsStyle = "default";
  private String wmtsFormat = "image/png";
  private boolean wmtsTime = false;

  // WMS specifics
  private String wmsLayers;
  private String wmsStyles = "";
  private String wmsFormat = "image/png";
  private String wmsVersion = "1.3.0";
  private boolean wmsTransparent = true;
  private int wmsTileSize = 256;
  private boolean wmsTime = false;
  private Map<String, String> wmsExtraParams = new HashMap<>();

  /** Upstream and disk policy (XYZ, WMTS, WMS and STYLE layers). */
  private LayerPolicy policy;

  public Layer toLayer() {
    return switch (sourceType) {
      case XYZ ->
          new XyzLayer(
              id,
              name,
              urlTemplate,
              attribution,
              maxZoom,
              initZoom,
              tileExpirationMinutes,
              allowedUsers,
              allowedGroups,
              headers,
              timeFormat,
              sourceInfo != null
                  ? sourceInfo
                  : TileSourceInfo.orNull(
                      minZoom, tileSize, encoding, scheme, null, null, null, sourceResolution),
              policy);
      case WMTS_REST ->
          new WmtsRestLayer(
              id,
              name,
              urlTemplate,
              attribution,
              maxZoom,
              initZoom,
              tileExpirationMinutes,
              allowedUsers,
              allowedGroups,
              headers,
              timeFormat,
              policy);
      case WMTS_KVP ->
          new WmtsKvpLayer(
              id,
              name,
              urlTemplate,
              attribution,
              maxZoom,
              initZoom,
              tileExpirationMinutes,
              allowedUsers,
              allowedGroups,
              headers,
              wmtsLayerName,
              wmtsTileMatrixSet,
              wmtsStyle,
              wmtsFormat,
              wmtsTime,
              timeFormat,
              policy);
      case WMS ->
          new WmsLayer(
              id,
              name,
              urlTemplate,
              attribution,
              maxZoom,
              initZoom,
              tileExpirationMinutes,
              allowedUsers,
              allowedGroups,
              headers,
              wmsLayers,
              wmsStyles,
              wmsFormat,
              wmsVersion,
              wmsTransparent,
              wmsTileSize,
              wmsTime,
              wmsExtraParams,
              timeFormat,
              policy);
      case LOCAL ->
          new LocalLayer(
              id,
              name,
              attribution,
              maxZoom,
              initZoom,
              tileExpirationMinutes,
              allowedUsers,
              allowedGroups,
              encoding,
              sourceResolution);
      case PMTILES ->
          new PmtilesLayer(
              id,
              name,
              urlTemplate,
              attribution,
              maxZoom,
              initZoom,
              tileExpirationMinutes,
              allowedUsers,
              allowedGroups,
              encoding,
              sourceResolution);
      case STYLE ->
          new StyleLayer(
              id,
              name,
              urlTemplate,
              format,
              tileSize == null ? 0 : tileSize,
              scale,
              attribution,
              maxZoom,
              initZoom,
              tileExpirationMinutes,
              allowedUsers,
              allowedGroups,
              excludedSources,
              excludedLayers,
              styles,
              policy);
    };
  }

  public Layer.SourceType getSourceType() {
    return sourceType;
  }

  public void setSourceType(Layer.SourceType sourceType) {
    this.sourceType = sourceType;
  }

  public String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public String getUrlTemplate() {
    return urlTemplate;
  }

  public void setUrlTemplate(String urlTemplate) {
    this.urlTemplate = urlTemplate;
  }

  public String getAttribution() {
    return attribution;
  }

  public void setAttribution(String attribution) {
    this.attribution = attribution;
  }

  public int getMaxZoom() {
    return maxZoom;
  }

  public void setMaxZoom(int maxZoom) {
    this.maxZoom = maxZoom;
  }

  public int getInitZoom() {
    return initZoom;
  }

  public void setInitZoom(int initZoom) {
    this.initZoom = initZoom;
  }

  public int getTileExpirationMinutes() {
    return tileExpirationMinutes;
  }

  public void setTileExpirationMinutes(int tileExpirationMinutes) {
    this.tileExpirationMinutes = tileExpirationMinutes;
  }

  public List<String> getAllowedUsers() {
    return allowedUsers;
  }

  public void setAllowedUsers(List<String> allowedUsers) {
    this.allowedUsers = allowedUsers == null ? new ArrayList<>() : allowedUsers;
  }

  public List<String> getAllowedGroups() {
    return allowedGroups;
  }

  public void setAllowedGroups(List<String> allowedGroups) {
    this.allowedGroups = allowedGroups == null ? new ArrayList<>() : allowedGroups;
  }

  public Map<String, String> getHeaders() {
    return headers;
  }

  public void setHeaders(Map<String, String> headers) {
    this.headers = headers == null ? new HashMap<>() : headers;
  }

  public String getTimeFormat() {
    return timeFormat;
  }

  public void setTimeFormat(String timeFormat) {
    this.timeFormat = timeFormat;
  }

  public String getWmtsLayerName() {
    return wmtsLayerName;
  }

  public void setWmtsLayerName(String wmtsLayerName) {
    this.wmtsLayerName = wmtsLayerName;
  }

  public String getWmtsTileMatrixSet() {
    return wmtsTileMatrixSet;
  }

  public void setWmtsTileMatrixSet(String wmtsTileMatrixSet) {
    this.wmtsTileMatrixSet = wmtsTileMatrixSet;
  }

  public String getWmtsStyle() {
    return wmtsStyle;
  }

  public void setWmtsStyle(String wmtsStyle) {
    this.wmtsStyle = wmtsStyle;
  }

  public String getWmtsFormat() {
    return wmtsFormat;
  }

  public void setWmtsFormat(String wmtsFormat) {
    this.wmtsFormat = wmtsFormat;
  }

  public boolean isWmtsTime() {
    return wmtsTime;
  }

  public void setWmtsTime(boolean wmtsTime) {
    this.wmtsTime = wmtsTime;
  }

  public String getWmsLayers() {
    return wmsLayers;
  }

  public void setWmsLayers(String wmsLayers) {
    this.wmsLayers = wmsLayers;
  }

  public String getWmsStyles() {
    return wmsStyles;
  }

  public void setWmsStyles(String wmsStyles) {
    this.wmsStyles = wmsStyles;
  }

  public String getWmsFormat() {
    return wmsFormat;
  }

  public void setWmsFormat(String wmsFormat) {
    this.wmsFormat = wmsFormat;
  }

  public String getWmsVersion() {
    return wmsVersion;
  }

  public void setWmsVersion(String wmsVersion) {
    this.wmsVersion = wmsVersion;
  }

  public boolean isWmsTransparent() {
    return wmsTransparent;
  }

  public void setWmsTransparent(boolean wmsTransparent) {
    this.wmsTransparent = wmsTransparent;
  }

  public int getWmsTileSize() {
    return wmsTileSize;
  }

  public void setWmsTileSize(int wmsTileSize) {
    this.wmsTileSize = wmsTileSize;
  }

  public boolean isWmsTime() {
    return wmsTime;
  }

  public void setWmsTime(boolean wmsTime) {
    this.wmsTime = wmsTime;
  }

  public Map<String, String> getWmsExtraParams() {
    return wmsExtraParams;
  }

  public void setWmsExtraParams(Map<String, String> wmsExtraParams) {
    this.wmsExtraParams = wmsExtraParams == null ? new HashMap<>() : wmsExtraParams;
  }

  public Integer getMinZoom() {
    return minZoom;
  }

  public void setMinZoom(Integer minZoom) {
    this.minZoom = minZoom;
  }

  public Integer getTileSize() {
    return tileSize;
  }

  public void setTileSize(Integer tileSize) {
    this.tileSize = tileSize;
  }

  public String getEncoding() {
    return encoding;
  }

  public void setEncoding(String encoding) {
    this.encoding = encoding;
  }

  public ResolutionRange getSourceResolution() {
    return sourceResolution;
  }

  public void setSourceResolution(ResolutionRange sourceResolution) {
    this.sourceResolution = sourceResolution;
  }

  public String getScheme() {
    return scheme;
  }

  public void setScheme(String scheme) {
    this.scheme = scheme;
  }

  public String getFormat() {
    return format;
  }

  public void setFormat(String format) {
    this.format = format;
  }

  public int getScale() {
    return scale;
  }

  public void setScale(int scale) {
    this.scale = scale;
  }

  public TileSourceInfo getSourceInfo() {
    return sourceInfo;
  }

  public void setSourceInfo(TileSourceInfo sourceInfo) {
    this.sourceInfo = sourceInfo;
  }

  public List<String> getExcludedSources() {
    return excludedSources;
  }

  public void setExcludedSources(List<String> excludedSources) {
    this.excludedSources = excludedSources;
  }

  public List<String> getExcludedLayers() {
    return excludedLayers;
  }

  public void setExcludedLayers(List<String> excludedLayers) {
    this.excludedLayers = excludedLayers;
  }

  public java.util.Map<String, String> getStyles() {
    return styles;
  }

  public void setStyles(java.util.Map<String, String> styles) {
    this.styles = styles;
  }

  public LayerPolicy getPolicy() {
    return policy;
  }

  public void setPolicy(LayerPolicy policy) {
    this.policy = policy;
  }
}
