package org.lockard.xyztilecache;

import java.util.List;
import java.util.Map;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.LocalLayer;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileSourceInfo;
import org.lockard.xyztilecache.model.WmsLayer;
import org.lockard.xyztilecache.model.WmtsKvpLayer;
import org.lockard.xyztilecache.model.WmtsRestLayer;
import org.lockard.xyztilecache.model.XyzLayer;

/** Test-only helpers for constructing {@link Layer} records compactly. */
public final class TestLayers {
  private TestLayers() {}

  public static XyzLayer xyz(String id, String urlTemplate) {
    return xyzLayer(id, id, urlTemplate, null, 22, 0, 0, List.of(), List.of(), Map.of(), null);
  }

  public static WmtsRestLayer wmtsRest(String id, String urlTemplate) {
    return wmtsRestLayer(id, id, urlTemplate, null, 22, 0, 0, List.of(), List.of(), Map.of(), null);
  }

  public static WmtsKvpLayer wmtsKvp(String id, String urlTemplate) {
    return wmtsKvpLayer(
        id,
        id,
        urlTemplate,
        null,
        22,
        0,
        0,
        List.of(),
        List.of(),
        Map.of(),
        null,
        "EPSG:3857",
        "default",
        "image/png",
        false,
        null);
  }

  public static LocalLayer local(String id) {
    return localLayer(id, id, null, 22, 0, 0, List.of(), List.of());
  }

  public static PmtilesLayer vectorPmtiles(String id, String urlTemplate) {
    return pmtilesLayer(id, id, urlTemplate, null, 22, 0, 0, List.of(), List.of());
  }

  // ── Layer change events, for calling a listener directly ──────────────────

  /** An XYZ layer {@code id} was added. */
  public static LayerChangedEvent added(String id) {
    return LayerChangedEvent.added(xyz(id, "http://old.example/{z}/{x}/{y}.png"));
  }

  /** The XYZ layer {@code id} was removed. */
  public static LayerChangedEvent removed(String id) {
    return LayerChangedEvent.removed(xyz(id, "http://old.example/{z}/{x}/{y}.png"));
  }

  /** The XYZ layer {@code id} got another URL. */
  public static LayerChangedEvent sourceChanged(String id) {
    return LayerChangedEvent.updated(
        xyz(id, "http://old.example/{z}/{x}/{y}.png"),
        xyz(id, "http://new.example/{z}/{x}/{y}.png"));
  }

  /** The XYZ layer {@code id} was edited without changing its source. */
  public static LayerChangedEvent metadataChanged(String id) {
    XyzLayer layer = xyz(id, "http://old.example/{z}/{x}/{y}.png");
    return LayerChangedEvent.updated(layer, layer);
  }

  /** A {@link LayerProps} pre-populated for the simplest XYZ case used by Spring-bound tests. */
  public static LayerProps xyzProperties(String id, String urlTemplate) {
    LayerProps p = new LayerProps();
    p.setId(id);
    p.setName(id);
    p.setUrlTemplate(urlTemplate);
    return p;
  }

  /** Layers as {@code xyz.layers} entries (the layers.json format). */
  public static java.util.List<java.util.Map<String, Object>> asConfig(
      java.util.List<? extends org.lockard.xyztilecache.model.Layer> layers) {
    tools.jackson.databind.json.JsonMapper mapper =
        tools.jackson.databind.json.JsonMapper.builder().build();
    return layers.stream()
        .map(
            l ->
                mapper.convertValue(
                    l,
                    new tools.jackson.core.type.TypeReference<java.util.Map<String, Object>>() {}))
        .toList();
  }

  /** Sets {@code layers} as the configuration's {@code xyz.layers}. */
  public static void install(
      org.lockard.xyztilecache.config.XyzConfiguration configuration,
      java.util.List<? extends org.lockard.xyztilecache.model.Layer> layers) {
    configuration.setLayers(asConfig(layers));
  }

  // ── The records' old shorter constructors ──────────────────────────────

  public static XyzLayer xyzLayer(
      String id,
      String name,
      String urlTemplate,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      Map<String, String> headers,
      String timeFormat,
      TileSourceInfo sourceInfo) {
    return new XyzLayer(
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
        sourceInfo,
        null);
  }

  public static XyzLayer xyzLayer(
      String id,
      String name,
      String urlTemplate,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      Map<String, String> headers,
      String timeFormat) {
    return xyzLayer(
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
        null);
  }

  public static LocalLayer localLayer(
      String id,
      String name,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups) {
    return localLayer(
        id,
        name,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        null);
  }

  public static LocalLayer localLayer(
      String id,
      String name,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      String encoding) {
    return new LocalLayer(
        id,
        name,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        encoding,
        null);
  }

  public static PmtilesLayer pmtilesLayer(
      String id,
      String name,
      String urlTemplate,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups) {
    return pmtilesLayer(
        id,
        name,
        urlTemplate,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        null);
  }

  public static PmtilesLayer pmtilesLayer(
      String id,
      String name,
      String urlTemplate,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      String encoding) {
    return new PmtilesLayer(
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
        null);
  }

  public static StyleLayer styleLayer(
      String id,
      String name,
      String urlTemplate,
      String format,
      int tileSize,
      int scale,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      List<String> excludedSources,
      List<String> excludedLayers,
      Map<String, String> styles) {
    return new StyleLayer(
        id,
        name,
        urlTemplate,
        format,
        tileSize,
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
        null);
  }

  public static StyleLayer styleLayer(
      String id,
      String name,
      String urlTemplate,
      String format,
      int tileSize,
      int scale,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      List<String> excludedSources,
      List<String> excludedLayers) {
    return styleLayer(
        id,
        name,
        urlTemplate,
        format,
        tileSize,
        scale,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        excludedSources,
        excludedLayers,
        null);
  }

  public static StyleLayer styleLayer(
      String id,
      String name,
      String urlTemplate,
      String format,
      int tileSize,
      int scale,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      List<String> excludedSources) {
    return styleLayer(
        id,
        name,
        urlTemplate,
        format,
        tileSize,
        scale,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        excludedSources,
        null);
  }

  public static StyleLayer styleLayer(
      String id,
      String name,
      String urlTemplate,
      String format,
      int tileSize,
      int scale,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups) {
    return styleLayer(
        id,
        name,
        urlTemplate,
        format,
        tileSize,
        scale,
        attribution,
        maxZoom,
        initZoom,
        tileExpirationMinutes,
        allowedUsers,
        allowedGroups,
        null,
        null);
  }

  public static WmsLayer wmsLayer(
      String id,
      String name,
      String urlTemplate,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      Map<String, String> headers,
      String wmsLayers,
      String wmsStyles,
      String wmsFormat,
      String wmsVersion,
      boolean wmsTransparent,
      int wmsTileSize,
      boolean wmsTime,
      Map<String, String> wmsExtraParams,
      String timeFormat) {
    return new WmsLayer(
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
        null);
  }

  public static WmtsKvpLayer wmtsKvpLayer(
      String id,
      String name,
      String urlTemplate,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      Map<String, String> headers,
      String wmtsLayerName,
      String wmtsTileMatrixSet,
      String wmtsStyle,
      String wmtsFormat,
      boolean wmtsTime,
      String timeFormat) {
    return new WmtsKvpLayer(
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
        null);
  }

  public static WmtsRestLayer wmtsRestLayer(
      String id,
      String name,
      String urlTemplate,
      String attribution,
      int maxZoom,
      int initZoom,
      int tileExpirationMinutes,
      List<String> allowedUsers,
      List<String> allowedGroups,
      Map<String, String> headers,
      String timeFormat) {
    return new WmtsRestLayer(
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
        null);
  }

  public static TileSourceInfo tileSourceInfo(
      Integer minZoom,
      Integer tileSize,
      String encoding,
      String scheme,
      List<Double> bounds,
      List<Map<String, Object>> vectorLayers) {
    return tileSourceInfo(minZoom, tileSize, encoding, scheme, bounds, vectorLayers, null);
  }

  public static TileSourceInfo tileSourceInfo(
      Integer minZoom,
      Integer tileSize,
      String encoding,
      String scheme,
      List<Double> bounds,
      List<Map<String, Object>> vectorLayers,
      String format) {
    return new TileSourceInfo(
        minZoom, tileSize, encoding, scheme, bounds, vectorLayers, format, null);
  }
}
