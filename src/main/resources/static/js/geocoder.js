'use strict';

// Place search (/nominatim/search), "What's here?" on right-click (/nominatim/reverse) and the
// geocoder areas section of the layer manager (/geocoder/areas). Uses js/*.js globals: map,
// api, apiJson, authFetch, apiPath, escapeHtml, showToast, isAdmin, layerMap, isPmtilesLayer, isRawDataLayer,
// isDemLayer, view3d, view3dExtent, view3dShowPlace, view3dMarkPlace, cameraFrom3d. Searches run on Enter only: Nominatim's usage policy forbids search-as-you-type
// against its servers, and a local miss may be forwarded there.

const geocoder = {
  available: false,
  place: null, // { lon, lat, html } of the marked place and its popup; the 3D view shows it too
  resultsLayer: null,
  resultsSource: null,
  popup: null,
  areasTimer: null,
  reverseSeq: 0,
};

let gcField, gcInput, gcResults;
let gcSection, gcList, gcSource, gcLayer, gcUrl, gcFile, gcName, gcAddBtn, gcHint;
let gcPreloadRow, gcPreloadCheck, gcPreloadLayer;

/** Binds place search, "What's here?" and the layer manager's geocoder section. Needs the map. */
function initGeocoder() {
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
  gcLayer.addEventListener('change', schedulePreview);
  gcUrl.addEventListener('input', schedulePreview);
  gcAddBtn.addEventListener('click', addArea);
  gcList.addEventListener('click', onAreaAction);

  initMapParts();
  map.on('moveend', schedulePreview);
  loadSources();
  refreshGeocoderAvailability();
}

/** Called by applyAuthUiState (js/auth.js) on login and logout: what the caller can search may change. */
function geocoderOnAuthChange() {
  if (gcField) refreshGeocoderAvailability();
}

async function refreshGeocoderAvailability() {
  try {
    // Nominatim answers in its own format, not {"error": ...}: these calls do not go through api().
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
  // Prefer what is in view, without hiding the rest.
  params.set('viewbox', viewExtent().map((v) => v.toFixed(5)).join(','));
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

/** [west, south, east, north] in degrees of what the map shows: the 3D view's while it is on. */
function viewExtent() {
  if (view3d.active) return view3dExtent();
  return ol.proj.transformExtent(map.getView().calculateExtent(map.getSize()), 'EPSG:3857', 'EPSG:4326');
}

function showResult(r) {
  if (!r) return;
  gcResults.classList.add('hidden');
  const lon = parseFloat(r.lon);
  const lat = parseFloat(r.lat);
  const view = map.getView();
  const bb = (r.boundingbox || []).map(parseFloat);
  const hasBox = bb.length === 4 && bb.every(Number.isFinite) && (bb[1] - bb[0] > 1e-4 || bb[3] - bb[2] > 1e-4);
  const extent = hasBox ? ol.proj.transformExtent([bb[2], bb[0], bb[3], bb[1]], 'EPSG:4326', 'EPSG:3857') : null;
  if (view3d.active) {
    // The 2D map is hidden and has no size to fit into: the 3D camera goes there.
    view3dShowPlace(lon, lat, extent);
  } else if (extent) {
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
  const html =
    '<button class="geocode-popup-close" type="button" aria-label="Close">&times;</button>' +
    `<div class="geocode-popup-title">${escapeHtml(title)}</div>` +
    (detail ? `<div class="geocode-popup-detail">${escapeHtml(detail)}</div>` : '') +
    `<div class="geocode-popup-coords">${lat.toFixed(5)}, ${lon.toFixed(5)}</div>`;
  el.innerHTML = html;
  geocoder.place = { lon, lat, html };
  // One popup at a time: on the 2D map, or drawn by the 3D view while that is on.
  geocoder.popup.setPosition(view3d.active ? undefined : ol.proj.fromLonLat([lon, lat]));
  view3dMarkPlace();
}

/** Puts the popup of the marked place back on the 2D map; the 3D view calls it when it closes. */
function geocoderShowPlaceIn2d() {
  const place = geocoder.place;
  if (place) geocoder.popup.setPosition(ol.proj.fromLonLat([place.lon, place.lat]));
}

function hidePopup() {
  geocoder.popup.setPosition(undefined);
  geocoder.resultsSource.clear();
  geocoder.place = null;
  view3dMarkPlace();
}

async function whatsHere(lon, lat) {
  const seq = ++geocoder.reverseSeq;
  markPlace(lon, lat);
  showPopup(lon, lat, null, 'Looking up…');
  const viewZoom = view3d.active ? cameraFrom3d().zoom : map.getView().getZoom();
  const zoom = Math.max(3, Math.min(18, Math.round(viewZoom) || 3));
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

/** Layers the server will read tiles from (the source whose input is a layer). */
function isGeocodableLayer(layer) {
  const tiles = Object.values(geocoder.sources || {}).find((src) => src.inputs.includes('layer'));
  return !!layer && !!tiles && tiles.layers.includes(layer.id);
}

/** Called by js/preload.js when the preload layer selection changes. */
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

/** The vector layer whose names the preload dialog asks to make searchable, or null. */
function geocoderPreloadLayer(selectedKeys) {
  if (!gcPreloadRow || gcPreloadRow.classList.contains('hidden') || !gcPreloadCheck.checked) return null;
  const layerId = gcPreloadLayer.value;
  return layerId && selectedKeys.includes(layerId) ? layerId : null;
}

/**
 * Creates the geocoder area of a preload that was just started: it takes the preload's name, bbox
 * and access list, and is built once the preload is done. Returns null, or why it was not created
 * (the preload carries on either way).
 */
async function geocoderCreateForPreload(preloadId, vectorLayerId) {
  try {
    await api('/geocoder/areas', {
      json: { source: 'VECTOR_TILES', vectorLayerId, preloadId },
      what: 'Place search'
    });
    return null;
  } catch (e) {
    return e.message;
  }
}

// ── Layer manager: geocoder areas ───────────────────────────────────────────

/** Called by js/layer-manager.js when the layer manager opens. */
async function geocoderOnLayerManagerOpen() {
  if (!gcSection) return;
  gcSection.classList.toggle('hidden', !isAdmin());
  if (!isAdmin()) return;
  await loadSources();
  updateAddForm();
  loadAreas();
}

/** The server's sources (GET /geocoder/sources): the form is built from them, not hard-coded. */
async function loadSources() {
  try {
    geocoder.sources = Object.fromEntries((await apiJson('/geocoder/sources')).map((src) => [src.id, src]));
  } catch (e) {
    geocoder.sources = {};
  }
  const previous = gcSource.value;
  gcSource.innerHTML = Object.values(geocoder.sources)
    .map((src) => `<option value="${escapeHtml(src.id)}">${escapeHtml(src.label)}</option>`)
    .join('');
  if (geocoder.sources[previous]) gcSource.value = previous;
}

function currentSource() {
  return (geocoder.sources || {})[gcSource.value] || { inputs: [], layers: [] };
}

function viewBbox() {
  const extent = viewExtent();
  return {
    west: Math.max(-180, extent[0]), south: Math.max(-85, extent[1]),
    east: Math.min(180, extent[2]), north: Math.min(85, extent[3]),
  };
}

/** The create request the form describes (without the file, which is uploaded afterwards). */
function areaRequest() {
  const src = currentSource();
  const body = { name: gcName.value.trim() || null, source: gcSource.value };
  if (src.inputs.includes('bbox')) body.bbox = viewBbox();
  if (src.inputs.includes('layer')) body.vectorLayerId = gcLayer.value || null;
  if (src.inputs.includes('url')) body.pbfUrl = gcUrl.value.trim() || null;
  return body;
}

function updateAddForm() {
  const src = currentSource();
  gcLayer.classList.toggle('hidden', !src.inputs.includes('layer'));
  gcUrl.classList.toggle('hidden', !src.inputs.includes('url'));
  gcFile.classList.toggle('hidden', !src.inputs.includes('file'));
  if (src.inputs.includes('layer')) {
    const previous = gcLayer.value;
    gcLayer.innerHTML = (src.layers || [])
      .map((k) => `<option value="${escapeHtml(k)}">${escapeHtml((layerMap[k] || {}).name || k)}</option>`)
      .join('');
    if ((src.layers || []).includes(previous)) gcLayer.value = previous;
  }
  schedulePreview();
}

/** Asks the server what adding the area would do; its words become the hint and the button. */
function schedulePreview() {
  clearTimeout(geocoder.previewTimer);
  geocoder.previewTimer = setTimeout(preview, 300);
}

async function preview() {
  if (!gcSection || gcSection.classList.contains('hidden') || !gcSource.value) return;
  const seq = (geocoder.previewSeq = (geocoder.previewSeq || 0) + 1);
  try {
    const p = await apiJson('/geocoder/areas/preview', { json: areaRequest() });
    if (seq !== geocoder.previewSeq) return;
    gcHint.classList.toggle('gc-hint-error', !!p.error);
    gcHint.textContent = p.error
      ? p.error
      : [p.description, ...(p.warnings || [])].filter(Boolean).join(' ');
    gcAddBtn.textContent = '+ ' + (p.action || 'Add Area');
  } catch (e) {
    // Leave the last hint; creating the area reports any problem.
  }
}

async function loadAreas() {
  clearTimeout(geocoder.areasTimer);
  try {
    const areas = await apiJson('/geocoder/areas');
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
      const src = (geocoder.sources || {})[a.source] || { label: a.source, rebuildable: true };
      const source = src.label + (a.vectorLayerId ? ` (${a.vectorLayerId})` : '');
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
        (src.rebuildable ? '<button type="button" data-action="build">Rebuild</button>' : '') +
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
    try {
      await api(`/geocoder/areas/${encodeURIComponent(id)}`, { method: 'DELETE', what: 'Delete' });
      showToast('Geocoder area deleted', 'success');
    } catch (err) {
      showToast(err.message, 'error');
    }
  } else if (btn.dataset.action === 'build') {
    try {
      await api(`/geocoder/areas/${encodeURIComponent(id)}/build`, { method: 'POST', what: 'Rebuild' });
      showToast('Rebuilding', 'success');
    } catch (err) {
      showToast(err.message, 'error');
    }
  }
  loadAreas();
  refreshGeocoderAvailability();
}

async function addArea() {
  const src = currentSource();
  if (src.inputs.includes('file') && !gcFile.files.length) {
    showToast('Choose an .osm.pbf file', 'warning');
    return;
  }
  gcAddBtn.disabled = true;
  try {
    const area = await apiJson('/geocoder/areas', { json: areaRequest(), what: 'Adding the area' });
    if (src.inputs.includes('file')) {
      const form = new FormData();
      form.append('file', gcFile.files[0]);
      try {
        await api(`/geocoder/areas/${encodeURIComponent(area.id)}/upload`, { method: 'POST', body: form, what: 'Upload' });
      } catch (e) {
        // The area was made for this file: without it, it would sit in the list as PENDING forever.
        await api(`/geocoder/areas/${encodeURIComponent(area.id)}`, { method: 'DELETE', what: 'Delete' }).catch(() => {});
        throw e;
      }
    }
    if (area.preloadId) {
      showToast('Downloading the data; indexing starts when it finishes', 'success');
      openDownloadsPanel();
    } else {
      showToast('Geocoder area added; building', 'success');
    }
    gcName.value = '';
    gcUrl.value = '';
    gcFile.value = '';
  } catch (e) {
    showToast(e.message, 'error');
  } finally {
    gcAddBtn.disabled = false;
    loadAreas();
  }
}

