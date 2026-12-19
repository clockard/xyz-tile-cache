'use strict';
// The toolbar Elevation picker and the height-under-cursor readout.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Elevation under the cursor ────────────────────────────────────────────────

const ELEVATION_CHOICE_STORAGE_KEY = 'xyz-tile-cache.elevation-layer';
let elevationTimer = null;
let elevationAbort = null;
let elevationSeq = 0;
let elevationSelect, elevationSelectLabel, elevationReadout;

/** Binds the Elevation picker and reads heights under the pointer. Needs the map. */
function initElevation() {
  elevationSelect = document.getElementById('elevation-select');
  elevationSelectLabel = document.getElementById('elevation-select-label');
  elevationReadout = document.getElementById('elevation-readout');
  elevationSelect.addEventListener('change', () => {
    localStorage.setItem(ELEVATION_CHOICE_STORAGE_KEY, elevationSelect.value);
    hideElevationReadout();
  });
  map.on('pointermove', onElevationPointer);
  map.getViewport().addEventListener('mouseleave', hideElevationReadout);
}

/** Lists the DEM layers in the toolbar's Elevation picker; hidden when there are none. */
function refreshElevationSelect() {
  const dems = Object.values(layerMap)
    .filter(isDemLayer)
    .sort((a, b) => (a.name || a.id || '').localeCompare(b.name || b.id || '', undefined, { sensitivity: 'base' }));
  const show = dems.length > 0;
  elevationSelect.classList.toggle('hidden', !show);
  elevationSelectLabel.classList.toggle('hidden', !show);
  const saved = localStorage.getItem(ELEVATION_CHOICE_STORAGE_KEY) || '';
  elevationSelect.replaceChildren(
    new Option('Off', ''),
    ...dems.map((l) => new Option(l.name || l.id, l.id || l.name))
  );
  elevationSelect.value = dems.some((l) => (l.id || l.name) === saved) ? saved : '';
  if (!elevationSelect.value) hideElevationReadout();
}

function onElevationPointer(evt) {
  if (evt.dragging) return;
  const [lng, lat] = ol.proj.toLonLat(evt.coordinate);
  scheduleElevationLookup(lat, lng);
}

/**
 * Shows the Elevation picker's height at lat/lng once the pointer settles. `extra` is appended to
 * the readout (the 3D view passes the height its renderer drew there, for comparison).
 */
function scheduleElevationLookup(lat, lng, extra = '') {
  const id = elevationSelect && elevationSelect.value;
  if (!id) return;
  clearTimeout(elevationTimer);
  // Ask once the pointer settles rather than on every pixel of movement.
  elevationTimer = setTimeout(() => fetchElevation(id, lat, wrapLongitude(lng), extra), 120);
}

function wrapLongitude(lng) {
  return ((((lng + 180) % 360) + 360) % 360) - 180;
}

async function fetchElevation(id, lat, lng, extra = '') {
  if (elevationAbort) elevationAbort.abort();
  elevationAbort = new AbortController();
  const seq = ++elevationSeq;
  const clampedLat = Math.max(-85.05, Math.min(85.05, lat));
  const location = `${clampedLat.toFixed(6)},${lng.toFixed(6)}`;
  try {
    // The OpenTopoData API has its own error format, so not api().
    const resp = await authFetch(
      apiPath(`/v1/${encodeURIComponent(id)}?locations=${encodeURIComponent(location)}`),
      { signal: elevationAbort.signal }
    );
    if (seq !== elevationSeq) return;
    if (!resp.ok) {
      showElevationReadout('Elevation unavailable', clampedLat, lng);
      return;
    }
    const doc = await resp.json();
    if (seq !== elevationSeq) return;
    const result = doc.results && doc.results[0];
    const h = result ? result.elevation : null;
    showElevationReadout((h == null ? 'No data' : formatHeight(h)) + extra, clampedLat, lng);
  } catch (e) {
    if (e.name !== 'AbortError' && seq === elevationSeq) {
      showElevationReadout('Elevation unavailable', clampedLat, lng);
    }
  }
}

function formatHeight(h) {
  return `${h.toLocaleString(undefined, { minimumFractionDigits: 1, maximumFractionDigits: 1 })} m`;
}

function showElevationReadout(text, lat, lng) {
  if (!elevationReadout || !elevationSelect.value) return;
  elevationReadout.textContent = `${text} \u00b7 ${lat.toFixed(5)}, ${lng.toFixed(5)}`;
  elevationReadout.classList.remove('hidden');
}

function hideElevationReadout() {
  clearTimeout(elevationTimer);
  if (elevationAbort) elevationAbort.abort();
  elevationSeq++;
  if (elevationReadout) elevationReadout.classList.add('hidden');
}
