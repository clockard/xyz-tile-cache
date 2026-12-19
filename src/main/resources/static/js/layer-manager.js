'use strict';
// The layer manager: list, form, STYLE source and style-layer pickers.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Layer manager ─────────────────────────────────────────────────────────────

/** Source types that carry a LayerPolicy (they fetch tiles from an upstream). */
const POLICY_TYPES = ['XYZ', 'WMTS_REST', 'WMTS_KVP', 'WMS', 'STYLE'];

let layerManagerOverlay, layerManagerTitle, lmListView, lmLayerList, lmFormView;
let lfId, lfName, lfSourceType, lfUrl, lfUrlRow, lfWmtsSection;
let lfWmtsLayer, lfWmtsMatrix, lfWmtsStyle, lfWmtsFormat, lfWmtsTime;
let lfPmtilesSection, lfPmtilesFiles, lfPmtilesHint;
let lfWmsSection, lfWmsLayers, lfWmsStyles, lfWmsFormat, lfWmsVersion;
let lfWmsTileSize, lfWmsTransparent, lfWmsTime;
let lfAttribution, lfMaxZoom, lfExpiration, lfAllowedUsers, lfAllowedGroups;
let lfEncoding, lfEncodingRow, lfSourceResRow, lfSourceResMin, lfSourceResMax;
let lfPolicySection, lfMaxRps, lfMaxConcurrent, lfCacheQuota, lfPreloadAllowed;
let lfStyleSection, lfFormat, lfTileSize, lfHidpi, lfStyleSources, lfStyles;
let lfStyleLayersRow, lfStyleLayers, lfStyleLayerFilter;

// The style whose sources the form lists: { url, sources } once loaded, null otherwise.
let stylePreview = null;
let stylePreviewTimer = null;
let stylePreviewSeq = 0;
// URL being read and the sources to show unticked once it arrives (survives re-renders).
let stylePreviewPendingUrl = null;
let stylePreviewExcluded = [];
let stylePreviewExcludedLayers = [];

/** Id of the layer the form edits; null while adding one. */
let editingLayerName = null;
/** Layer id showing the inline "delete?" row. */
let lmDeleteConfirm = null;
/** Layer id showing the inline "clear cached tiles?" row. */
let lmClearConfirm = null;

/** Binds the Manage Layers button, the layer list and the layer form. */
function initLayerManager() {
  const byId = (id) => document.getElementById(id);
  layerManagerOverlay = byId('layer-manager-overlay');
  layerManagerTitle = byId('layer-manager-title');
  lmListView = byId('lm-list-view');
  lmLayerList = byId('lm-layer-list');
  lmFormView = byId('lm-form-view');
  lfId = byId('lf-id');
  lfName = byId('lf-name');
  lfSourceType = byId('lf-source-type');
  lfUrl = byId('lf-url');
  lfUrlRow = byId('lf-url-row');
  lfWmtsSection = byId('lf-wmts-section');
  lfWmtsLayer = byId('lf-wmts-layer');
  lfWmtsMatrix = byId('lf-wmts-matrix');
  lfWmtsStyle = byId('lf-wmts-style');
  lfWmtsFormat = byId('lf-wmts-format');
  lfWmtsTime = byId('lf-wmts-time');
  lfPmtilesSection = byId('lf-pmtiles-section');
  lfPmtilesFiles = byId('lf-pmtiles-files');
  lfPmtilesHint = byId('lf-pmtiles-hint');
  lfWmsSection = byId('lf-wms-section');
  lfWmsLayers = byId('lf-wms-layers');
  lfWmsStyles = byId('lf-wms-styles');
  lfWmsFormat = byId('lf-wms-format');
  lfWmsVersion = byId('lf-wms-version');
  lfWmsTileSize = byId('lf-wms-tile-size');
  lfWmsTransparent = byId('lf-wms-transparent');
  lfWmsTime = byId('lf-wms-time');
  lfAttribution = byId('lf-attribution');
  lfMaxZoom = byId('lf-max-zoom');
  lfEncoding = byId('lf-encoding');
  lfEncodingRow = byId('lf-encoding-row');
  lfSourceResRow = byId('lf-source-res-row');
  lfSourceResMin = byId('lf-source-res-min');
  lfSourceResMax = byId('lf-source-res-max');
  lfExpiration = byId('lf-expiration');
  lfPolicySection = byId('lf-policy-section');
  lfMaxRps = byId('lf-max-rps');
  lfMaxConcurrent = byId('lf-max-concurrent');
  lfCacheQuota = byId('lf-cache-quota');
  lfPreloadAllowed = byId('lf-preload-allowed');
  lfAllowedUsers = byId('lf-allowed-users');
  lfAllowedGroups = byId('lf-allowed-groups');
  lfStyleSection = byId('lf-style-section');
  lfFormat = byId('lf-format');
  lfTileSize = byId('lf-tile-size');
  lfHidpi = byId('lf-hidpi');
  lfStyleSources = byId('lf-style-sources');
  lfStyles = byId('lf-styles');
  lfStyleLayersRow = byId('lf-style-layers-row');
  lfStyleLayers = byId('lf-style-layers');
  lfStyleLayerFilter = byId('lf-style-layer-filter');

  byId('manage-layers-btn').addEventListener('click', showLayerManager);
  byId('close-layer-manager').addEventListener('click', hideLayerManager);
  byId('lm-add-btn').addEventListener('click', showAddLayerForm);
  byId('lm-done-btn').addEventListener('click', hideLayerManager);
  byId('lm-save-btn').addEventListener('click', saveLayer);
  byId('lm-back-btn').addEventListener('click', () => showLayerManagerView('list'));
  layerManagerOverlay.addEventListener('click', (e) => {
    if (e.target === layerManagerOverlay) hideLayerManager();
  });
  lfSourceType.addEventListener('change', onSourceTypeChange);
  lfEncoding.addEventListener('change', updateSourceResolutionRow);
  // A STYLE layer's sources are listed as soon as its style URL is known.
  lfUrl.addEventListener('input', () => scheduleStylePreview());
  lfUrl.addEventListener('change', () => scheduleStylePreview(0));
  // Unticking a source greys out its style layers (they go with it).
  lfStyleSources.addEventListener('change', () => {
    if (stylePreview) renderStyleLayers(new Set(currentlyExcludedLayers()));
  });
  lfStyleLayerFilter.addEventListener('input', applyStyleLayerFilter);
  lfStyleLayers.addEventListener('click', onStyleLayerGroupAction);
}

/** True while the layer manager shows its list (not the form). */
function isLayerListShowing() {
  return !layerManagerOverlay.classList.contains('hidden') && !lmListView.classList.contains('hidden');
}

function showLayerManager() {
  lmDeleteConfirm = null;
  renderLayerManagerList();
  layerManagerOverlay.classList.remove('hidden');
  geocoderOnLayerManagerOpen();
  // Paint with what we have, then repaint when fresh figures land rather than blocking the open.
  loadStats();
}

function hideLayerManager() {
  layerManagerOverlay.classList.add('hidden');
  editingLayerName = null;
  lmDeleteConfirm = null;
  lmClearConfirm = null;
}

function showLayerManagerView(view) {
  lmListView.classList.toggle('hidden', view !== 'list');
  lmFormView.classList.toggle('hidden', view !== 'form');
  layerManagerTitle.textContent =
    view === 'list' ? 'Manage Layers' : (editingLayerName ? 'Edit Layer' : 'Add Layer');
}

function renderLayerManagerList() {
  showLayerManagerView('list');
  const layers = Object.values(layerMap);
  if (layers.length === 0) {
    lmLayerList.innerHTML = '<div class="empty-state">No layers configured</div>';
    return;
  }
  lmLayerList.innerHTML = layers.map((layer) => {
    const layerId = layer.id || layer.name;
    const displayName = layer.name || layerId;
    const isPublic =
      (!layer.allowedUsers || layer.allowedUsers.length === 0) &&
      (!layer.allowedGroups || layer.allowedGroups.length === 0);
    const access = isPublic ? 'Public' : 'Restricted';
    if (lmDeleteConfirm === layerId) {
      return `<div class="lm-layer-row" data-name="${escapeHtml(layerId)}">
        <span class="lm-confirm-text">Delete &ldquo;${escapeHtml(displayName)}&rdquo;?</span>
        <div class="lm-row-actions">
          <button class="btn-danger lm-confirm-del">Delete</button>
          <button class="lm-cancel-del">Cancel</button>
        </div>
      </div>`;
    }
    if (lmClearConfirm === layerId) {
      return `<div class="lm-layer-row" data-name="${escapeHtml(layerId)}">
        <span class="lm-confirm-text">Clear cached tiles of &ldquo;${escapeHtml(displayName)}&rdquo;?</span>
        <div class="lm-row-actions">
          <button class="btn-danger lm-confirm-clear" data-scope="all" title="Delete every cached tile of this layer">All</button>
          <button class="btn-danger lm-confirm-clear" data-scope="view" title="Delete the cached tiles in the current map view">In view</button>
          <button class="lm-cancel-clear">Cancel</button>
        </div>
      </div>`;
    }
    const encoding = demEncodingOf(layer);
    const sourceRes = sourceResolutionOf(layer);
    const resText = sourceRes ? ` ${escapeHtml(formatResolutionRange(sourceRes))}` : '';
    const demMeta = encoding ? ` &bull; <span class="lm-dem-badge">DEM ${escapeHtml(encoding)}${resText}</span>` : '';
    const demLinks = encoding ? demUrlButtons(layerId) : '';
    const stats = layerStats(layerId);
    const quota = stats && stats.maxCacheBytes > 0 ? ` of ${escapeHtml(formatBytes(stats.maxCacheBytes))}` : '';
    const cached = stats
      ? `${formatCount(stats.cachedTiles)} tiles cached &bull; ${escapeHtml(formatBytes(stats.cachedBytes))}${quota} &bull; ${formatCount(stats.tilesServedByInstance)} served`
      : '<span class="lm-stat-empty">Cache size unavailable</span>';
    return `<div class="lm-layer-row" data-name="${escapeHtml(layerId)}">
      <div class="lm-row-info">
        <span class="lm-row-name">${escapeHtml(displayName)}</span>
        <span class="lm-row-meta">${escapeHtml(layerId)} &bull; ${escapeHtml(layer.sourceType || 'XYZ')} &bull; ${access}${demMeta}</span>
        <span class="lm-row-stats">${cached}</span>${demLinks}
      </div>
      <div class="lm-row-actions">
        <button class="lm-edit-btn">Edit</button>
        ${isClearableLayer(layer) ? '<button class="lm-clear-btn" title="Delete cached tiles; they are fetched again when needed">Clear cache</button>' : ''}
        <button class="lm-delete-btn">Delete</button>
      </div>
    </div>`;
  }).join('');

  lmLayerList.querySelectorAll('.lm-clear-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      lmClearConfirm = btn.closest('.lm-layer-row').dataset.name;
      lmDeleteConfirm = null;
      renderLayerManagerList();
    });
  });
  lmLayerList.querySelectorAll('.lm-confirm-clear').forEach((btn) => {
    btn.addEventListener('click', () =>
      executeClearCache(btn.closest('.lm-layer-row').dataset.name, btn.dataset.scope));
  });
  lmLayerList.querySelectorAll('.lm-cancel-clear').forEach((btn) => {
    btn.addEventListener('click', () => {
      lmClearConfirm = null;
      renderLayerManagerList();
    });
  });

  lmLayerList.querySelectorAll('.lm-copy-url').forEach((btn) => {
    btn.addEventListener('click', () => copyToClipboard(btn.dataset.url, `${btn.textContent} URL copied`));
  });
  lmLayerList.querySelectorAll('.lm-edit-btn').forEach((btn) => {
    btn.addEventListener('click', () => showEditLayerForm(btn.closest('.lm-layer-row').dataset.name));
  });
  lmLayerList.querySelectorAll('.lm-delete-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      lmDeleteConfirm = btn.closest('.lm-layer-row').dataset.name;
      lmClearConfirm = null;
      renderLayerManagerList();
    });
  });
  lmLayerList.querySelectorAll('.lm-confirm-del').forEach((btn) => {
    btn.addEventListener('click', () => executeDeleteLayer(btn.closest('.lm-layer-row').dataset.name));
  });
  lmLayerList.querySelectorAll('.lm-cancel-del').forEach((btn) => {
    btn.addEventListener('click', () => {
      lmDeleteConfirm = null;
      renderLayerManagerList();
    });
  });
}

/** Copy buttons for the URLs 3D and elevation clients need from a DEM layer. */
function demUrlButtons(layerId) {
  const id = encodeURIComponent(layerId);
  const base = window.location.origin + appBasePath();
  const urls = [
    ['TileJSON (MapLibre raster-dem)', `${base}/layers/${id}/tilejson`],
    ['Cesium terrain', `${base}/layers/${id}/terrain/`],
    ['Elevation API', `${base}/v1/${id}?locations=`]
  ];
  return `<span class="lm-row-urls">${urls
    .map(([label, url]) =>
      `<button type="button" class="lm-copy-url" data-url="${escapeHtml(url)}" title="Copy ${escapeHtml(url)}">${escapeHtml(label)}</button>`)
    .join('')}</span>`;
}

function showAddLayerForm() {
  editingLayerName = null;
  populateLayerForm(null);
  showLayerManagerView('form');
}

function showEditLayerForm(name) {
  editingLayerName = name;
  populateLayerForm(layerMap[name]);
  showLayerManagerView('form');
}

function populateLayerForm(layer) {
  const layerId = layer ? (layer.id || layer.name) : '';
  lfId.value = layerId;
  lfId.readOnly = !!layer;
  lfName.value = layer ? (layer.name || layerId) : '';
  lfSourceType.value = layer ? (layer.sourceType || 'XYZ') : 'XYZ';
  lfUrl.value = layer ? (layer.urlTemplate || '') : '';
  lfAttribution.value = layer ? (layer.attribution || '') : '';
  lfMaxZoom.value = layer != null && layer.maxZoom != null ? layer.maxZoom : 22;
  lfEncoding.value = demEncodingOf(layer) || '';
  const sourceRes = sourceResolutionOf(layer);
  lfSourceResMin.value = sourceRes ? sourceRes.min : '';
  lfSourceResMax.value = sourceRes ? sourceRes.max : '';
  lfExpiration.value = layer ? (layer.tileExpirationMinutes || 0) : 0;
  const policy = (layer && layer.policy) || {};
  lfMaxRps.value = policy.maxRequestsPerSecond ?? '';
  lfMaxConcurrent.value = policy.maxConcurrentRequests ?? '';
  lfCacheQuota.value =
    policy.maxCacheBytes == null ? '' : Math.round(policy.maxCacheBytes / (1024 * 1024));
  lfPreloadAllowed.checked = policy.preloadAllowed !== false;
  lfAllowedUsers.value = layer ? (layer.allowedUsers || []).join(', ') : '';
  lfAllowedGroups.value = layer ? (layer.allowedGroups || []).join(', ') : '';
  lfWmtsLayer.value = layer ? (layer.wmtsLayerName || '') : '';
  lfWmtsMatrix.value = layer ? (layer.wmtsTileMatrixSet || 'EPSG:3857') : 'EPSG:3857';
  lfWmtsStyle.value = layer ? (layer.wmtsStyle || 'default') : 'default';
  lfWmtsFormat.value = layer ? (layer.wmtsFormat || 'image/png') : 'image/png';
  lfWmtsTime.checked = layer ? (layer.wmtsTime || false) : false;
  lfWmsLayers.value = layer ? (layer.wmsLayers || '') : '';
  lfWmsStyles.value = layer ? (layer.wmsStyles || '') : '';
  lfWmsFormat.value = layer ? (layer.wmsFormat || 'image/png') : 'image/png';
  lfWmsVersion.value = layer ? (layer.wmsVersion || '1.3.0') : '1.3.0';
  lfWmsTileSize.value = layer && layer.wmsTileSize ? layer.wmsTileSize : 256;
  // Transparency defaults on: a WMS layer is most often an overlay.
  lfWmsTransparent.checked = layer ? layer.wmsTransparent !== false : true;
  lfWmsTime.checked = layer ? (layer.wmsTime || false) : false;
  lfFormat.value = layer && layer.format ? layer.format : 'png';
  lfTileSize.value = layer && layer.tileSize ? String(layer.tileSize) : '256';
  lfHidpi.checked = !!(layer && layer.scale > 1);
  lfStyles.value = layer && layer.styles
    ? Object.entries(layer.styles).map(([k, v]) => `${k} = ${v}`).join('\n')
    : '';
  stylePreview = null;
  stylePreviewPendingUrl = null;
  stylePreviewExcluded = [];
  stylePreviewExcludedLayers = [];
  lfStyleLayerFilter.value = '';
  if (isStyleLayer(layer) && layer.urlTemplate) {
    loadStylePreview(layer.urlTemplate, layer.excludedSources || [], layer.excludedLayers || []);
  } else {
    renderStyleSourcesHint('Enter the style URL to list its sources.');
  }
  // A file input keeps its selection across form opens; clearing it stops the previous layer's
  // archive being uploaded again to the next one.
  lfPmtilesFiles.value = '';
  onSourceTypeChange();
}

function onSourceTypeChange() {
  const type = lfSourceType.value;
  lfWmtsSection.classList.toggle('hidden', type !== 'WMTS_KVP');
  lfWmsSection.classList.toggle('hidden', type !== 'WMS');
  lfPmtilesSection.classList.toggle('hidden', type !== 'PMTILES');
  lfStyleSection.classList.toggle('hidden', type !== 'STYLE');
  if (type === 'STYLE' && !stylePreview) scheduleStylePreview(0);
  lfUrlRow.classList.toggle('hidden', type === 'LOCAL');
  lfEncodingRow.classList.toggle('hidden', !['XYZ', 'PMTILES', 'LOCAL'].includes(type));
  lfPolicySection.classList.toggle('hidden', !POLICY_TYPES.includes(type));
  updateSourceResolutionRow();
  document.getElementById('lf-url-label').textContent =
    type === 'STYLE' ? 'Style URL (style.json) *' : 'URL Template *';
  lfUrl.placeholder = type === 'PMTILES'
    ? '/path/to/tiles.pmtiles or https://example.com/tiles.pmtiles'
    : type === 'STYLE'
      ? 'https://tiles.openwaters.io/seascape/style.json'
      : 'https://tile.openstreetmap.org/{z}/{x}/{y}.png';
  if (type === 'PMTILES') {
    lfPmtilesHint.textContent = editingLayerName
      ? 'Archives you select are added to this layer. They must hold the same kind of tile as the'
        + ' ones already in it \u2014 put a raster archive in its own layer. MBTiles are converted'
        + ' to PMTiles on upload.'
      : 'Upload archives, or leave empty and point the URL Template at a file path or HTTPS URL.'
        + ' MBTiles are converted to PMTiles on upload. Max Zoom is taken from the archive.'
        + ' All archives in a layer must hold the same kind of tile \u2014 put a raster archive in'
        + ' its own layer.';
  }
}

/** The policy fields of the layer form; null when none is set (the server's default). */
function readPolicy() {
  const num = (el) => (el.value.trim() === '' ? null : Number(el.value));
  const quotaMb = num(lfCacheQuota);
  const policy = {
    preloadAllowed: lfPreloadAllowed.checked ? null : false,
    maxRequestsPerSecond: num(lfMaxRps) || null,
    maxConcurrentRequests: num(lfMaxConcurrent) || null,
    maxCacheBytes: quotaMb == null ? null : Math.round(quotaMb * 1024 * 1024),
  };
  return Object.values(policy).some((v) => v !== null) ? policy : null;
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

/** Files chosen in the PMTiles section, if any. */
function selectedPmtilesFiles() {
  if (lfSourceType.value !== 'PMTILES' || !lfPmtilesFiles || !lfPmtilesFiles.files) return [];
  return Array.from(lfPmtilesFiles.files);
}

function readLayerForm() {
  const id = lfId.value.trim();
  if (!id) {
    showToast('Layer ID is required', 'error');
    return null;
  }
  const name = lfName.value.trim() || id;
  const sourceType = lfSourceType.value;
  const urlTemplate = lfUrl.value.trim();
  // A PMTiles layer can be served entirely from uploaded archives, so it needs no source URL.
  const servedByUpload = sourceType === 'PMTILES' && selectedPmtilesFiles().length > 0;
  if (sourceType !== 'LOCAL' && !urlTemplate && !servedByUpload) {
    showToast(
      sourceType === 'PMTILES'
        ? 'Choose an archive to upload, or enter a URL Template'
        : 'URL Template is required',
      'error'
    );
    return null;
  }
  const layer = {
    id,
    name,
    sourceType,
    urlTemplate,
    attribution: lfAttribution.value.trim() || null,
    maxZoom: parseInt(lfMaxZoom.value, 10) || 22,
    tileExpirationMinutes: parseInt(lfExpiration.value, 10) || 0,
    allowedUsers: splitList(lfAllowedUsers.value),
    allowedGroups: splitList(lfAllowedGroups.value)
  };
  if (POLICY_TYPES.includes(sourceType)) {
    layer.policy = readPolicy();
  }
  // Keep TileJSON metadata the form does not edit (vector format, zoom range, DEM encoding):
  // dropping it would change how the layer's cached tiles are read.
  const existing = editingLayerName ? layerMap[editingLayerName] : null;
  if (sourceType === 'XYZ' && existing && existing.sourceInfo) {
    layer.sourceInfo = existing.sourceInfo;
  }
  // Elevation encoding: XYZ keeps it in sourceInfo (TileJSON metadata), LOCAL/PMTILES as a field.
  // The source resolution range goes alongside it (only meaningful for elevation layers).
  const encoding = lfEncoding.value || null;
  const sourceResolution = encoding ? readSourceResolution() : null;
  if (sourceResolution === undefined) return null;
  if (sourceType === 'XYZ') {
    const info = { ...(layer.sourceInfo || {}) };
    if (encoding) info.encoding = encoding; else delete info.encoding;
    if (sourceResolution) info.sourceResolution = sourceResolution; else delete info.sourceResolution;
    layer.sourceInfo = Object.keys(info).length ? info : null;
  } else if (sourceType === 'PMTILES' || sourceType === 'LOCAL') {
    layer.encoding = encoding;
    layer.sourceResolution = sourceResolution;
  }
  if (sourceType === 'STYLE') {
    layer.excludedSources = selectedExcludedSources(existing);
    layer.excludedLayers = selectedExcludedLayers(existing);
    layer.format = lfFormat.value;
    layer.tileSize = parseInt(lfTileSize.value, 10) || 256;
    layer.scale = lfHidpi.checked ? 2 : 1;
    const styles = parseNamedStyles(lfStyles.value);
    if (styles === null) return null;
    layer.styles = styles;
  }
  if (sourceType === 'WMTS_KVP') {
    layer.wmtsLayerName = lfWmtsLayer.value.trim();
    layer.wmtsTileMatrixSet = lfWmtsMatrix.value.trim() || 'EPSG:3857';
    layer.wmtsStyle = lfWmtsStyle.value.trim() || 'default';
    layer.wmtsFormat = lfWmtsFormat.value.trim() || 'image/png';
    layer.wmtsTime = lfWmtsTime.checked;
  }
  if (sourceType === 'WMS') {
    const wmsLayers = lfWmsLayers.value.trim();
    if (!wmsLayers) {
      showToast('WMS Layers is required', 'error');
      return null;
    }
    layer.wmsLayers = wmsLayers;
    // Sent as typed, including empty: a blank STYLES means "server default" to a WMS server.
    layer.wmsStyles = lfWmsStyles.value.trim();
    layer.wmsFormat = lfWmsFormat.value.trim() || 'image/png';
    layer.wmsVersion = lfWmsVersion.value;
    layer.wmsTileSize = parseInt(lfWmsTileSize.value, 10) || 256;
    layer.wmsTransparent = lfWmsTransparent.checked;
    layer.wmsTime = lfWmsTime.checked;
  }
  return layer;
}

/** `name = URL` lines → { name: URL }; null (after a toast) when a line is malformed. */
function parseNamedStyles(text) {
  const styles = {};
  for (const raw of text.split('\n')) {
    const line = raw.trim();
    if (!line) continue;
    const eq = line.indexOf('=');
    const name = eq > 0 ? line.slice(0, eq).trim() : '';
    const url = eq > 0 ? line.slice(eq + 1).trim() : '';
    if (!/^[a-z0-9][a-z0-9_-]{0,31}$/.test(name) || name === 'default' || !url) {
      showToast(`Named style "${line}": use name = URL (lowercase name, not "default")`, 'error');
      return null;
    }
    styles[name] = url;
  }
  return styles;
}

/** Uploads archives to /layers/{id}/pmtiles; throws an ApiError when refused. */
async function uploadPmtilesArchives(layerId, files) {
  const form = new FormData();
  files.forEach((f) => form.append('files', f));
  await api(`/layers/${encodeURIComponent(layerId)}/pmtiles`, { method: 'POST', body: form, what: 'Upload' });
}

/** Creates a PMTiles layer and its archives in one multipart request. */
async function createLayerFromUpload(layer, files) {
  const form = new FormData();
  files.forEach((f) => form.append('files', f));
  form.append('id', layer.id);
  form.append('name', layer.name);
  // maxZoom is deliberately not sent: the server reads how deep the archive actually goes from
  // its header, which beats the form's generic default. It stays editable afterwards.
  if (layer.attribution) form.append('attribution', layer.attribution);
  if (layer.allowedUsers.length) form.append('allowedUsers', layer.allowedUsers.join(','));
  if (layer.allowedGroups.length) form.append('allowedGroups', layer.allowedGroups.join(','));
  return api('/layers/pmtiles', { method: 'POST', body: form, what: 'Save' });
}

async function saveLayer() {
  const layer = readLayerForm();
  if (!layer) return;
  const files = selectedPmtilesFiles();
  const saveBtn = document.getElementById('lm-save-btn');
  saveBtn.disabled = true;
  // A STYLE layer downloads its style, fonts and sprites before it is created.
  const busyLabel = files.length
    ? 'Uploading\u2026'
    : isStyleLayer(layer)
      ? 'Importing style\u2026'
      : saveBtn.textContent;
  const originalLabel = saveBtn.textContent;
  saveBtn.textContent = busyLabel;
  try {
    if (editingLayerName) {
      await api(`/layers/${encodeURIComponent(editingLayerName)}`, { method: 'PUT', json: layer, what: 'Save' });
      // Archives are a separate endpoint: the layer's own fields are saved first so a rejected
      // upload does not discard the edits made alongside it.
      if (files.length) {
        try {
          await uploadPmtilesArchives(editingLayerName, files);
        } catch (e) {
          showToast(e.message, 'error');
          await loadLayers();
          await loadStats();
          return;
        }
        showToast(`Added ${files.length} archive(s) to '${layer.name || layer.id}'`, 'success');
      }
    } else if (files.length) {
      await createLayerFromUpload(layer, files);
    } else {
      await api('/layers', { json: layer, what: 'Save' });
    }
    const display = layer.name || layer.id;
    showToast(editingLayerName ? `Layer '${display}' updated` : `Layer '${display}' added`, 'success');
    await loadLayers();
    await loadStats();
    lmDeleteConfirm = null;
    renderLayerManagerList();
  } catch (e) {
    showToast(e.message, 'error');
  } finally {
    saveBtn.disabled = false;
    saveBtn.textContent = originalLabel;
  }
}

/** Purges a layer's cached tiles (all, or those in the current map view) and waits for it. */
async function executeClearCache(name, scope) {
  const params = new URLSearchParams();
  if (scope === 'view') {
    const extent = map.getView().calculateExtent(map.getSize());
    const [west, south] = ol.proj.toLonLat([extent[0], extent[1]]);
    const [east, north] = ol.proj.toLonLat([extent[2], extent[3]]);
    const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));
    params.set('bbox', [clamp(west, -180, 180), clamp(south, -85, 85),
      clamp(east, -180, 180), clamp(north, -85, 85)].map((v) => v.toFixed(6)).join(','));
  }
  lmClearConfirm = null;
  renderLayerManagerList();
  try {
    const base = `/layers/${encodeURIComponent(name)}/tiles`;
    const query = params.toString() ? `?${params}` : '';
    let job = await apiJson(base + query, { method: 'DELETE', what: 'Clear' });
    for (let i = 0; i < 120 && (job.status === 'PENDING' || job.status === 'RUNNING'); i++) {
      await new Promise((r) => setTimeout(r, 500));
      job = await apiJson(`${base}/purges/${encodeURIComponent(job.id)}`, { what: 'Clear' });
    }
    if (job.status === 'FAILED') {
      showToast(`Clear failed: ${job.error || 'unknown error'}`, 'error');
    } else {
      showToast(`Cleared ${formatCount(job.deletedTiles)} tile(s), ${formatBytes(job.deletedBytes)}`, 'success');
    }
    await loadStats();
    renderLayerManagerList();
  } catch (e) {
    showToast(e.message, 'error');
  }
}

async function executeDeleteLayer(name) {
  try {
    await api(`/layers/${encodeURIComponent(name)}`, { method: 'DELETE', what: 'Delete' });
    showToast(`Layer '${name}' deleted`, 'success');
    await loadLayers();
    await loadStats();
    lmDeleteConfirm = null;
    renderLayerManagerList();
  } catch (e) {
    showToast(e.status === 404 ? 'Layer not found' : e.message, 'error');
  }
}

// ── MapLibre style sources (layer form) ───────────────────────────────────────

/** Lists the style's sources after the URL stops changing (or now, with delay 0). */
function scheduleStylePreview(delay = 600) {
  if (lfSourceType.value !== 'STYLE') return;
  clearTimeout(stylePreviewTimer);
  stylePreviewTimer = setTimeout(() => {
    const url = lfUrl.value.trim();
    if (stylePreview && stylePreview.url === url) return;
    if (stylePreviewPendingUrl === url) return; // already being read
    // Keep what the user already unticked when the same sources come back.
    loadStylePreview(url, currentlyExcluded(), currentlyExcludedLayers());
  }, delay);
}

async function loadStylePreview(url, excluded, excludedLayers) {
  stylePreviewExcluded = excluded || [];
  stylePreviewExcludedLayers = excludedLayers || [];
  if (!/^https?:\/\/.+/i.test(url)) {
    stylePreview = null;
    stylePreviewPendingUrl = null;
    renderStyleSourcesHint('Enter the style URL to list its sources.');
    return;
  }
  const seq = ++stylePreviewSeq;
  stylePreviewPendingUrl = url;
  renderStyleSourcesHint('Reading the style\u2026');
  let preview = null;
  let failure = null;
  try {
    preview = await apiJson('/layers/style-preview', { json: { url }, what: 'Reading the style' });
  } catch (e) {
    failure = e;
  }
  if (seq !== stylePreviewSeq) return; // a newer URL is being read
  stylePreviewPendingUrl = null;
  if (failure) {
    stylePreview = null;
    renderStyleSourcesHint(failure.status === 401 || failure.status === 403
      ? 'Sign in as an admin to list the style\u2019s sources.'
      : failure.message);
    return;
  }
  stylePreview = { url, sources: preview.sources || [], layers: preview.layers || [] };
  if (!lfName.value.trim() && preview.name) lfName.value = preview.name;
  renderStyleSources(new Set(stylePreviewExcluded));
  renderStyleLayers(new Set(stylePreviewExcludedLayers));
}

function renderStyleSourcesHint(text) {
  lfStyleSources.innerHTML = `<div class="field-hint">${escapeHtml(text)}</div>`;
  lfStyleLayers.innerHTML = '';
  lfStyleLayersRow.classList.add('hidden');
}

function renderStyleSources(excluded) {
  if (!stylePreview || stylePreview.sources.length === 0) {
    renderStyleSourcesHint('This style has no sources.');
    return;
  }
  lfStyleSources.innerHTML = stylePreview.sources.map((src) => {
    const layers = `${src.layers} style layer${src.layers === 1 ? '' : 's'}`;
    const meta = src.available
      ? `${escapeHtml(src.type)} \u2022 ${layers}`
      : `${escapeHtml(src.type)} \u2022 always left out: ${escapeHtml(src.reason || '')}`;
    const checked = src.available && !excluded.has(src.name) ? 'checked' : '';
    const disabled = src.available ? '' : 'disabled';
    return `<label class="lf-style-source checkbox-label ${src.available ? '' : 'unavailable'}"
        title="${escapeHtml(src.url || '')}">
      <input type="checkbox" data-source="${escapeHtml(src.name)}" ${checked} ${disabled}>
      <span>${escapeHtml(src.name)}</span>
      <span class="lf-source-meta">${meta}</span>
    </label>`;
  }).join('');
}

/** Sources the user unticked in the current list (or, while it loads, the ones to untick). */
function currentlyExcluded() {
  const boxes = lfStyleSources.querySelectorAll('input[data-source]:not(:disabled)');
  if (boxes.length === 0) return stylePreviewExcluded;
  return Array.from(boxes)
    .filter((cb) => !cb.checked)
    .map((cb) => cb.dataset.source);
}

/**
 * excludedSources to save. Without a loaded list (style unreachable from here) an edited layer
 * keeps what it had, rather than silently including everything again.
 */
function selectedExcludedSources(existing) {
  if (stylePreview && stylePreview.url === lfUrl.value.trim()) return currentlyExcluded();
  return existing && existing.excludedSources ? existing.excludedSources : [];
}

// ── MapLibre style layers (layer form) ────────────────────────────────────────

/**
 * Style layers grouped by the source they draw from, in source order (layers without a source,
 * such as a background, first). A group whose source is unticked is disabled: its layers go with it.
 */
function renderStyleLayers(excluded) {
  const layers = (stylePreview && stylePreview.layers) || [];
  if (layers.length === 0) {
    lfStyleLayers.innerHTML = '';
    lfStyleLayersRow.classList.add('hidden');
    return;
  }
  lfStyleLayersRow.classList.remove('hidden');
  const openGroups = new Set(
    Array.from(lfStyleLayers.querySelectorAll('details[open]')).map((d) => d.dataset.group)
  );
  const droppedSources = new Set(currentlyExcluded());
  stylePreview.sources.filter((s) => !s.available).forEach((s) => droppedSources.add(s.name));
  const groups = new Map([['', []]]);
  stylePreview.sources.forEach((s) => groups.set(s.name, []));
  layers.forEach((l) => {
    const key = l.source || '';
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(l);
  });
  lfStyleLayers.innerHTML = Array.from(groups.entries())
    .filter(([, list]) => list.length > 0)
    .map(([source, list]) => {
      const disabled = source && droppedSources.has(source);
      const off = list.filter((l) => excluded.has(l.id)).length;
      const title = source ? escapeHtml(source) : '<em>no source</em>';
      const counts = disabled
        ? 'source left out'
        : `${list.length} layer${list.length === 1 ? '' : 's'}${off ? `, ${off} left out` : ''}`;
      const rows = list.map((l) => {
        const meta = [l.type, l.sourceLayer].filter(Boolean).map(escapeHtml).join(' \u2022 ');
        return `<label class="lf-style-source checkbox-label" data-layer="${escapeHtml(l.id)}">
          <input type="checkbox" data-style-layer="${escapeHtml(l.id)}"
            ${excluded.has(l.id) ? '' : 'checked'} ${disabled ? 'disabled' : ''}>
          <span>${escapeHtml(l.id)}</span>
          <span class="lf-source-meta">${meta}</span>
        </label>`;
      }).join('');
      const actions = disabled
        ? ''
        : `<span class="lf-group-actions">
            <a data-group-action="all">all</a><a data-group-action="none">none</a></span>`;
      return `<details class="lf-layer-group ${disabled ? 'disabled' : ''}"
          data-group="${escapeHtml(source)}" ${openGroups.has(source) ? 'open' : ''}>
        <summary>${title} <span class="lf-source-meta">(${counts})</span>${actions}</summary>
        ${rows}
      </details>`;
    }).join('');
  applyStyleLayerFilter();
}

/** "all" / "none" in a group's summary tick or untick its layers. */
function onStyleLayerGroupAction(e) {
  const action = e.target.dataset && e.target.dataset.groupAction;
  if (!action) return;
  e.preventDefault();
  const group = e.target.closest('details');
  group.querySelectorAll('input[data-style-layer]:not(:disabled)').forEach((cb) => {
    cb.checked = action === 'all';
  });
  renderStyleLayers(new Set(currentlyExcludedLayers()));
}

/** Shows only layers whose id, type or source-layer matches the filter; opens matching groups. */
function applyStyleLayerFilter() {
  const q = lfStyleLayerFilter.value.trim().toLowerCase();
  lfStyleLayers.querySelectorAll('details').forEach((group) => {
    let matches = 0;
    group.querySelectorAll('label[data-layer]').forEach((row) => {
      const hit = !q || row.textContent.toLowerCase().includes(q);
      row.classList.toggle('hidden', !hit);
      if (hit) matches++;
    });
    group.classList.toggle('hidden', q !== '' && matches === 0);
    if (q) group.open = matches > 0;
  });
}

/** Style layers the user unticked (or, while the list loads, the ones to untick). */
function currentlyExcludedLayers() {
  const boxes = lfStyleLayers.querySelectorAll('input[data-style-layer]');
  if (boxes.length === 0) return stylePreviewExcludedLayers;
  return Array.from(boxes)
    .filter((cb) => !cb.checked && !cb.disabled)
    .map((cb) => cb.dataset.styleLayer)
    .concat(
      // Keep earlier choices for layers whose source is now left out, so re-including the source
      // restores them as they were.
      Array.from(boxes)
        .filter((cb) => cb.disabled && stylePreviewExcludedLayers.includes(cb.dataset.styleLayer))
        .map((cb) => cb.dataset.styleLayer)
    );
}

function selectedExcludedLayers(existing) {
  if (stylePreview && stylePreview.url === lfUrl.value.trim()) return currentlyExcludedLayers();
  return existing && existing.excludedLayers ? existing.excludedLayers : [];
}
