'use strict';
// Drawing a preload area, the preload modal, its layer list and estimates.
// Classic script: shares top-level declarations with the other js/*.js files.

/** Default cap for a PMTiles extract whose layer reports no maxZoom. */
const VECTOR_MAX_ZOOM = 15;

let drawActive = false;
/** The drawn area the preload dialog is for: {north, south, east, west}. */
let pendingBbox = null;
let drawBtn, preloadOverlay, bboxDisplay, zoomSlider, zoomValue, preloadNameInput;
let preloadLayersContainer, preloadWarningRow, preloadAllowedUsers, preloadAllowedGroups;

/** Binds the Draw Preload button and the preload dialog. */
function initPreload() {
  drawBtn = document.getElementById('draw-btn');
  preloadOverlay = document.getElementById('preload-overlay');
  bboxDisplay = document.getElementById('bbox-display');
  zoomSlider = document.getElementById('zoom-slider');
  zoomValue = document.getElementById('zoom-value');
  preloadNameInput = document.getElementById('preload-name-input');
  preloadLayersContainer = document.getElementById('preload-layers');
  preloadWarningRow = document.getElementById('preload-warning-row');
  preloadAllowedUsers = document.getElementById('preload-allowed-users');
  preloadAllowedGroups = document.getElementById('preload-allowed-groups');

  drawBtn.addEventListener('click', toggleDraw);
  zoomSlider.addEventListener('input', () => {
    zoomValue.textContent = zoomSlider.value;
    updatePreloadEstimates();
  });
  document.getElementById('submit-preload').addEventListener('click', submitPreload);
  document.getElementById('cancel-preload').addEventListener('click', hidePreloadModal);
  preloadOverlay.addEventListener('click', (e) => {
    if (e.target === preloadOverlay) hidePreloadModal();
  });
}

// ── Draw interaction ──────────────────────────────────────────────────────────

function startDraw() {
  drawBox((bbox) => {
    setDrawButton(false);
    pendingBbox = bbox;
    showPreloadModal();
  });
  setDrawButton(true);
}

function cancelDraw() {
  clearDrawnBox();
  setDrawButton(false);
}

function setDrawButton(active) {
  drawActive = active;
  drawBtn.textContent = active ? 'Cancel Draw' : 'Draw Preload';
  drawBtn.classList.toggle('active', active);
}

function toggleDraw() {
  if (drawActive) {
    cancelDraw();
  } else {
    startDraw();
  }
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
  clearDrawnBox();
  pendingBbox = null;
  preloadNameInput.value = '';
  preloadAllowedUsers.value = '';
  preloadAllowedGroups.value = '';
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
  geocoderRefreshPreloadRow(getSelectedPreloadLayerKeys());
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
    const geocodeLayer = geocoderPreloadLayer(selected);
    const preload = await apiJson('/preloads', { json: body, what: 'Preload' });
    // The place-name area is a request of its own: the preload does not depend on it.
    const areaError = geocodeLayer ? await geocoderCreateForPreload(preload.id, geocodeLayer) : null;
    if (areaError) {
      showToast(`Preload started, but its place names will not be searchable: ${areaError}`, 'warning');
    } else {
      showToast('Preload started', 'success');
    }
    openDownloadsPanel();
  } catch (e) {
    showToast(e.message, e.status === 409 ? 'warning' : 'error');
  }
}
