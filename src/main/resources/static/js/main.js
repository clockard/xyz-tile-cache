'use strict';
// Starts the page once the DOM is ready: each feature binds its own elements, then the startup
// sequence runs. Loaded after the feature files.
// Classic script: shares top-level declarations with the other js/*.js files.

document.addEventListener('DOMContentLoaded', async () => {
  initMap();
  initElevation(); // needs the map
  initLogin();
  initPreload();
  initDownloads();
  initStats();
  initGeoTiff();
  initLayerManager();
  initExport();
  initImport();
  initTokens();
  initOffline();
  initView3d(); // needs the Layer, Style and Elevation pickers
  initGeocoder(); // needs the map

  await initAuth();
  applyAuthUiState();
  await loadLayers();
  await loadOfflineMode();
  await loadStats();
});
