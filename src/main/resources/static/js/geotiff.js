'use strict';
// GeoTIFF upload.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── GeoTIFF upload ────────────────────────────────────────────────────────────

let geoTiffOverlay, geoTiffIdInput, geoTiffDisplayNameInput, geoTiffFileInput, geoTiffStatus;
let geoTiffAllowedUsers, geoTiffAllowedGroups, geoTiffKind, geoTiffEncoding, geoTiffEncodingRow;

/** Binds the Upload GeoTIFF button and its dialog. */
function initGeoTiff() {
  geoTiffOverlay = document.getElementById('geotiff-overlay');
  geoTiffIdInput = document.getElementById('geotiff-id-input');
  geoTiffDisplayNameInput = document.getElementById('geotiff-display-name-input');
  geoTiffFileInput = document.getElementById('geotiff-file-input');
  geoTiffStatus = document.getElementById('geotiff-status');
  geoTiffAllowedUsers = document.getElementById('geotiff-allowed-users');
  geoTiffAllowedGroups = document.getElementById('geotiff-allowed-groups');
  geoTiffKind = document.getElementById('geotiff-kind');
  geoTiffEncoding = document.getElementById('geotiff-encoding');
  geoTiffEncodingRow = document.getElementById('geotiff-encoding-row');

  document.getElementById('upload-geotiff-btn').addEventListener('click', showGeoTiffModal);
  // The encoding only matters for elevation; with auto-detect it applies if the file is a DEM.
  geoTiffKind.addEventListener('change', () => {
    geoTiffEncodingRow.classList.toggle('hidden', geoTiffKind.value === 'false');
  });
  document.getElementById('submit-geotiff').addEventListener('click', submitGeoTiff);
  document.getElementById('cancel-geotiff').addEventListener('click', hideGeoTiffModal);
  geoTiffOverlay.addEventListener('click', (e) => {
    if (e.target === geoTiffOverlay) hideGeoTiffModal();
  });
}

function showGeoTiffModal() {
  geoTiffIdInput.value = '';
  geoTiffDisplayNameInput.value = '';
  geoTiffFileInput.value = '';
  geoTiffStatus.textContent = '';
  geoTiffAllowedUsers.value = '';
  geoTiffAllowedGroups.value = '';
  geoTiffKind.value = 'auto';
  geoTiffEncoding.value = 'terrarium';
  geoTiffEncodingRow.classList.remove('hidden');
  geoTiffOverlay.classList.remove('hidden');
}

function hideGeoTiffModal() {
  geoTiffOverlay.classList.add('hidden');
}

async function submitGeoTiff() {
  if (!isLoggedIn()) {
    geoTiffStatus.textContent = 'Login required.';
    return;
  }
  const id = geoTiffIdInput.value.trim();
  const name = geoTiffDisplayNameInput.value.trim() || id;
  const file = geoTiffFileInput.files[0];

  if (!id) {
    geoTiffStatus.textContent = 'Layer ID is required.';
    return;
  }
  if (!file) {
    geoTiffStatus.textContent = 'Choose a GeoTIFF file.';
    return;
  }

  const fd = new FormData();
  fd.append('id', id);
  fd.append('name', name);
  fd.append('file', file);
  const users = geoTiffAllowedUsers.value.trim();
  const groups = geoTiffAllowedGroups.value.trim();
  if (users) fd.append('allowedUsers', users);
  if (groups) fd.append('allowedGroups', groups);
  // auto: the server decides from the file (one band of heights = DEM); see DemDetector.
  fd.append('elevation', geoTiffKind.value);
  if (geoTiffKind.value !== 'false') fd.append('encoding', geoTiffEncoding.value);

  geoTiffStatus.textContent = 'Uploading and tiling — this may take a while…';
  const submitBtn = document.getElementById('submit-geotiff');
  submitBtn.disabled = true;

  try {
    const resp = await api('/layers/geotiff', { method: 'POST', body: fd, what: 'Upload' });
    const layer = await resp.json();
    const layerKey = layer.id || layer.name;
    hideGeoTiffModal();
    // "elevation; single-band Float32, ~788 to 1501" -> say what it became and why.
    const detected = (resp.headers.get('X-GeoTIFF-Detected') || '').split('; ');
    const kind = isDemLayer(layer) ? 'elevation' : 'imagery';
    const why = detected[1] && detected[1] !== 'requested' ? ` \u2014 detected: ${detected[1]}` : '';
    showToast(`Layer '${layer.name || layerKey}' created as ${kind}, max zoom ${layer.maxZoom}${why}`, 'success');
    if (isDemLayer(layer)) {
      // Elevation is data, not a picture: offer it in the Elevation picker, not as a base map.
      layerMap[layerKey] = layer;
      localStorage.setItem(ELEVATION_CHOICE_STORAGE_KEY, layerKey);
      refreshElevationSelect();
    } else {
      addLayerToSelect(layer);
      switchLayer(layerKey);
      layerSelect.value = layerKey;
    }
    await loadStats();
  } catch (e) {
    geoTiffStatus.textContent = e.message;
  } finally {
    submitBtn.disabled = false;
  }
}

function addLayerToSelect(layer) {
  const key = layer.id || layer.name;
  layerMap[key] = layer;
  const opt = document.createElement('option');
  opt.value = key;
  opt.textContent = layer.name || key;
  layerSelect.appendChild(opt);
}
