'use strict';
// What kind of layer a GET /layers entry is: the questions several features ask of a layer.
// Classic script: shares top-level declarations with the other js/*.js files.

/** True for a STYLE layer (a MapLibre style rendered by the server). */
function isStyleLayer(layer) {
  return !!layer && layer.sourceType === 'STYLE';
}

/**
 * True for a PMTiles-backed layer. The source type was renamed from VECTOR_PMTILES to PMTILES when
 * raster archives became supported; both are accepted so a layer list served by an older instance,
 * or read from a layers.json not yet rewritten, still classifies correctly.
 */
function isPmtilesLayer(layer) {
  const type = layer && layer.sourceType;
  return type === 'PMTILES' || type === 'VECTOR_PMTILES';
}

/**
 * True when the layer's cached tiles can be cleared: they were fetched and are fetched again when
 * needed. A LOCAL layer's tiles and a PMTiles layer's archives are its data (the server never
 * evicts them either).
 */
function isClearableLayer(layer) {
  return !!layer && layer.sourceType !== 'LOCAL' && !isPmtilesLayer(layer);
}

/** The elevation encoding of a DEM layer (`terrarium` / `mapbox`), or null for other layers. */
function demEncodingOf(layer) {
  if (!layer) return null;
  return layer.encoding || (layer.sourceInfo && layer.sourceInfo.encoding) || null;
}

function isDemLayer(layer) {
  return !!demEncodingOf(layer);
}

/**
 * True for a layer holding raw data rather than images: MVT vector tiles (.pbf) in an XYZ layer, or
 * a raster-dem (encoded elevation) of any type. The server's TileFileLayer.isVectorTiles() and
 * Layer.demEncoding().
 */
function isRawDataLayer(layer) {
  if (isDemLayer(layer)) return true;
  if (!layer || (layer.sourceType && layer.sourceType !== 'XYZ')) return false;
  const info = layer.sourceInfo || {};
  if (info.format === 'pbf') return true;
  const url = (layer.urlTemplate || '').toLowerCase().split('?')[0];
  return url.endsWith('.pbf') || url.endsWith('.mvt');
}

/** `{min, max}` metres of the data behind an elevation layer, or null when not recorded. */
function sourceResolutionOf(layer) {
  if (!layer) return null;
  return layer.sourceResolution || (layer.sourceInfo && layer.sourceInfo.sourceResolution) || null;
}

function formatResolutionRange(r) {
  const fmt = (v) => (v >= 10 ? Math.round(v) : Math.round(v * 10) / 10).toString();
  return r.min === r.max ? `${fmt(r.min)} m` : `${fmt(r.min)}–${fmt(r.max)} m`;
}

/** The server's Layer.doesUrlHaveTime(): a dimension flag, or a {time} placeholder. */
function layerHasTimeComponent(layer) {
  if (!layer) return false;
  if (layer.wmtsTime === true || layer.wmsTime === true) return true;
  return typeof layer.urlTemplate === 'string' && layer.urlTemplate.includes('{time}');
}

/**
 * True when a layer has an upstream to fetch more tiles from.
 *
 * <p>A layer with no source URL is already complete: an uploaded PMTiles archive holds what it
 * holds, and a tiled GeoTIFF has nowhere to go for more. Offering either for preload asks the
 * server for something it will refuse.
 */
function canPreload(layer) {
  // A STYLE layer's urlTemplate is its style; preloading it fills the tile sources the style uses.
  return !!(layer && typeof layer.urlTemplate === 'string' && layer.urlTemplate.trim());
}

/** The server's LayerPolicy.isPreloadAllowed(). */
function preloadAllowed(layer) {
  return !(layer && layer.policy && layer.policy.preloadAllowed === false);
}
