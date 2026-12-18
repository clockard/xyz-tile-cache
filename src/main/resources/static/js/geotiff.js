'use strict';
// GeoTIFF upload.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── GeoTIFF upload ────────────────────────────────────────────────────────────

function showGeoTiffModal() {
  geoTiffNameInput.value = '';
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
  const name = geoTiffNameInput.value.trim();
  const file = geoTiffFileInput.files[0];

  if (!name) {
    geoTiffStatus.textContent = 'Layer name is required.';
    return;
  }
  if (!file) {
    geoTiffStatus.textContent = 'Choose a GeoTIFF file.';
    return;
  }

  const fd = new FormData();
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
    const resp = await authFetch(apiPath('/layers/geotiff'), {
      method: 'POST',
      body: fd
    });
    if (resp.status === 201) {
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
      return;
    }
    const text = await serverMessage(resp);
    if (resp.status === 401 || resp.status === 403) {
      geoTiffStatus.textContent = 'Login required.';
    } else if (resp.status === 409) {
      geoTiffStatus.textContent = text || 'Layer already exists.';
    } else if (resp.status === 422) {
      geoTiffStatus.textContent = text || 'Tiling failed.';
    } else {
      geoTiffStatus.textContent = `Upload failed (${resp.status}): ${text}`;
    }
  } catch (e) {
    geoTiffStatus.textContent = 'Network error during upload.';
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
