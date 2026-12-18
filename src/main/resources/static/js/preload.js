'use strict';
// Drawing a preload area, the preload modal, its layer list and estimates.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Draw interaction ──────────────────────────────────────────────────────────

function toggleDraw() {
  if (drawActive) {
    cancelDraw();
  } else {
    startDraw();
  }
}

function startDraw() {
  drawSource.clear();

  drawInteraction = new ol.interaction.Draw({
    source: drawSource,
    type: 'Circle',
    geometryFunction: ol.interaction.Draw.createBox()
  });

  drawInteraction.on('drawend', onDrawEnd);
  map.addInteraction(drawInteraction);
  drawActive = true;
  drawBtn.textContent = 'Cancel Draw';
  drawBtn.classList.add('active');
}

function cancelDraw() {
  if (drawInteraction) {
    map.removeInteraction(drawInteraction);
    drawInteraction = null;
  }
  drawSource.clear();
  drawActive = false;
  drawBtn.textContent = 'Draw Preload';
  drawBtn.classList.remove('active');
}

function onDrawEnd(event) {
  map.removeInteraction(drawInteraction);
  drawInteraction = null;
  drawActive = false;
  drawBtn.textContent = 'Draw Preload';
  drawBtn.classList.remove('active');

  const extent = event.feature.getGeometry().getExtent();
  const [west, south] = ol.proj.toLonLat([extent[0], extent[1]]);
  const [east, north] = ol.proj.toLonLat([extent[2], extent[3]]);

  pendingBbox = { north, south, east, west };
  showPreloadModal();
}

// ── Preload modal ─────────────────────────────────────────────────────────────

function showPreloadModal() {
  const { north, south, east, west } = pendingBbox;
  bboxDisplay.textContent =
    `N ${north.toFixed(4)}  S ${south.toFixed(4)}\nE ${east.toFixed(4)}  W ${west.toFixed(4)}`;
  zoomSlider.value = 15;
  zoomValue.textContent = '15';
  buildPreloadLayerCheckboxes();
  updatePreloadEstimates();
  preloadOverlay.classList.remove('hidden');
}

function hidePreloadModal() {
  preloadOverlay.classList.add('hidden');
  drawSource.clear();
  pendingBbox = null;
  preloadNameInput.value = '';
  preloadAllowedUsers.value = '';
  preloadAllowedGroups.value = '';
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

/**
 * True for a layer holding raw data rather than images: MVT vector tiles (.pbf) in an XYZ layer, or
 * a raster-dem (encoded elevation) of any type. Mirrors XyzLayer.isVectorTiles() and
 * Layer.demEncoding() on the server.
 */
function isRawDataLayer(layer) {
  if (isDemLayer(layer)) return true;
  if (!layer || (layer.sourceType && layer.sourceType !== 'XYZ')) return false;
  const info = layer.sourceInfo || {};
  if (info.format === 'pbf') return true;
  const url = (layer.urlTemplate || '').toLowerCase().split('?')[0];
  return url.endsWith('.pbf') || url.endsWith('.mvt');
}

/** The elevation encoding of a DEM layer (`terrarium` / `mapbox`), or null for other layers. */
function demEncodingOf(layer) {
  if (!layer) return null;
  return layer.encoding || (layer.sourceInfo && layer.sourceInfo.encoding) || null;
}

function isDemLayer(layer) {
  return !!demEncodingOf(layer);
}

/** `{min, max}` metres of the data behind an elevation layer, or null when not recorded. */
function sourceResolutionOf(layer) {
  if (!layer) return null;
  return layer.sourceResolution || (layer.sourceInfo && layer.sourceInfo.sourceResolution) || null;
}

function formatResolutionRange(r) {
  const fmt = (v) => (v >= 10 ? Math.round(v) : Math.round(v * 10) / 10).toString();
  return r.min === r.max ? `${fmt(r.min)} m` : `${fmt(r.min)}\u2013${fmt(r.max)} m`;
}

/** The source-resolution fields only apply to elevation layers. */
function updateSourceResolutionRow() {
  const show = !lfEncodingRow.classList.contains('hidden') && !!lfEncoding.value;
  lfSourceResRow.classList.toggle('hidden', !show);
}

/**
 * The form's source resolution: `{min, max}`, null when both fields are empty, or undefined (after a
 * toast) when invalid. One value alone means uniform data (min = max).
 */
function readSourceResolution() {
  const min = lfSourceResMin.value.trim() === '' ? null : Number(lfSourceResMin.value);
  const max = lfSourceResMax.value.trim() === '' ? null : Number(lfSourceResMax.value);
  if (min === null && max === null) return null;
  const range = { min: min ?? max, max: max ?? min };
  if (!(range.min > 0) || !(range.max >= range.min)) {
    showToast('Source resolution needs 0 < min \u2264 max (metres)', 'error');
    return undefined;
  }
  return range;
}

function buildPreloadLayerCheckboxes() {
  preloadLayersContainer.innerHTML = '';
  const vectorIds = Object.keys(layerMap).filter(
    (id) => isPmtilesLayer(layerMap[id]) && canPreload(layerMap[id])
  );
  vectorIds.forEach((id) => {
    appendPreloadLayerRow(id, layerMap[id].name || id, { recommended: true, checked: vectorIds.length === 1 });
  });
  Object.keys(layerMap).forEach((id) => {
    const layer = layerMap[id];
    if (isPmtilesLayer(layer)) return;
    // Covers LOCAL, whose urlTemplate is always null, as well as any other source-less layer.
    if (!canPreload(layer)) return;
    if (layerHasTimeComponent(layer)) return;
    // Shown but not selectable, so the user learns why a layer they expect is missing.
    const forbidden = !preloadAllowed(layer);
    appendPreloadLayerRow(id, layer.name || id, {
      recommended: false,
      checked: false,
      disabledReason: forbidden
        ? "This source's terms forbid bulk downloads (policy.preloadAllowed: false). " +
          'Tiles you view on the map are still cached.'
        : null,
    });
  });
}

/** Mirrors LayerPolicy.isPreloadAllowed() on the server. */
function preloadAllowed(layer) {
  return !(layer && layer.policy && layer.policy.preloadAllowed === false);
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

function layerHasTimeComponent(layer) {
  if (!layer) return false;
  // Mirrors Layer.doesUrlHaveTime() on the server: a dimension flag, or a {time} placeholder.
  if (layer.wmtsTime === true || layer.wmsTime === true) return true;
  return typeof layer.urlTemplate === 'string' && layer.urlTemplate.includes('{time}');
}

function appendPreloadLayerRow(key, label, { recommended, checked, disabledReason = null }) {
  const row = document.createElement('div');
  row.className = 'preload-layer-row' + (disabledReason ? ' preload-layer-disabled' : '');
  row.dataset.key = key;
  const id = `preload-layer-${cssEscape(key)}`;
  row.innerHTML =
    `<input type="checkbox" id="${id}" ${checked && !disabledReason ? 'checked' : ''} ` +
    `${disabledReason ? 'disabled' : ''}>` +
    `<label for="${id}">${escapeHtml(label)}</label>` +
    (recommended ? '<span class="recommended-tag">Recommended</span>' : '') +
    (disabledReason ? '<span class="recommended-tag not-allowed-tag">Preload not allowed</span>' : '') +
    '<span class="tile-estimate"></span>';
  if (disabledReason) row.title = disabledReason;
  row.querySelector('input').addEventListener('change', updatePreloadEstimates);
  preloadLayersContainer.appendChild(row);
}

function getSelectedPreloadLayerKeys() {
  return Array.from(preloadLayersContainer.querySelectorAll('input[type="checkbox"]:checked'))
    .map((el) => el.parentElement.dataset.key);
}

function updatePreloadEstimates() {
  if (!pendingBbox) return;
  if (typeof geocoderRefreshPreloadRow === 'function') {
    geocoderRefreshPreloadRow(getSelectedPreloadLayerKeys());
  }
  const maxZoom = parseInt(zoomSlider.value, 10);
  let xyzSelected = false;

  preloadLayersContainer.querySelectorAll('.preload-layer-row').forEach((row) => {
    const key = row.dataset.key;
    const checked = row.querySelector('input').checked;
    const estimateEl = row.querySelector('.tile-estimate');

    if (isPmtilesLayer(layerMap[key])) {
      estimateEl.textContent = '';
      return;
    }

    if (!checked) {
      estimateEl.textContent = '';
      estimateEl.classList.remove('high');
      return;
    }

    xyzSelected = true;
    const layer = layerMap[key];
    const cap = layer && Number.isFinite(layer.maxZoom) ? Math.min(maxZoom, layer.maxZoom) : maxZoom;
    const count = countTilesInBbox(pendingBbox, cap);
    estimateEl.textContent = `~${formatTileCount(count)} tiles`;
    estimateEl.classList.toggle('high', count >= 100000);
  });

  preloadWarningRow.classList.toggle('hidden', !xyzSelected);
}

function countTilesInBbox(bbox, maxZoom) {
  let total = 0;
  for (let z = 0; z <= maxZoom; z++) {
    const n = Math.pow(2, z);
    const xMin = clampTile(Math.floor((bbox.west + 180) / 360 * n), n);
    const xMax = clampTile(Math.floor((bbox.east + 180) / 360 * n), n);
    const yMin = clampTile(latToTileY(bbox.north, n), n);
    const yMax = clampTile(latToTileY(bbox.south, n), n);
    total += (xMax - xMin + 1) * (yMax - yMin + 1);
  }
  return total;
}

function latToTileY(lat, n) {
  const rad = lat * Math.PI / 180;
  return Math.floor((1 - Math.log(Math.tan(rad) + 1 / Math.cos(rad)) / Math.PI) / 2 * n);
}

function clampTile(v, n) {
  if (v < 0) return 0;
  if (v >= n) return n - 1;
  return v;
}

function formatTileCount(n) {
  if (n < 1000) return String(n);
  if (n < 1_000_000) return `${(n / 1000).toFixed(n < 10_000 ? 1 : 0)}K`;
  return `${(n / 1_000_000).toFixed(n < 10_000_000 ? 1 : 0)}M`;
}

function cssEscape(s) {
  return String(s).replace(/[^a-zA-Z0-9_-]/g, '_');
}

async function submitPreload() {
  if (!pendingBbox) return;
  if (!isAdmin()) {
    showToast('Admin role required', 'error');
    return;
  }

  const selected = getSelectedPreloadLayerKeys();
  if (selected.length === 0) {
    showToast('Select at least one layer', 'warning');
    return;
  }

  const maxZoomRaw = parseInt(zoomSlider.value, 10);
  const bbox = { ...pendingBbox };
  const name = preloadNameInput.value.trim() || null;

  const vectorKeys = selected.filter((k) => isPmtilesLayer(layerMap[k]));
  const xyzLayers = selected.filter((k) => !isPmtilesLayer(layerMap[k]));
  const vectorLayerId = vectorKeys.length > 0 ? vectorKeys[0] : null;
  const vectorMaxZoom = vectorLayerId && layerMap[vectorLayerId]
    ? (layerMap[vectorLayerId].maxZoom || VECTOR_MAX_ZOOM)
    : VECTOR_MAX_ZOOM;
  // A vector-only job can honestly report the vector cap. When raster layers are also selected,
  // send the raw slider so they preload to full zoom; the server caps the vector extract to the
  // vector layer's own maxZoom independently.
  const maxZoom = xyzLayers.length === 0 ? Math.min(maxZoomRaw, vectorMaxZoom) : maxZoomRaw;
  const allowedUsers = splitList(preloadAllowedUsers.value);
  const allowedGroups = splitList(preloadAllowedGroups.value);

  hidePreloadModal();

  try {
    const body = { name, boundingBox: bbox, maxZoom, layers: selected, allowedUsers, allowedGroups };
    const geocode = typeof geocoderPreloadOption === 'function' ? geocoderPreloadOption(selected) : null;
    if (geocode) body.geocode = geocode;
    const resp = await authFetch(apiPath('/preloads'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    });

    if (resp.status === 202) {
      showToast('Preload started', 'success');
      openDownloadsPanel();
      return;
    }
    if (resp.status === 409) showToast('A preload is already in progress', 'warning');
    else if (resp.status === 401 || resp.status === 403) showToast('Login required (admin role)', 'error');
    else if (resp.status === 503) showToast('Download directory not configured on server', 'error');
    else showToast(`Preload failed (${resp.status})`, 'error');
  } catch (e) {
    showToast('Network error submitting preload', 'error');
  }
}
