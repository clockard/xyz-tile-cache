'use strict';
// 3D view: drapes the current base layer over a DEM layer's terrain, in MapLibre GL JS (raster-dem
// from the layer's TileJSON) or CesiumJS (quantized-mesh from /layers/{id}/terrain/). The libraries
// are vendored (scripts/vendor-ui.sh) and only loaded the first time 3D is switched on.
//
// Uses js/*.js globals: map (OpenLayers), layerMap, layerSelect, styleSelect, elevationSelect, auth,
// apiPath, apiJson, currentStyle, isPmtilesLayer, isDemLayer, layerStyles, showToast,
// updateAttribution, scheduleElevationLookup, hideElevationReadout, wrapLongitude, geocoder (the marked place), whatsHere, hidePopup,
// geocoderShowPlaceIn2d.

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
  placeMarker: null, // MapLibre Marker or Cesium BillboardCollection at geocoder.place
  placePopup: null, // its popup, an element of #map3d that follows the place on screen
  refreshTimer: null,
  generation: 0
};

let view3dBtn, rendererSelect, rendererLabel, map3dEl;

/** Binds the 3D toggle and Renderer picker. Needs the Layer, Style and Elevation pickers. */
function initView3d() {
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
}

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
  geocoderShowPlaceIn2d();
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
  view3d.placeMarker = null; // both go with their map
  view3d.placePopup = null;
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
    const tilejson = await apiJson(`/layers/${encodeURIComponent(demId)}/tilejson`, { what: `TileJSON for ${demId}` });
    terrain = { id: demId, tilejson };
  }
  const attribution = [layer && layer.attribution, demLayer && demLayer.attribution]
    .filter((a) => a && a.trim())
    .join('<br>');
  return { drape, terrain, attribution };
}

function drapeFor(name, layer) {
  const base = apiPath(`/tilesZXY/${encodeURIComponent(name)}/{z}/{x}/{y}`);
  const styleLayer = isStyleLayer(layer);
  const maxZoom = layer.maxZoom || 22;
  let style = currentStyle(name, layer);
  if (!style && isPmtilesLayer(layer) && (layer.tileFormat || 'pbf') === 'pbf') {
    // Vector archive: drape its first rendered flavor, if it has any.
    const styles = (layer.styleInfo && layer.styleInfo.styles) || [];
    if (!styles.length) return null;
    style = styles[0];
  }
  if (isRawDataLayer(layer) && !style) return null;
  const ext = styleLayer ? layer.format || 'png' : isPmtilesLayer(layer) && !style ? layer.tileFormat || 'png' : 'png';
  const query = style ? `?style=${encodeURIComponent(style)}` : '';
  const tileSize = styleLayer ? layer.tileSize || 256 : 256;
  const scale = styleLayer && layer.scale > 1 ? layer.scale : 1;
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
  // Right-click: "What's here?", as on the 2D map. MapLibre does not fire it after a right-drag.
  mlMap.on('contextmenu', (e) => {
    e.originalEvent.preventDefault();
    if (geocoder.available) whatsHere(wrapLongitude(e.lngLat.lng), e.lngLat.lat);
  });
  mlMap.on('render', positionPlacePopup);
  view3dMarkPlace();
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
  // Right-click (not a right-drag, which zooms): "What's here?", as on the 2D map.
  handler.setInputAction((click) => {
    const ray = widget.camera.getPickRay(click.position);
    const hit = ray && widget.scene.globe.pick(ray, widget.scene);
    if (!hit || !geocoder.available) return;
    const c = Cesium.Cartographic.fromCartesian(hit);
    whatsHere(Cesium.Math.toDegrees(c.longitude), Cesium.Math.toDegrees(c.latitude));
  }, Cesium.ScreenSpaceEventType.RIGHT_CLICK);
  widget.scene.postRender.addEventListener(positionPlacePopup);
  view3dMarkPlace();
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

// ── Place search in 3D ─────────────────────────────────────────────────────────

/**
 * [west, south, east, north] in degrees around the 3D camera's target: what a 2D map of this size
 * would show at the same zoom. A tilted view sees further; this only ranks search results.
 */
function view3dExtent() {
  const camera = cameraFrom3d();
  const zoom = Number.isFinite(camera.zoom) ? Math.max(0, Math.min(28, camera.zoom)) : 2;
  const resolution = OL_ZOOM0_RESOLUTION / Math.pow(2, zoom);
  const [x, y] = ol.proj.fromLonLat([camera.lng, Math.max(-85, Math.min(85, camera.lat))]);
  const halfWidth = Math.min(WEB_MERCATOR_HALF, (resolution * (map3dEl.clientWidth || 800)) / 2);
  const halfHeight = (resolution * (map3dEl.clientHeight || 600)) / 2;
  return ol.proj.transformExtent(
    [
      x - halfWidth,
      Math.max(-WEB_MERCATOR_HALF, y - halfHeight),
      x + halfWidth,
      Math.min(WEB_MERCATOR_HALF, y + halfHeight)
    ],
    'EPSG:3857',
    'EPSG:4326'
  );
}

/**
 * Flies the 3D camera to a place, keeping its heading and tilt: close enough to show `extent`
 * (EPSG:3857, a search result's bounding box) or, without one, at street level.
 */
function view3dShowPlace(lon, lat, extent) {
  const camera = cameraFrom3d();
  const view = map.getView();
  const size = [Math.max(100, map3dEl.clientWidth - 120), Math.max(100, map3dEl.clientHeight - 120)];
  const zoom = extent
    ? Math.min(17, view.getZoomForResolution(view.getResolutionForExtent(extent, size)))
    : Math.max(Number.isFinite(camera.zoom) ? camera.zoom : 0, 16);
  if (view3d.mlMap) {
    view3d.mlMap.flyTo({ center: [lon, lat], zoom: Math.max(0, zoom - 1), duration: 1200 });
  } else if (view3d.widget && window.Cesium) {
    const Cesium = window.Cesium;
    const w = view3d.widget;
    w.camera.flyToBoundingSphere(new Cesium.BoundingSphere(Cesium.Cartesian3.fromDegrees(lon, lat, 0), 0), {
      offset: new Cesium.HeadingPitchRange(w.camera.heading, w.camera.pitch, cesiumRangeFor({ lat, zoom })),
      duration: 1.5
    });
  }
}

/**
 * Shows the marked place (geocoder.place) in the open 3D scene — the dot and, when it has one, the
 * popup — or removes them.
 */
function view3dMarkPlace() {
  const place = geocoder.place;
  if (view3d.placePopup) view3d.placePopup.remove();
  view3d.placePopup = null;
  if (view3d.mlMap) {
    if (view3d.placeMarker) view3d.placeMarker.remove();
    view3d.placeMarker = place
      ? new view3d.maplibre.Marker({ element: placeDot() }).setLngLat([place.lon, place.lat]).addTo(view3d.mlMap)
      : null;
  } else if (view3d.widget && window.Cesium) {
    const Cesium = window.Cesium;
    const scene = view3d.widget.scene;
    const position = place && Cesium.Cartesian3.fromDegrees(place.lon, place.lat);
    if (!place) {
      if (view3d.placeMarker) scene.primitives.remove(view3d.placeMarker);
      view3d.placeMarker = null;
    } else if (view3d.placeMarker) {
      // Moved, not rebuilt: a new billboard is blank until its image is in the texture atlas.
      view3d.placeMarker.get(0).position = position;
    } else {
      view3d.placeMarker = scene.primitives.add(new Cesium.BillboardCollection({ scene }));
      view3d.placeMarker.add({
        position,
        image: placeDot(),
        // On the terrain, and drawn over it: a dot at sea level would sit beside the place.
        heightReference: Cesium.HeightReference.CLAMP_TO_GROUND,
        disableDepthTestDistance: Number.POSITIVE_INFINITY
      });
    }
    scene.requestRender();
  } else {
    return;
  }
  if (!place || !place.html) return;
  const el = document.createElement('div');
  el.className = 'geocode-popup';
  el.innerHTML = place.html; // built and escaped by the geocoder's showPopup
  el.style.position = 'absolute';
  el.style.zIndex = '5';
  // Its arrow tip just above the dot.
  el.style.transform = 'translate(-50%, calc(-100% - 16px))';
  el.addEventListener('click', (e) => {
    if (e.target.closest('.geocode-popup-close')) hidePopup();
  });
  map3dEl.appendChild(el);
  view3d.placePopup = el;
  positionPlacePopup();
}

/** Keeps the popup over its place as the camera moves (runs after every rendered frame). */
function positionPlacePopup() {
  const el = view3d.placePopup;
  const place = geocoder.place;
  if (!el || !place) return;
  let point = null;
  if (view3d.mlMap) {
    point = view3d.mlMap.project([place.lon, place.lat]); // on the terrain
  } else if (view3d.widget && window.Cesium) {
    const Cesium = window.Cesium;
    const scene = view3d.widget.scene;
    const height = scene.globe.getHeight(Cesium.Cartographic.fromDegrees(place.lon, place.lat)) || 0;
    const position = Cesium.Cartesian3.fromDegrees(place.lon, place.lat, height);
    const occluder = new Cesium.EllipsoidalOccluder(scene.globe.ellipsoid, scene.camera.positionWC);
    // Not for a place on the far side of the globe or behind the camera.
    point = occluder.isPointVisible(position) ? scene.cartesianToCanvasCoordinates(position) : null;
  }
  el.classList.toggle('hidden', !point);
  if (point) {
    el.style.left = `${point.x}px`;
    el.style.top = `${point.y}px`;
  }
}

/** The 2D map's place marker (red dot, white rim), as a canvas both renderers can show. */
function placeDot() {
  const canvas = document.createElement('canvas');
  canvas.width = canvas.height = 18;
  const g = canvas.getContext('2d');
  g.beginPath();
  g.arc(9, 9, 7, 0, 2 * Math.PI);
  g.fillStyle = '#d9534f';
  g.fill();
  g.lineWidth = 2;
  g.strokeStyle = '#fff';
  g.stroke();
  return canvas;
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
