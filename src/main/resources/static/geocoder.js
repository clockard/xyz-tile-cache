'use strict';

// Place search (/nominatim/search), "What's here?" on right-click (/nominatim/reverse) and the
// geocoder areas section of the layer manager (/geocoder/areas). Uses app.js globals: map,
// authFetch, apiPath, escapeHtml, showToast, isAdmin, layerMap, isPmtilesLayer, isRawDataLayer,
// isDemLayer. Searches run on Enter only: Nominatim's usage policy forbids search-as-you-type
// against its servers, and a local miss may be forwarded there.

const geocoder = {
  available: false,
  resultsLayer: null,
  resultsSource: null,
  popup: null,
  areasTimer: null,
  reverseSeq: 0,
};

let gcField, gcInput, gcResults;
let gcSection, gcList, gcSource, gcLayer, gcUrl, gcFile, gcName, gcAddBtn, gcHint;
let gcPreloadRow, gcPreloadCheck, gcPreloadLayer;

document.addEventListener('DOMContentLoaded', () => {
  gcField = document.getElementById('geocode-field');
  gcInput = document.getElementById('geocode-input');
  gcResults = document.getElementById('geocode-results');
  gcSection = document.getElementById('lm-geocoder-section');
  gcList = document.getElementById('lm-geocoder-list');
  gcSource = document.getElementById('gc-source');
  gcLayer = document.getElementById('gc-layer');
  gcUrl = document.getElementById('gc-url');
  gcFile = document.getElementById('gc-file');
  gcName = document.getElementById('gc-name');
  gcAddBtn = document.getElementById('gc-add-btn');
  gcHint = document.getElementById('gc-hint');
  gcPreloadRow = document.getElementById('preload-geocode-row');
  gcPreloadCheck = document.getElementById('preload-geocode');
  gcPreloadLayer = document.getElementById('preload-geocode-layer');

  gcInput.addEventListener('keydown', onSearchKey);
  gcResults.addEventListener('click', (e) => {
    const item = e.target.closest('li[data-index]');
    if (item) showResult(geocoder.lastResults[Number(item.dataset.index)]);
  });
  document.addEventListener('click', (e) => {
    if (!gcField.contains(e.target)) gcResults.classList.add('hidden');
  });

  gcSource.addEventListener('change', updateAddForm);
  gcLayer.addEventListener('change', updateAddForm);
  gcAddBtn.addEventListener('click', addArea);
  gcList.addEventListener('click', onAreaAction);

  initMapParts();
  refreshGeocoderAvailability();
});

/** Called by app.js when the user logs in or out: what the caller can search may change. */
function geocoderOnAuthChange() {
  if (gcField) refreshGeocoderAvailability();
}

async function refreshGeocoderAvailability() {
  try {
    const resp = await authFetch(apiPath('/nominatim/status?format=json'));
    const status = resp.ok ? await resp.json() : null;
    geocoder.available = !!status && status.status === 0;
  } catch (e) {
    geocoder.available = false;
  }
  gcField.classList.toggle('hidden', !geocoder.available);
}

// ── Search ───────────────────────────────────────────────────────────────────

function onSearchKey(e) {
  if (e.key === 'Enter') {
    e.preventDefault();
    search(gcInput.value.trim());
  } else if (e.key === 'Escape') {
    gcResults.classList.add('hidden');
  } else if (e.key === 'ArrowDown') {
    const first = gcResults.querySelector('li[data-index]');
    if (first) {
      e.preventDefault();
      first.focus();
    }
  }
}

gcResultsKeyNav();

function gcResultsKeyNav() {
  document.addEventListener('keydown', (e) => {
    const item = document.activeElement && document.activeElement.closest
      ? document.activeElement.closest('#geocode-results li[data-index]') : null;
    if (!item) return;
    if (e.key === 'Enter') {
      e.preventDefault();
      showResult(geocoder.lastResults[Number(item.dataset.index)]);
    } else if (e.key === 'ArrowDown' && item.nextElementSibling) {
      e.preventDefault();
      item.nextElementSibling.focus();
    } else if (e.key === 'ArrowUp') {
      e.preventDefault();
      (item.previousElementSibling || gcInput).focus();
    } else if (e.key === 'Escape') {
      gcResults.classList.add('hidden');
      gcInput.focus();
    }
  });
}

async function search(q) {
  if (!q) return;
  gcResults.innerHTML = '<li class="geocode-empty">Searching…</li>';
  gcResults.classList.remove('hidden');
  const params = new URLSearchParams({ q, format: 'jsonv2', limit: '8' });
  const view = map.getView();
  const extent = ol.proj.transformExtent(view.calculateExtent(map.getSize()), 'EPSG:3857', 'EPSG:4326');
  // Prefer what is in view, without hiding the rest.
  params.set('viewbox', extent.map((v) => v.toFixed(5)).join(','));
  try {
    const resp = await authFetch(apiPath('/nominatim/search?' + params));
    const body = await resp.json();
    if (!resp.ok) throw new Error(body.error && body.error.message ? body.error.message : resp.status);
    geocoder.lastResults = body;
    renderResults(body);
  } catch (e) {
    gcResults.innerHTML = `<li class="geocode-empty">Search failed: ${escapeHtml(String(e.message || e))}</li>`;
  }
}

function renderResults(results) {
  if (!results.length) {
    gcResults.innerHTML = '<li class="geocode-empty">No places found</li>';
    return;
  }
  gcResults.innerHTML = results
    .map((r, i) => {
      const name = r.name || r.display_name.split(',')[0];
      const rest = r.display_name.startsWith(name) ? r.display_name.slice(name.length).replace(/^,\s*/, '') : r.display_name;
      const kind = `${r.category || r.class || ''}${r.type ? ' · ' + r.type : ''}`;
      return `<li data-index="${i}" tabindex="-1" role="option">` +
        `<span class="geocode-name">${escapeHtml(name)}</span>` +
        `<span class="geocode-kind">${escapeHtml(kind)}</span>` +
        (rest ? `<span class="geocode-detail">${escapeHtml(rest)}</span>` : '') +
        '</li>';
    })
    .join('');
}

function showResult(r) {
  if (!r) return;
  gcResults.classList.add('hidden');
  const lon = parseFloat(r.lon);
  const lat = parseFloat(r.lat);
  const view = map.getView();
  const bb = (r.boundingbox || []).map(parseFloat);
  if (bb.length === 4 && bb.every(Number.isFinite) && (bb[1] - bb[0] > 1e-4 || bb[3] - bb[2] > 1e-4)) {
    const extent = ol.proj.transformExtent([bb[2], bb[0], bb[3], bb[1]], 'EPSG:4326', 'EPSG:3857');
    view.fit(extent, { padding: [60, 60, 60, 60], maxZoom: 17, duration: 600 });
  } else {
    view.animate({ center: ol.proj.fromLonLat([lon, lat]), zoom: Math.max(view.getZoom(), 16), duration: 600 });
  }
  markPlace(lon, lat);
  showPopup(lon, lat, r);
}

// ── Map: marker, popup, right-click ─────────────────────────────────────────

function initMapParts() {
  geocoder.resultsSource = new ol.source.Vector();
  geocoder.resultsLayer = new ol.layer.Vector({
    source: geocoder.resultsSource,
    zIndex: 60,
    style: new ol.style.Style({
      image: new ol.style.Circle({
        radius: 7,
        fill: new ol.style.Fill({ color: '#d9534f' }),
        stroke: new ol.style.Stroke({ color: '#fff', width: 2 }),
      }),
    }),
  });
  map.addLayer(geocoder.resultsLayer);

  const el = document.createElement('div');
  el.className = 'geocode-popup';
  el.addEventListener('click', (e) => {
    if (e.target.closest('.geocode-popup-close')) hidePopup();
  });
  geocoder.popup = new ol.Overlay({
    element: el,
    positioning: 'bottom-center',
    offset: [0, -12],
    stopEvent: true,
    autoPan: { animation: { duration: 250 } },
  });
  map.addOverlay(geocoder.popup);

  map.getViewport().addEventListener('contextmenu', (e) => {
    if (!geocoder.available) return;
    e.preventDefault();
    const [lon, lat] = ol.proj.toLonLat(map.getEventCoordinate(e));
    whatsHere(lon, lat);
  });
}

function markPlace(lon, lat) {
  geocoder.resultsSource.clear();
  geocoder.resultsSource.addFeature(new ol.Feature(new ol.geom.Point(ol.proj.fromLonLat([lon, lat]))));
}

function showPopup(lon, lat, place, note) {
  const el = geocoder.popup.getElement();
  const title = place ? (place.name || place.display_name.split(',')[0]) : "What's here?";
  const detail = place ? place.display_name : note || '';
  el.innerHTML =
    '<button class="geocode-popup-close" type="button" aria-label="Close">&times;</button>' +
    `<div class="geocode-popup-title">${escapeHtml(title)}</div>` +
    (detail ? `<div class="geocode-popup-detail">${escapeHtml(detail)}</div>` : '') +
    `<div class="geocode-popup-coords">${lat.toFixed(5)}, ${lon.toFixed(5)}</div>`;
  geocoder.popup.setPosition(ol.proj.fromLonLat([lon, lat]));
}

function hidePopup() {
  geocoder.popup.setPosition(undefined);
  geocoder.resultsSource.clear();
}

async function whatsHere(lon, lat) {
  const seq = ++geocoder.reverseSeq;
  markPlace(lon, lat);
  showPopup(lon, lat, null, 'Looking up…');
  const zoom = Math.max(3, Math.min(18, Math.round(map.getView().getZoom())));
  const params = new URLSearchParams({ lat: lat.toFixed(6), lon: lon.toFixed(6), zoom: String(zoom), format: 'jsonv2' });
  try {
    const resp = await authFetch(apiPath('/nominatim/reverse?' + params));
    const body = await resp.json();
    if (seq !== geocoder.reverseSeq) return;
    if (!resp.ok || body.error) {
      showPopup(lon, lat, null, 'No place known here');
      return;
    }
    showPopup(lon, lat, body);
  } catch (e) {
    if (seq === geocoder.reverseSeq) showPopup(lon, lat, null, 'Lookup failed');
  }
}

// ── Preload modal: make the area searchable ─────────────────────────────────

function isGeocodableLayer(layer) {
  return !!layer && (isPmtilesLayer(layer) || (isRawDataLayer(layer) && !isDemLayer(layer)));
}

/** Called by app.js when the preload layer selection changes. */
function geocoderRefreshPreloadRow(selectedKeys) {
  if (!gcPreloadRow) return;
  const candidates = selectedKeys.filter((k) => isGeocodableLayer(layerMap[k]));
  const previous = gcPreloadLayer.value;
  gcPreloadLayer.innerHTML = candidates
    .map((k) => `<option value="${escapeHtml(k)}">${escapeHtml(layerMap[k].name || k)}</option>`)
    .join('');
  if (candidates.includes(previous)) gcPreloadLayer.value = previous;
  gcPreloadRow.classList.toggle('hidden', candidates.length === 0);
  gcPreloadLayer.classList.toggle('hidden', candidates.length < 2);
}

/** The preload request's `geocode` block, or null. */
function geocoderPreloadOption(selectedKeys) {
  if (!gcPreloadRow || gcPreloadRow.classList.contains('hidden') || !gcPreloadCheck.checked) return null;
  const layerId = gcPreloadLayer.value;
  if (!layerId || !selectedKeys.includes(layerId)) return null;
  return { source: 'VECTOR_TILES', layerId };
}

// ── Layer manager: geocoder areas ───────────────────────────────────────────

/** Called by app.js when the layer manager opens. */
function geocoderOnLayerManagerOpen() {
  if (!gcSection) return;
  gcSection.classList.toggle('hidden', !isAdmin());
  if (!isAdmin()) return;
  fillLayerChoices();
  updateAddForm();
  loadAreas();
}

function fillLayerChoices() {
  const ids = Object.keys(layerMap).filter((k) => isGeocodableLayer(layerMap[k]));
  gcLayer.innerHTML = ids
    .map((k) => `<option value="${escapeHtml(k)}">${escapeHtml(layerMap[k].name || k)}</option>`)
    .join('');
}

/** Mirrors VectorTileGazetteerBuilder.downloadsAsExtract: a remote PMTiles layer, online. */
function downloadsAsExtract(layerId) {
  const layer = layerMap[layerId];
  const url = (layer && layer.urlTemplate) || '';
  const offline = typeof offlineToggleBtn !== 'undefined' && offlineToggleBtn && offlineToggleBtn.classList.contains('active');
  return !!layer && isPmtilesLayer(layer) && /^https?:\/\//.test(url) && !offline;
}

function updateAddForm() {
  const source = gcSource.value;
  gcLayer.classList.toggle('hidden', source !== 'VECTOR_TILES');
  gcUrl.classList.toggle('hidden', source !== 'PBF_URL');
  gcFile.classList.toggle('hidden', source !== 'PBF_UPLOAD');
  const layerName = gcLayer.value ? (layerMap[gcLayer.value] || {}).name || gcLayer.value : '';
  let hint;
  let label = '+ Add Area';
  if (source === 'VECTOR_TILES' && downloadsAsExtract(gcLayer.value)) {
    hint = `Downloads the ${layerName} data for the current map view (to zoom 14) as one PMTiles ` +
      'extract, shown under Downloads like a preload, then indexes its place names. A large view ' +
      'is a large download: zoom in to the area you want first.';
    label = '+ Download & Index';
  } else if (source === 'VECTOR_TILES') {
    hint = `Indexes the place names in the ${layerName || 'layer'}'s tiles for the current map view ` +
      '(zoom 14), read from what is cached; online, missing tiles are fetched one by one.';
  } else if (source === 'PBF_URL') {
    hint = 'The server downloads the extract and indexes the part inside the current map view.';
  } else {
    hint = 'Indexes the whole uploaded extract.';
  }
  gcHint.textContent = hint;
  gcAddBtn.textContent = label;
}

async function loadAreas() {
  clearTimeout(geocoder.areasTimer);
  try {
    const resp = await authFetch(apiPath('/geocoder/areas'));
    if (!resp.ok) throw new Error(resp.status);
    const areas = await resp.json();
    renderAreas(areas);
    const busy = areas.some((a) => a.status === 'PENDING' || a.status === 'BUILDING');
    const overlay = document.getElementById('layer-manager-overlay');
    if (busy && overlay && !overlay.classList.contains('hidden')) {
      geocoder.areasTimer = setTimeout(loadAreas, 2000);
    } else {
      refreshGeocoderAvailability();
    }
  } catch (e) {
    gcList.innerHTML = '<div class="empty-state">Could not load geocoder areas</div>';
  }
}

function renderAreas(areas) {
  if (!areas.length) {
    gcList.innerHTML = '<div class="empty-state">No geocoder areas yet. Searches use the upstream fallback only, if configured.</div>';
    return;
  }
  gcList.innerHTML = areas
    .map((a) => {
      const source = a.source === 'VECTOR_TILES' ? `names from ${a.vectorLayerId}` :
        a.source === 'PBF_URL' ? 'OSM extract (URL)' : 'OSM extract (upload)';
      const progress = a.preloadId && a.status === 'PENDING'
        ? '<span class="gc-progress">downloading extract (see Downloads)</span>'
        : a.progress
        ? `<span class="gc-progress">${escapeHtml(a.progress.phase)}${a.progress.total ? ` ${Math.round((100 * a.progress.done) / a.progress.total)}%` : ''}</span>`
        : '';
      const count = a.builtAt ? `${Number(a.featureCount).toLocaleString()} places` : '';
      const acl = (a.allowedUsers && a.allowedUsers.length) || (a.allowedGroups && a.allowedGroups.length) ? ' · restricted' : '';
      return `<div class="lm-layer-row gc-area" data-id="${escapeHtml(a.id)}">` +
        `<div class="lm-row-info"><span class="lm-row-name">${escapeHtml(a.name)} ` +
        `<span class="gc-status gc-status-${escapeHtml(a.status.toLowerCase())}">${escapeHtml(a.status)}</span> ${progress}</span>` +
        `<span class="lm-row-meta">${escapeHtml(source)}${count ? ' · ' + count : ''}${acl}</span>` +
        (a.error ? `<span class="lm-row-meta gc-area-error">${escapeHtml(a.error)}</span>` : '') +
        '</div><div class="lm-row-actions">' +
        (a.bbox ? '<button type="button" data-action="zoom">Zoom</button>' : '') +
        (a.source !== 'PBF_UPLOAD' ? '<button type="button" data-action="build">Rebuild</button>' : '') +
        '<button type="button" class="btn-danger" data-action="delete">Delete</button>' +
        '</div></div>';
    })
    .join('');
  geocoder.areas = Object.fromEntries(areas.map((a) => [a.id, a]));
}

async function onAreaAction(e) {
  const btn = e.target.closest('button[data-action]');
  if (!btn) return;
  const id = btn.closest('.gc-area').dataset.id;
  const area = (geocoder.areas || {})[id];
  if (btn.dataset.action === 'zoom' && area && area.bbox) {
    const b = area.bbox;
    map.getView().fit(ol.proj.transformExtent([b.west, b.south, b.east, b.north], 'EPSG:4326', 'EPSG:3857'), { duration: 500 });
    return;
  }
  if (btn.dataset.action === 'delete') {
    if (btn.dataset.confirm !== 'yes') {
      btn.dataset.confirm = 'yes';
      btn.textContent = 'Confirm delete';
      return;
    }
    const resp = await authFetch(apiPath(`/geocoder/areas/${encodeURIComponent(id)}`), { method: 'DELETE' });
    showToast(resp.ok ? 'Geocoder area deleted' : `Delete failed (${resp.status})`, resp.ok ? 'success' : 'error');
  } else if (btn.dataset.action === 'build') {
    const resp = await authFetch(apiPath(`/geocoder/areas/${encodeURIComponent(id)}/build`), { method: 'POST' });
    showToast(resp.ok ? 'Rebuilding' : await errorText(resp), resp.ok ? 'success' : 'error');
  }
  loadAreas();
  refreshGeocoderAvailability();
}

async function addArea() {
  const source = gcSource.value;
  const extent = ol.proj.transformExtent(map.getView().calculateExtent(map.getSize()), 'EPSG:3857', 'EPSG:4326');
  const bbox = {
    west: Math.max(-180, extent[0]), south: Math.max(-85, extent[1]),
    east: Math.min(180, extent[2]), north: Math.min(85, extent[3]),
  };
  const body = { name: gcName.value.trim() || null, source };
  if (source === 'VECTOR_TILES') {
    if (!gcLayer.value) {
      showToast('No vector layer to read names from', 'warning');
      return;
    }
    body.vectorLayerId = gcLayer.value;
    body.bbox = bbox;
  } else if (source === 'PBF_URL') {
    if (!gcUrl.value.trim()) {
      showToast('Enter the URL of an .osm.pbf extract', 'warning');
      return;
    }
    body.pbfUrl = gcUrl.value.trim();
    body.bbox = bbox;
  } else if (!gcFile.files.length) {
    showToast('Choose an .osm.pbf file', 'warning');
    return;
  }
  gcAddBtn.disabled = true;
  try {
    const resp = await authFetch(apiPath('/geocoder/areas'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
    if (!resp.ok) {
      showToast(await errorText(resp), 'error');
      return;
    }
    const area = await resp.json();
    if (source === 'PBF_UPLOAD') {
      const form = new FormData();
      form.append('file', gcFile.files[0]);
      const up = await authFetch(apiPath(`/geocoder/areas/${encodeURIComponent(area.id)}/upload`), { method: 'POST', body: form });
      if (!up.ok) showToast(await errorText(up), 'error');
    }
    if (area.preloadId) {
      showToast('Downloading the extract; indexing starts when it finishes', 'success');
      if (typeof openDownloadsPanel === 'function') openDownloadsPanel();
    } else {
      showToast('Geocoder area added; building', 'success');
    }
    gcName.value = '';
    gcUrl.value = '';
    gcFile.value = '';
  } finally {
    gcAddBtn.disabled = false;
    loadAreas();
  }
}

async function errorText(resp) {
  try {
    const body = await resp.json();
    return body.error || `Request failed (${resp.status})`;
  } catch (e) {
    return `Request failed (${resp.status})`;
  }
}
