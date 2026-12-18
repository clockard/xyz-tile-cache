'use strict';
// Wires the page up once the DOM is ready. Loaded last.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Init ──────────────────────────────────────────────────────────────────────

document.addEventListener('DOMContentLoaded', async () => {
  layerSelect      = document.getElementById('layer-select');
  styleSelect      = document.getElementById('style-select');
  styleSelectLabel = document.getElementById('style-select-label');
  elevationSelect      = document.getElementById('elevation-select');
  elevationSelectLabel = document.getElementById('elevation-select-label');
  elevationReadout     = document.getElementById('elevation-readout');
  drawBtn          = document.getElementById('draw-btn');
  downloadsBtn     = document.getElementById('downloads-btn');
  uploadGeoTiffBtn = document.getElementById('upload-geotiff-btn');
  manageLayersBtn  = document.getElementById('manage-layers-btn');
  cacheStatsEl     = document.getElementById('cache-stats');
  downloadsPanel  = document.getElementById('downloads-panel');
  downloadsList   = document.getElementById('downloads-list');
  exportsSection  = document.getElementById('exports-section');
  exportsList     = document.getElementById('exports-list');
  preloadOverlay = document.getElementById('preload-overlay');
  bboxDisplay    = document.getElementById('bbox-display');
  zoomSlider     = document.getElementById('zoom-slider');
  zoomValue      = document.getElementById('zoom-value');
  preloadNameInput = document.getElementById('preload-name-input');
  preloadLayersContainer = document.getElementById('preload-layers');
  preloadWarningRow = document.getElementById('preload-warning-row');
  preloadAllowedUsers = document.getElementById('preload-allowed-users');
  preloadAllowedGroups = document.getElementById('preload-allowed-groups');
  zoomIndicator  = document.getElementById('zoom-indicator');
  attributionEl  = document.getElementById('attribution');
  geoTiffOverlay = document.getElementById('geotiff-overlay');
  geoTiffNameInput = document.getElementById('geotiff-name-input');
  geoTiffFileInput = document.getElementById('geotiff-file-input');
  geoTiffStatus = document.getElementById('geotiff-status');
  geoTiffAllowedUsers = document.getElementById('geotiff-allowed-users');
  geoTiffAllowedGroups = document.getElementById('geotiff-allowed-groups');
  geoTiffKind = document.getElementById('geotiff-kind');
  geoTiffEncoding = document.getElementById('geotiff-encoding');
  geoTiffEncodingRow = document.getElementById('geotiff-encoding-row');
  exportOverlay = document.getElementById('export-overlay');
  exportLayersContainer = document.getElementById('export-layers');
  exportBboxDisplay = document.getElementById('export-bbox-display');
  exportMaxZoom = document.getElementById('export-max-zoom');
  exportFormat = document.getElementById('export-format');
  exportStatus = document.getElementById('export-status');
  exportDrawBtn = document.getElementById('export-draw-btn');
  exportClearBboxBtn = document.getElementById('export-clear-bbox-btn');
  importOverlay = document.getElementById('import-overlay');
  importFileInput = document.getElementById('import-file-input');
  importStatus = document.getElementById('import-status');
  loginBtn = document.getElementById('login-btn');
  logoutBtn = document.getElementById('logout-btn');
  offlineToggleBtn = document.getElementById('offline-toggle-btn');
  userDisplay = document.getElementById('user-display');

  layerManagerOverlay = document.getElementById('layer-manager-overlay');
  layerManagerTitle   = document.getElementById('layer-manager-title');
  lmListView          = document.getElementById('lm-list-view');
  lmLayerList         = document.getElementById('lm-layer-list');
  lmFormView          = document.getElementById('lm-form-view');
  lfId                = document.getElementById('lf-id');
  lfName              = document.getElementById('lf-name');
  lfSourceType        = document.getElementById('lf-source-type');
  lfUrl               = document.getElementById('lf-url');
  lfUrlRow            = document.getElementById('lf-url-row');
  lfWmtsSection       = document.getElementById('lf-wmts-section');
  lfWmtsLayer         = document.getElementById('lf-wmts-layer');
  lfWmtsMatrix        = document.getElementById('lf-wmts-matrix');
  lfWmtsStyle         = document.getElementById('lf-wmts-style');
  lfWmtsFormat        = document.getElementById('lf-wmts-format');
  lfWmtsTime          = document.getElementById('lf-wmts-time');
  lfPmtilesSection    = document.getElementById('lf-pmtiles-section');
  lfPmtilesFiles      = document.getElementById('lf-pmtiles-files');
  lfPmtilesHint       = document.getElementById('lf-pmtiles-hint');
  lfWmsSection        = document.getElementById('lf-wms-section');
  lfWmsLayers         = document.getElementById('lf-wms-layers');
  lfWmsStyles         = document.getElementById('lf-wms-styles');
  lfWmsFormat         = document.getElementById('lf-wms-format');
  lfWmsVersion        = document.getElementById('lf-wms-version');
  lfWmsTileSize       = document.getElementById('lf-wms-tile-size');
  lfWmsTransparent    = document.getElementById('lf-wms-transparent');
  lfWmsTime           = document.getElementById('lf-wms-time');
  lfAttribution       = document.getElementById('lf-attribution');
  lfMaxZoom           = document.getElementById('lf-max-zoom');
  lfEncoding          = document.getElementById('lf-encoding');
  lfEncodingRow       = document.getElementById('lf-encoding-row');
  lfSourceResRow      = document.getElementById('lf-source-res-row');
  lfSourceResMin      = document.getElementById('lf-source-res-min');
  lfSourceResMax      = document.getElementById('lf-source-res-max');
  lfEncoding.addEventListener('change', updateSourceResolutionRow);
  lfExpiration        = document.getElementById('lf-expiration');
  lfPolicySection     = document.getElementById('lf-policy-section');
  lfMaxRps            = document.getElementById('lf-max-rps');
  lfMaxConcurrent     = document.getElementById('lf-max-concurrent');
  lfCacheQuota        = document.getElementById('lf-cache-quota');
  lfPreloadAllowed    = document.getElementById('lf-preload-allowed');
  lfAllowedUsers      = document.getElementById('lf-allowed-users');
  lfAllowedGroups     = document.getElementById('lf-allowed-groups');
  lfStyleSection      = document.getElementById('lf-style-section');
  lfFormat            = document.getElementById('lf-format');
  lfTileSize          = document.getElementById('lf-tile-size');
  lfHidpi             = document.getElementById('lf-hidpi');
  lfStyleSources      = document.getElementById('lf-style-sources');
  lfStyles            = document.getElementById('lf-styles');
  lfStyleLayersRow    = document.getElementById('lf-style-layers-row');
  lfStyleLayers       = document.getElementById('lf-style-layers');
  lfStyleLayerFilter  = document.getElementById('lf-style-layer-filter');

  zoomSlider.addEventListener('input', () => {
    zoomValue.textContent = zoomSlider.value;
    updatePreloadEstimates();
  });

  layerSelect.addEventListener('change', () => switchLayer(layerSelect.value));
  styleSelect.addEventListener('change', () => {
    saveStyleChoice(layerSelect.value, styleSelect.value);
    switchLayer(layerSelect.value);
  });
  elevationSelect.addEventListener('change', () => {
    localStorage.setItem(ELEVATION_CHOICE_STORAGE_KEY, elevationSelect.value);
    hideElevationReadout();
  });
  // The encoding only matters for elevation; with auto-detect it applies if the file is a DEM.
  geoTiffKind.addEventListener('change', () => {
    geoTiffEncodingRow.classList.toggle('hidden', geoTiffKind.value === 'false');
  });
  drawBtn.addEventListener('click', toggleDraw);
  downloadsBtn.addEventListener('click', toggleDownloadsPanel);
  uploadGeoTiffBtn.addEventListener('click', showGeoTiffModal);
  manageLayersBtn.addEventListener('click', showLayerManager);
  document.getElementById('close-layer-manager').addEventListener('click', hideLayerManager);
  document.getElementById('lm-add-btn').addEventListener('click', showAddLayerForm);
  document.getElementById('lm-done-btn').addEventListener('click', hideLayerManager);
  document.getElementById('lm-save-btn').addEventListener('click', saveLayer);
  document.getElementById('lm-back-btn').addEventListener('click', () => showLayerManagerView('list'));
  lfSourceType.addEventListener('change', onSourceTypeChange);
  // A STYLE layer's sources are listed as soon as its style URL is known.
  lfUrl.addEventListener('input', () => scheduleStylePreview());
  lfUrl.addEventListener('change', () => scheduleStylePreview(0));
  // Unticking a source greys out its style layers (they go with it).
  lfStyleSources.addEventListener('change', () => {
    if (stylePreview) renderStyleLayers(new Set(currentlyExcludedLayers()));
  });
  lfStyleLayerFilter.addEventListener('input', applyStyleLayerFilter);
  lfStyleLayers.addEventListener('click', onStyleLayerGroupAction);
  layerManagerOverlay.addEventListener('click', (e) => {
    if (e.target === layerManagerOverlay) hideLayerManager();
  });
  document.getElementById('close-downloads').addEventListener('click', closeDownloadsPanel);
  document.getElementById('submit-preload').addEventListener('click', submitPreload);
  document.getElementById('cancel-preload').addEventListener('click', hidePreloadModal);
  document.getElementById('submit-geotiff').addEventListener('click', submitGeoTiff);
  document.getElementById('cancel-geotiff').addEventListener('click', hideGeoTiffModal);
  document.getElementById('export-btn').addEventListener('click', showExportModal);
  document.getElementById('import-btn').addEventListener('click', showImportModal);
  document.getElementById('tokens-btn').addEventListener('click', showTokensModal);
  document.getElementById('close-tokens').addEventListener('click', hideTokensModal);
  document.getElementById('create-token-btn').addEventListener('click', createApiToken);
  document.getElementById('copy-token-btn').addEventListener('click', () =>
    copyToClipboard(document.getElementById('token-secret').textContent, 'Token copied'));
  document.getElementById('tokens-overlay').addEventListener('click', (e) => {
    if (e.target.id === 'tokens-overlay') hideTokensModal();
  });
  document.getElementById('submit-export').addEventListener('click', submitExport);
  document.getElementById('cancel-export').addEventListener('click', hideExportModal);
  document.getElementById('submit-import').addEventListener('click', submitImport);
  document.getElementById('cancel-import').addEventListener('click', hideImportModal);
  exportDrawBtn.addEventListener('click', startExportDraw);
  exportClearBboxBtn.addEventListener('click', clearExportBbox);
  exportOverlay.addEventListener('click', (e) => {
    if (e.target === exportOverlay) hideExportModal();
  });
  importOverlay.addEventListener('click', (e) => {
    if (e.target === importOverlay) hideImportModal();
  });
  document.getElementById('submit-login').addEventListener('click', submitLogin);
  document.getElementById('cancel-login').addEventListener('click', hideLoginModal);
  document.getElementById('login-overlay').addEventListener('click', (e) => {
    if (e.target.id === 'login-overlay') hideLoginModal();
  });
  document.getElementById('login-token-input').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') submitLogin();
  });
  loginBtn.addEventListener('click', login);
  logoutBtn.addEventListener('click', logout);
  offlineToggleBtn.addEventListener('click', toggleOfflineMode);

  downloadsList.addEventListener('click', (e) => {
    const item = e.target.closest('.download-item');
    if (!item) return;

    // The delete controls live inside the clickable item, so claim the click before it falls
    // through to the select/show-on-map behaviour.
    if (e.target.closest('.download-delete-btn')) {
      preloadDeleteConfirm = item.dataset.id;
      renderDownloads(currentDownloads);
      return;
    }
    if (e.target.closest('.download-cancel-del')) {
      preloadDeleteConfirm = null;
      renderDownloads(currentDownloads);
      return;
    }
    if (e.target.closest('.download-confirm-del')) {
      executeDeletePreload(item.dataset.id);
      return;
    }

    const idx = parseInt(item.dataset.index, 10);
    const d = currentDownloads[idx];
    document.querySelectorAll('.download-item').forEach(el => el.classList.remove('selected'));
    item.classList.add('selected');
    if (d && Array.isArray(d.bounds) && d.bounds.length === 4) {
      showDownloadBbox(d.bounds);
    }
  });

  exportsList.addEventListener('click', (e) => {
    const btn = e.target.closest('.export-download-btn');
    if (!btn) return;
    downloadExportJob(btn.dataset.jobId, btn.dataset.filename);
  });

  preloadOverlay.addEventListener('click', (e) => {
    if (e.target === preloadOverlay) hidePreloadModal();
  });

  geoTiffOverlay.addEventListener('click', (e) => {
    if (e.target === geoTiffOverlay) hideGeoTiffModal();
  });

  initMap();

  await initAuth();
  applyAuthUiState();
  await loadLayers();
  await loadOfflineMode();
  await loadStats();
});
