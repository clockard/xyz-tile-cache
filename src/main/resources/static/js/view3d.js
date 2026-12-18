'use strict';
// 3D view: drapes the current base layer over a DEM layer's terrain, in MapLibre GL JS (raster-dem
// from the layer's TileJSON) or CesiumJS (quantized-mesh from /layers/{id}/terrain/). The libraries
// are vendored (scripts/vendor-ui.sh) and only loaded the first time 3D is switched on.
//
// Uses js/*.js globals: map (OpenLayers), layerMap, layerSelect, styleSelect, elevationSelect, auth,
// apiPath, authFetch, currentStyle, isPmtilesLayer, isDemLayer, layerStyles, showToast,
// updateAttribution, scheduleElevationLookup, hideElevationReadout.

const RENDERER_STORAGE_KEY = 'xyz-tile-cache.3d-renderer';
const WEB_MERCATOR_HALF = 20037508.342789244;
/** OpenLayers resolution (m/px) at zoom 0 for 256 px tiles. */
const OL_ZOOM0_RESOLUTION = (2 * WEB_MERCATOR_HALF) / 256;
/** Vertical field of view Cesium uses by default (60 degrees). */
const CESIUM_FOV = Math.PI / 3;

const view3d = {
  active: false,
  renderer: null, // 'maplibre' | 'cesium'
  maplibre: null, // module namespace
  mlMap: null,
  cesiumLoaded: null, // Promise
  widget: null,
  refreshTimer: null,
  generation: 0
};

let view3dBtn, rendererSelect, rendererLabel, map3dEl;

document.addEventListener('DOMContentLoaded', () => {
  view3dBtn = document.getElementById('view3d-btn');
  rendererSelect = document.getElementById('renderer-select');
  rendererLabel = document.getElementById('renderer-select-label');
  map3dEl = document.getElementById('map3d');
  rendererSelect.value = localStorage.getItem(RENDERER_STORAGE_KEY) || 'maplibre';

  view3dBtn.addEventListener('click', () => (view3d.active ? exit3d() : enter3d()));
  rendererSelect.addEventListener('change', async () => {
    localStorage.setItem(RENDERER_STORAGE_KEY, rendererSelect.value);
    if (!view3d.active) return;
    const camera = cameraFrom3d();
    teardown3d();
    await open3d(rendererSelect.value, camera);
  });
  // Follow the base layer, its style and the elevation layer while in 3D.
  [layerSelect, styleSelect, elevationSelect].forEach((el) =>
    el.addEventListener('change', () => schedule3dRefresh())
  );
});

// ── Enter / leave ──────────────────────────────────────────────────────────────

async function enter3d() {
  const camera = cameraFromOl();
  view3d.active = true;
  document.body.classList.add('mode-3d');
  view3dBtn.setAttribute('aria-pressed', 'true');
  rendererSelect.classList.remove('hidden');
  rendererLabel.classList.remove('hidden');
  document.getElementById('map').classList.add('hidden');
  map3dEl.classList.remove('hidden');
  hideElevationReadout();
  await open3d(rendererSelect.value, camera);
}

function exit3d() {
  const camera = view3d.renderer ? cameraFrom3d() : null;
  teardown3d();
  view3d.active = false;
  document.body.classList.remove('mode-3d');
  view3dBtn.setAttribute('aria-pressed', 'false');
  rendererSelect.classList.add('hidden');
  rendererLabel.classList.add('hidden');
  map3dEl.classList.add('hidden');
  document.getElementById('map').classList.remove('hidden');
  hideElevationReadout();
  map.updateSize();
  if (camera) applyCameraToOl(camera);
  const layer = layerMap[layerSelect.value];
  updateAttribution((layer && layer.attribution) || '');
}

async function open3d(renderer, camera) {
  const generation = ++view3d.generation;
  view3d.renderer = renderer;
  try {
    const scene = await describeScene();
    if (generation !== view3d.generation) return;
    if (renderer === 'cesium') {
      await openCesium(scene, camera, generation);
    } else {
      await openMaplibre(scene, camera, generation);
    }
    updateAttribution(scene.attribution);
    if (!scene.terrain) {
      showToast('No elevation (DEM) layer available: terrain is flat', 'info');
    }
  } catch (e) {
    console.error(e);
    showToast(`3D view failed: ${e.message || e}`, 'error');
  }
}

function teardown3d() {
  view3d.generation++;
  clearTimeout(view3d.refreshTimer);
  if (view3d.mlMap) {
    view3d.mlMap.remove();
    view3d.mlMap = null;
  }
  if (view3d.widget) {
    view3d.widget.destroy();
    view3d.widget = null;
  }
  view3d.renderer = null;
  map3dEl.replaceChildren();
}

/** Rebuilds the 3D scene after a layer/style/elevation change (debounced; switchLayer is async). */
function schedule3dRefresh() {
  if (!view3d.active) return;
  clearTimeout(view3d.refreshTimer);
  view3d.refreshTimer = setTimeout(async () => {
    const camera = cameraFrom3d();
    const renderer = view3d.renderer || rendererSelect.value;
    teardown3d();
    await open3d(renderer, camera);
  }, 250);
}

// ── What to show ───────────────────────────────────────────────────────────────

/**
 * The draped imagery (the current base layer as raster tiles) and the terrain (the Elevation
 * picker's DEM, else the first DEM layer). Vector base layers are draped through a rendered style
 * when they have one; otherwise only the terrain is shown.
 */
async function describeScene() {
  const name = layerSelect.value;
  const layer = layerMap[name];
  let drape = null;
  if (layer) {
    if (!layer.styleInfo) await layerStyles(layer);
    drape = drapeFor(name, layer);
    if (!drape) showToast(`'${layer.name || name}' is vector data with no rendered style: showing terrain only`, 'info');
  }
  const dems = Object.values(layerMap).filter(isDemLayer);
  const demId = elevationSelect.value || (dems[0] && (dems[0].id || dems[0].name));
  const demLayer = demId ? layerMap[demId] : null;
  let terrain = null;
  if (demLayer) {
    const resp = await authFetch(apiPath(`/layers/${encodeURIComponent(demId)}/tilejson`));
    if (!resp.ok) throw new Error(`TileJSON for ${demId}: HTTP ${resp.status}`);
    terrain = { id: demId, tilejson: await resp.json() };
  }
  const attribution = [layer && layer.attribution, demLayer && demLayer.attribution]
    .filter((a) => a && a.trim())
    .join('<br>');
  return { drape, terrain, attribution };
}

function drapeFor(name, layer) {
  const base = apiPath(`/tilesZXY/${encodeURIComponent(name)}/{z}/{x}/{y}`);
  const isStyleLayer = layer.sourceType === 'STYLE';
  const maxZoom = layer.maxZoom || 22;
  let style = currentStyle(name, layer);
  if (!style && isPmtilesLayer(layer) && (layer.tileFormat || 'pbf') === 'pbf') {
    // Vector archive: drape its first rendered flavor, if it has any.
    const styles = (layer.styleInfo && layer.styleInfo.styles) || [];
    if (!styles.length) return null;
    style = styles[0];
  }
  if (isRawDataLayer(layer) && !style) return null;
  const ext = isStyleLayer ? layer.format || 'png' : isPmtilesLayer(layer) && !style ? layer.tileFormat || 'png' : 'png';
  const query = style ? `?style=${encodeURIComponent(style)}` : '';
  const tileSize = isStyleLayer ? layer.tileSize || 256 : 256;
  const scale = isStyleLayer && layer.scale > 1 ? layer.scale : 1;
  return { url: `${base}.${ext}${query}`, tileSize, pixelSize: tileSize * scale, maxZoom };
}

function authHeaders() {
  return auth.accessToken ? { Authorization: `Bearer ${auth.accessToken}` } : {};
}

/** Absolute same-origin URL; string concatenation keeps {z}/{x}/{y} placeholders unencoded. */
function absolute(path) {
  return /^https?:\/\//.test(path) ? path : window.location.origin + path;
}

// ── MapLibre ───────────────────────────────────────────────────────────────────

async function loadMaplibre() {
  if (!view3d.maplibre) {
    addStylesheet(apiPath('/vendor/maplibre-gl/maplibre-gl.css'));
    view3d.maplibre = await import(apiPath('/vendor/maplibre-gl/maplibre-gl.mjs'));
  }
  return view3d.maplibre;
}

async function openMaplibre(scene, camera, generation) {
  const mgl = await loadMaplibre();
  if (generation !== view3d.generation) return;
  const sources = {};
  const layers = [{ id: 'background', type: 'background', paint: { 'background-color': '#dfe6ee' } }];
  if (scene.drape) {
    sources.drape = {
      type: 'raster',
      tiles: [absolute(scene.drape.url)],
      tileSize: scene.drape.tileSize,
      maxzoom: scene.drape.maxZoom
    };
    layers.push({ id: 'drape', type: 'raster', source: 'drape' });
  }
  let terrain;
  if (scene.terrain) {
    const tj = scene.terrain.tilejson;
    // Separate sources for terrain and hillshade, as MapLibre recommends. tileSize must be the
    // tiles' real size: AWS terrarium tiles are 256 px, MapLibre's default is 512.
    const dem = {
      type: 'raster-dem',
      tiles: tj.tiles.map(absolute),
      tileSize: tj.tileSize || 256,
      encoding: tj.encoding || 'terrarium',
      minzoom: tj.minzoom || 0,
      maxzoom: tj.maxzoom || 15
    };
    sources.terrain = { ...dem };
    sources.hillshade = { ...dem };
    layers.push({
      id: 'hillshade',
      type: 'hillshade',
      source: 'hillshade',
      paint: { 'hillshade-exaggeration': 0.35 }
    });
    terrain = { source: 'terrain', exaggeration: 1 };
  }
  const mlMap = new mgl.Map({
    container: map3dEl,
    style: { version: 8, sources, layers, ...(terrain ? { terrain } : {}), sky: {} },
    center: [camera.lng, camera.lat],
    zoom: Math.max(0, camera.zoom - 1), // MapLibre zoom levels are for 512 px tiles
    bearing: camera.bearing,
    pitch: camera.pitch,
    maxPitch: 85,
    attributionControl: false,
    transformRequest: (url) =>
      url.startsWith(window.location.origin) ? { url, headers: authHeaders() } : { url }
  });
  view3d.mlMap = mlMap;
  mlMap.addControl(new mgl.NavigationControl({ visualizePitch: true }));
  mlMap.addControl(new mgl.ScaleControl({ unit: 'metric' }), 'bottom-left');
  mlMap.on('mousemove', (e) => {
    const mesh = terrain ? mlMap.queryTerrainElevation(e.lngLat) : null;
    scheduleElevationLookup(
      e.lngLat.lat,
      e.lngLat.lng,
      mesh != null ? ` (terrain ${mesh.toFixed(1)} m)` : ''
    );
  });
  mlMap.getCanvas().addEventListener('mouseleave', hideElevationReadout);
}

// ── Cesium ─────────────────────────────────────────────────────────────────────

function loadCesium() {
  if (!view3d.cesiumLoaded) {
    // Cesium fetches its Workers/Assets relative to this URL.
    window.CESIUM_BASE_URL = absolute(apiPath('/vendor/cesium/'));
    addStylesheet(apiPath('/vendor/cesium/Widgets/widgets.css'));
    view3d.cesiumLoaded = new Promise((resolve, reject) => {
      const script = document.createElement('script');
      script.src = apiPath('/vendor/cesium/Cesium.js');
      script.onload = () => {
        // The UMD build embeds its workers as a base64 string and starts them from blob: URLs,
        // which the CSP (script-src 'self') blocks inside the worker. Without it Cesium loads the
        // same workers as modules from vendor/cesium/Workers/ on this origin.
        delete window.CESIUM_WORKERS;
        resolve(window.Cesium);
      };
      script.onerror = () => reject(new Error('Could not load Cesium'));
      document.head.appendChild(script);
    });
  }
  return view3d.cesiumLoaded;
}

async function openCesium(scene, camera, generation) {
  const Cesium = await loadCesium();
  if (generation !== view3d.generation) return;
  // Nothing here uses Cesium ion; an empty token stops any default ion request.
  Cesium.Ion.defaultAccessToken = '';
  const headers = authHeaders();
  const terrainProvider = scene.terrain
    ? await Cesium.CesiumTerrainProvider.fromUrl(
        new Cesium.Resource({
          url: absolute(apiPath(`/layers/${encodeURIComponent(scene.terrain.id)}/terrain/`)),
          headers
        }),
        { requestVertexNormals: true }
      )
    : new Cesium.EllipsoidTerrainProvider();
  if (generation !== view3d.generation) return;
  const baseLayer = scene.drape
    ? new Cesium.ImageryLayer(
        new Cesium.UrlTemplateImageryProvider({
          url: new Cesium.Resource({ url: absolute(scene.drape.url), headers }),
          tileWidth: scene.drape.pixelSize,
          tileHeight: scene.drape.pixelSize,
          maximumLevel: scene.drape.maxZoom
        })
      )
    : false;
  // CesiumWidget, not Viewer: no Knockout-based widgets (they need 'unsafe-eval' under the CSP).
  const widget = new Cesium.CesiumWidget(map3dEl, { terrainProvider, baseLayer });
  view3d.widget = widget;
  widget.scene.globe.enableLighting = true;
  widget.scene.globe.depthTestAgainstTerrain = true;
  // Same neutral ground as the MapLibre view, so transparent overlays (radar, labels) and areas a
  // layer does not cover are not drawn on Cesium's default blue.
  widget.scene.globe.baseColor = Cesium.Color.fromCssColorString('#dfe6ee');

  // Look at the 2D view's centre from the same distance, tilted.
  const range = cesiumRangeFor(camera);
  widget.camera.lookAt(
    Cesium.Cartesian3.fromDegrees(camera.lng, camera.lat, 0),
    new Cesium.HeadingPitchRange(
      Cesium.Math.toRadians(camera.bearing),
      Cesium.Math.toRadians(camera.pitch - 90),
      range
    )
  );
  widget.camera.lookAtTransform(Cesium.Matrix4.IDENTITY);

  const handler = new Cesium.ScreenSpaceEventHandler(widget.scene.canvas);
  handler.setInputAction((move) => {
    const ray = widget.camera.getPickRay(move.endPosition);
    const hit = ray && widget.scene.globe.pick(ray, widget.scene);
    if (!hit) return;
    const c = Cesium.Cartographic.fromCartesian(hit);
    scheduleElevationLookup(
      Cesium.Math.toDegrees(c.latitude),
      Cesium.Math.toDegrees(c.longitude),
      scene.terrain ? ` (mesh ${c.height.toFixed(1)} m)` : ''
    );
  }, Cesium.ScreenSpaceEventType.MOUSE_MOVE);
  widget.scene.canvas.addEventListener('mouseleave', hideElevationReadout);
}

/** Camera distance that shows about as much ground as the 2D view did. */
function cesiumRangeFor(camera) {
  const groundResolution = (OL_ZOOM0_RESOLUTION / Math.pow(2, camera.zoom)) * Math.cos((camera.lat * Math.PI) / 180);
  const height = map3dEl.clientHeight || 600;
  return Math.max(200, (groundResolution * height) / (2 * Math.tan(CESIUM_FOV / 2)));
}

// ── Camera hand-over ───────────────────────────────────────────────────────────

/** { lng, lat, zoom (OpenLayers), bearing (deg, clockwise), pitch (deg from straight down) } */
function cameraFromOl() {
  const view = map.getView();
  const [lng, lat] = ol.proj.toLonLat(view.getCenter());
  return {
    lng,
    lat,
    zoom: view.getZoom() || 2,
    bearing: (-view.getRotation() * 180) / Math.PI,
    pitch: 60
  };
}

function cameraFrom3d() {
  if (view3d.mlMap) {
    const c = view3d.mlMap.getCenter();
    return {
      lng: c.lng,
      lat: c.lat,
      zoom: view3d.mlMap.getZoom() + 1,
      bearing: view3d.mlMap.getBearing(),
      pitch: view3d.mlMap.getPitch()
    };
  }
  if (view3d.widget && window.Cesium) {
    const Cesium = window.Cesium;
    const w = view3d.widget;
    const canvas = w.scene.canvas;
    const centre = new Cesium.Cartesian2(canvas.clientWidth / 2, canvas.clientHeight / 2);
    // The ellipsoid (sea level), not the terrain: entering 3D aims the camera at a sea-level
    // point, so reading the centre back the same way keeps 2D -> 3D -> 2D from drifting.
    const hit = w.camera.pickEllipsoid(centre);
    const target = hit ? Cesium.Cartographic.fromCartesian(hit) : w.camera.positionCartographic;
    const lat = Cesium.Math.toDegrees(target.latitude);
    const range = hit ? Cesium.Cartesian3.distance(w.camera.positionWC, hit) : w.camera.positionCartographic.height;
    const groundResolution = (range * 2 * Math.tan(CESIUM_FOV / 2)) / (canvas.clientHeight || 600);
    const resolution = groundResolution / Math.max(0.01, Math.cos((lat * Math.PI) / 180));
    return {
      lng: Cesium.Math.toDegrees(target.longitude),
      lat,
      zoom: Math.log2(OL_ZOOM0_RESOLUTION / resolution),
      bearing: Cesium.Math.toDegrees(w.camera.heading) % 360,
      pitch: Math.max(0, Math.min(85, 90 + Cesium.Math.toDegrees(w.camera.pitch)))
    };
  }
  return cameraFromOl();
}

function applyCameraToOl(camera) {
  const view = map.getView();
  view.setCenter(ol.proj.fromLonLat([camera.lng, Math.max(-85, Math.min(85, camera.lat))]));
  view.setZoom(Math.max(0, Math.min(28, camera.zoom)));
  // Always north-up in 2D: a rotated flat map after 3D is disorienting, and the 3D heading is
  // easy to recreate.
  view.setRotation(0);
}

function addStylesheet(href) {
  if (document.querySelector(`link[href="${href}"]`)) return;
  const link = document.createElement('link');
  link.rel = 'stylesheet';
  link.href = href;
  document.head.appendChild(link);
}
