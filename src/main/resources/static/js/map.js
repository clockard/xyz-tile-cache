'use strict';
// The OpenLayers map, authenticated tile loaders, layer loading and the ?style= picker.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Map ───────────────────────────────────────────────────────────────────────

/** The base layer on the map. */
let activeLayer = null;
/** The box being drawn (preload or export area) and the selected preload's box. */
let drawSource = null;
let highlightSource = null;
let layerSelect, styleSelect, styleSelectLabel, zoomIndicator, attributionEl;

/** Builds the map and binds the Layer and Style pickers. */
function initMap() {
  layerSelect = document.getElementById('layer-select');
  styleSelect = document.getElementById('style-select');
  styleSelectLabel = document.getElementById('style-select-label');
  zoomIndicator = document.getElementById('zoom-indicator');
  attributionEl = document.getElementById('attribution');
  layerSelect.addEventListener('change', () => switchLayer(layerSelect.value));
  styleSelect.addEventListener('change', () => {
    saveStyleChoice(layerSelect.value, styleSelect.value);
    switchLayer(layerSelect.value);
  });

  drawSource = new ol.source.Vector();
  highlightSource = new ol.source.Vector();

  const highlightLayer = new ol.layer.Vector({
    source: highlightSource,
    style: new ol.style.Style({
      stroke: new ol.style.Stroke({ color: '#4a6fa5', width: 2, lineDash: [6, 3] }),
      fill: new ol.style.Fill({ color: 'rgba(74, 111, 165, 0.12)' })
    }),
    zIndex: 40
  });

  const drawOverlay = new ol.layer.Vector({
    source: drawSource,
    style: new ol.style.Style({
      stroke: new ol.style.Stroke({ color: '#f90', width: 2 }),
      fill: new ol.style.Fill({ color: 'rgba(255, 153, 0, 0.1)' })
    }),
    zIndex: 50
  });

  map = new ol.Map({
    target: 'map',
    controls: [
      new ol.control.Zoom(),
      // Rendered into #map-bottom-left so the scale bar and the cache-stats chip are stacked by
      // flexbox instead of both pinning themselves to the same corner.
      new ol.control.ScaleLine({ units: 'metric', target: document.getElementById('scale-line') })
    ],
    layers: [highlightLayer, drawOverlay],
    view: new ol.View({
      center: ol.proj.fromLonLat([0, 20]),
      zoom: 2
    })
  });

  map.getView().on('change:resolution', updateZoomIndicator);
  updateZoomIndicator();
}

function updateZoomIndicator() {
  const z = map.getView().getZoom();
  if (zoomIndicator) zoomIndicator.textContent = `Z ${z != null ? z.toFixed(1) : '–'}`;
}

function setMapTileLayer(newLayer) {
  const layers = map.getLayers();
  if (activeLayer) {
    const idx = layers.getArray().indexOf(activeLayer);
    if (idx >= 0) {
      layers.setAt(idx, newLayer);
    } else {
      layers.insertAt(0, newLayer);
    }
  } else {
    layers.insertAt(0, newLayer);
  }
  activeLayer = newLayer;
}

function updateAttribution(html) {
  if (!attributionEl) return;
  attributionEl.replaceChildren(sanitizeAttribution(html || ''));
}

// Attributions are admin-set but rendered in every viewer's session, so treat the value as
// untrusted markup. Parse it inertly and keep only text, <br>, and http(s) <a> links; anything
// else (scripts, event handlers, javascript: hrefs) is dropped, its text content preserved.
function sanitizeAttribution(html) {
  const out = document.createDocumentFragment();
  const parsed = new DOMParser().parseFromString(String(html), 'text/html');
  const appendChildren = (source, target) => {
    source.childNodes.forEach((node) => {
      if (node.nodeType === Node.TEXT_NODE) {
        target.appendChild(document.createTextNode(node.textContent));
        return;
      }
      if (node.nodeType !== Node.ELEMENT_NODE) return;
      const tag = node.tagName.toLowerCase();
      if (tag === 'br') {
        target.appendChild(document.createElement('br'));
        return;
      }
      if (tag === 'a') {
        const href = node.getAttribute('href') || '';
        const safe = /^https?:\/\//i.test(href);
        const anchor = safe ? document.createElement('a') : document.createDocumentFragment();
        if (safe) {
          anchor.href = href;
          anchor.target = '_blank';
          anchor.rel = 'noopener noreferrer';
        }
        appendChildren(node, anchor);
        target.appendChild(anchor);
        return;
      }
      // Unknown element: drop the tag, keep its (recursively sanitized) contents.
      appendChildren(node, target);
    });
  };
  appendChildren(parsed.body, out);
  return out;
}

function clearDownloadBbox() {
  highlightSource.clear();
}

function showDownloadBbox(bounds) {
  if (!highlightSource) return;
  highlightSource.clear();
  const [minLon, minLat, maxLon, maxLat] = bounds;
  const ring = [
    ol.proj.fromLonLat([minLon, minLat]),
    ol.proj.fromLonLat([maxLon, minLat]),
    ol.proj.fromLonLat([maxLon, maxLat]),
    ol.proj.fromLonLat([minLon, maxLat]),
    ol.proj.fromLonLat([minLon, minLat])
  ];
  const feature = new ol.Feature(new ol.geom.Polygon([ring]));
  highlightSource.addFeature(feature);
  map.getView().fit(feature.getGeometry(), { padding: [60, 60, 60, 60], duration: 400, maxZoom: 12 });
}

// ── Tile loaders that pass auth tokens ────────────────────────────────────────

function authTileLoadFunction(imageTile, src) {
  if (!auth.accessToken) {
    imageTile.getImage().src = src;
    return;
  }
  fetch(src, { headers: { Authorization: `Bearer ${auth.accessToken}` } })
    .then((r) => r.ok ? r.blob() : Promise.reject(new Error(`HTTP ${r.status}`)))
    .then((blob) => {
      const url = URL.createObjectURL(blob);
      const img = imageTile.getImage();
      img.onload = img.onerror = () => URL.revokeObjectURL(url);
      img.src = url;
    })
    .catch(() => imageTile.getImage().src = '');
}

function authVectorTileLoader(tile, url) {
  tile.setLoader(async (extent, resolution, projection) => {
    try {
      const headers = auth.accessToken
        ? { Authorization: `Bearer ${auth.accessToken}` }
        : {};
      const resp = await fetch(url, { headers });
      if (!resp.ok) {
        tile.setFeatures([]);
        return;
      }
      const buf = await resp.arrayBuffer();
      const format = tile.getFormat();
      tile.setFeatures(format.readFeatures(buf, { extent, featureProjection: projection }));
    } catch (e) {
      tile.setFeatures([]);
    }
  });
}

// ── Layer loading ─────────────────────────────────────────────────────────────

async function loadLayers() {
  const previous = layerSelect.value;
  layerSelect.innerHTML = '';
  layerMap = {};

  let layers = [];
  try {
    layers = await apiJson('/layers');
  } catch (e) {
    showToast('Failed to load layers', 'error');
  }

  // Alphabetical by display name, so a newly added layer is easy to find.
  layers.sort((a, b) =>
    (a.name || a.id || '').localeCompare(b.name || b.id || '', undefined, { sensitivity: 'base' })
  );
  layers.forEach((layer) => {
    const key = layer.id || layer.name;
    layerMap[key] = layer;
    // Raw vector (MVT) or elevation layers are data for a style, not pictures: they have nothing
    // to show as a base map.
    if (isRawDataLayer(layer)) return;
    const opt = document.createElement('option');
    opt.value = key;
    opt.textContent = layer.name || key;
    layerSelect.appendChild(opt);
  });

  refreshElevationSelect();
  await Promise.all(layers.filter(isPmtilesLayer).map(resolvePmtilesFormat));

  const selectable = layers.filter((l) => !isRawDataLayer(l));
  if (previous && layerMap[previous] && !isRawDataLayer(layerMap[previous])) {
    layerSelect.value = previous;
    switchLayer(previous);
  } else if (selectable.length > 0) {
    // Nothing chosen yet (page load): the default layer if this user can see it, else the first.
    const fallback = selectable[0].id || selectable[0].name;
    const initial = selectable.some((l) => (l.id || l.name) === DEFAULT_LAYER_ID)
      ? DEFAULT_LAYER_ID
      : fallback;
    layerSelect.value = initial;
    switchLayer(initial);
  }
}

/** Base layer shown when the page loads (falls back to the first layer when it is absent). */
const DEFAULT_LAYER_ID = 'imagery-wmts';

/**
 * Learns what a PMTiles layer holds. A PMTiles archive can carry vector or raster tiles, and only
 * the archive's header says which; the server reports it as the TileJSON `format`. Without this the
 * map would hand raster tiles to the MVT parser and draw nothing.
 */
async function resolvePmtilesFormat(layer) {
  const id = layer.id || layer.name;
  try {
    const doc = await apiJson(`/layers/${encodeURIComponent(id)}/tilejson`);
    layer.tileFormat = doc.format || 'pbf';
  } catch (e) {
    // Unreadable TileJSON (no archive open yet, or a permission problem): assume vector, which is
    // what every PMTiles layer was before raster archives were supported.
    layer.tileFormat = 'pbf';
  }
}

// ── Named styles (?style=) ────────────────────────────────────────────────────

const STYLE_CHOICE_STORAGE_KEY = 'xyz-tile-cache.style-choice';

function loadStyleChoices() {
  try {
    return JSON.parse(localStorage.getItem(STYLE_CHOICE_STORAGE_KEY) || '{}') || {};
  } catch (e) {
    return {};
  }
}

function saveStyleChoice(layerId, style) {
  const choices = loadStyleChoices();
  choices[layerId] = style;
  localStorage.setItem(STYLE_CHOICE_STORAGE_KEY, JSON.stringify(choices));
}

/**
 * The styles a layer's tiles can be rendered in: a STYLE layer's variants, or the Protomaps
 * flavors of a PMTiles basemap. Fetched once per layer; `{ default, styles: [] }` for none.
 */
async function layerStyles(layer) {
  if (layer.styleInfo) return layer.styleInfo;
  const id = layer.id || layer.name;
  let info = { default: isStyleLayer(layer) ? 'default' : 'vector', styles: [] };
  if (isStyleLayer(layer) || isPmtilesLayer(layer)) {
    try {
      info = await apiJson(`/layers/${encodeURIComponent(id)}/styles`);
    } catch (e) {
      // no picker
    }
  }
  layer.styleInfo = info;
  return info;
}

/** The style the map shows for a layer: the stored choice if the layer still has it. */
function currentStyle(name, layer) {
  const info = layer.styleInfo;
  if (!info) return null;
  const chosen = loadStyleChoices()[name];
  return chosen && chosen !== info.default && info.styles.includes(chosen) ? chosen : null;
}

/** Fills the style picker for the selected layer; hidden when it has nothing to pick. */
async function updateStylePicker(name, layer) {
  const info = await layerStyles(layer);
  if (layerSelect.value !== name) return; // switched away meanwhile
  const options = info.default === 'vector' && info.styles.length
    ? ['vector', ...info.styles]
    : info.styles;
  const show = options.length > 1;
  styleSelect.classList.toggle('hidden', !show);
  styleSelectLabel.classList.toggle('hidden', !show);
  styleSelect.replaceChildren(
    ...options.map((s) => {
      const opt = document.createElement('option');
      opt.value = s;
      opt.textContent = s === 'vector' ? 'Vector' : s.charAt(0).toUpperCase() + s.slice(1);
      return opt;
    })
  );
  styleSelect.value = currentStyle(name, layer) || info.default;
}

function switchLayer(name) {
  const layer = layerMap[name] || {};
  if (!layer.styleInfo) {
    // Learn the layer's styles first, then draw it in the stored choice.
    styleSelect.classList.add('hidden');
    styleSelectLabel.classList.add('hidden');
    layerStyles(layer).then(() => {
      if (layerSelect.value === name) switchLayer(name);
    });
  } else {
    updateStylePicker(name, layer);
  }
  const style = currentStyle(name, layer);
  if (style) {
    switchToRenderedStyle(name, layer, style);
  } else if (isPmtilesLayer(layer)) {
    if ((layer.tileFormat || 'pbf') === 'pbf') {
      switchToVectorPmtiles(name, layer);
    } else {
      switchToRasterPmtiles(name, layer);
    }
  } else if (isStyleLayer(layer)) {
    // Drawn on demand by the renderer from the layer's style. tileSize is in CSS pixels; @2x
    // tiles carry twice the pixels for high-DPI screens.
    setMapTileLayer(
      xyzTileLayer(name, layer.format || 'png', {
        tileSize: layer.tileSize || 256,
        tilePixelRatio: layer.scale > 1 ? layer.scale : 1,
        maxZoom: layer.maxZoom || 22
      })
    );
  } else {
    setMapTileLayer(xyzTileLayer(name, 'png'));
  }
  updateAttribution(layer.attribution || '');
}

/**
 * A raster tile layer over this cache's /tilesZYX/{name}/... tiles. suffix is the extension
 * (plus any query); options are passed to ol.source.XYZ (tileSize, maxZoom, ...).
 */
function xyzTileLayer(name, suffix, options = {}) {
  return new ol.layer.Tile({
    source: new ol.source.XYZ({
      url: apiPath(`/tilesZYX/${encodeURIComponent(name)}/{z}/{y}/{x}.${suffix}`),
      crossOrigin: 'anonymous',
      tileLoadFunction: authTileLoadFunction,
      ...options
    })
  });
}

/** A STYLE variant or a PMTiles flavor: raster tiles drawn by the server's renderer. */
function switchToRenderedStyle(name, layer, style) {
  const styleLayer = isStyleLayer(layer);
  const ext = styleLayer ? (layer.format || 'png') : 'png';
  setMapTileLayer(
    xyzTileLayer(name, `${ext}?style=${encodeURIComponent(style)}`, {
      tileSize: styleLayer ? (layer.tileSize || 256) : 256,
      tilePixelRatio: styleLayer && layer.scale > 1 ? layer.scale : 1,
      maxZoom: styleLayer ? (layer.maxZoom || 22) : 22
    })
  );
}

/** A PMTiles layer whose archive holds raster tiles is drawn like any other raster source. */
function switchToRasterPmtiles(name, layer) {
  const ext = layer.tileFormat || 'png';
  setMapTileLayer(xyzTileLayer(name, ext, { maxZoom: layer.maxZoom || 15 }));
}

function switchToVectorPmtiles(name, layer) {
  const source = new ol.source.VectorTile({
    url: apiPath('/tilesZYX/' + encodeURIComponent(name) + '/{z}/{y}/{x}.mvt'),
    format: new ol.format.MVT(),
    maxZoom: layer.maxZoom || 14
  });
  source.setTileLoadFunction(authVectorTileLoader);
  setMapTileLayer(
    new ol.layer.VectorTile({
      declutter: true,
      source,
      style: vectorStyleFn
    })
  );
}

// ── Box drawing (preload and export areas) ────────────────────────────────────

let boxDraw = null;

/**
 * Lets the user draw a rectangle on the map (replacing any drawing in progress) and hands its
 * bounds to onBox as {north, south, east, west} in degrees.
 */
function drawBox(onBox) {
  cancelBoxDraw();
  drawSource.clear();
  boxDraw = new ol.interaction.Draw({
    source: drawSource,
    type: 'Circle',
    geometryFunction: ol.interaction.Draw.createBox()
  });
  boxDraw.on('drawend', (event) => {
    cancelBoxDraw();
    const extent = event.feature.getGeometry().getExtent();
    const [west, south] = ol.proj.toLonLat([extent[0], extent[1]]);
    const [east, north] = ol.proj.toLonLat([extent[2], extent[3]]);
    onBox({ north, south, east, west });
  });
  map.addInteraction(boxDraw);
}

/** Stops any drawing and removes the drawn box from the map. */
function clearDrawnBox() {
  cancelBoxDraw();
  drawSource.clear();
}

function cancelBoxDraw() {
  if (boxDraw) {
    map.removeInteraction(boxDraw);
    boxDraw = null;
  }
}
