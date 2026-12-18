'use strict';
// OpenLayers style for Protomaps-schema vector tiles.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Vector tile style (Protomaps LIGHT theme) ─────────────────────────────────

const EARTH_STYLE = new ol.style.Style({ fill: new ol.style.Fill({ color: '#e2dfda' }), zIndex: 1 });

const WATER_STYLE = new ol.style.Style({
  fill: new ol.style.Fill({ color: '#80deea' }),
  zIndex: 3
});

const TRANSIT_RAIL = new ol.style.Style({
  stroke: new ol.style.Stroke({ color: '#a7b1b3', width: 1.5 }),
  zIndex: 6
});
const TRANSIT_OTHER = new ol.style.Style({
  stroke: new ol.style.Stroke({ color: '#a7b1b3', width: 1, lineDash: [6, 4] }),
  zIndex: 6
});

const BOUNDARY_COUNTRY = new ol.style.Style({
  stroke: new ol.style.Stroke({ color: '#adadad', width: 1.5, lineDash: [8, 4] }),
  zIndex: 7
});
const BOUNDARY_REGION = new ol.style.Style({
  stroke: new ol.style.Stroke({ color: '#adadad', width: 1, lineDash: [8, 6] }),
  zIndex: 7
});

const LANDUSE_COLORS = {
  park: '#9cd3b4',            grass: '#9cd3b4',            meadow: '#9cd3b4',
  village_green: '#9cd3b4',   recreation_ground: '#9cd3b4', garden: '#9cd3b4',
  national_park: '#9cd3b4',   protected_area: '#9cd3b4',   nature_reserve: '#9cd3b4',
  golf_course: '#9cd3b4',     cemetery: '#cfddd5',
  forest: '#a0d9a0',          wood: '#a0d9a0',
  scrub: '#99d2bb',
  farmland: '#e2dfda',        farm: '#e2dfda',             allotments: '#cfddd5',
  farmyard: '#e2dfda',
  industrial: '#d1dde1',      commercial: '#e2dfda',       retail: '#e2dfda',
  residential: '#e3e0d4',     pedestrian: '#e3e0d4',
  school: '#e4ded7',          college: '#e4ded7',          university: '#e4ded7',
  hospital: '#e4dad9',        clinic: '#e4dad9',
  beach: '#e8e4d0',           sand: '#e8e4d0',
  wetland: '#9cd3b4',         marsh: '#9cd3b4',
  parking: '#e0e0e0',         aerodrome: '#dadbdf',        military: '#dcdcdc',
  zoo: '#c6dcdc'
};

// Colors match OSM Carto standard stylesheet
const ROAD_SPECS = {
  highway:       { fill: '#e892a2', case_: '#c0516b', base: 6 },
  motorway:      { fill: '#e892a2', case_: '#c0516b', base: 6 },
  motorway_link: { fill: '#e892a2', case_: '#c0516b', base: 4 },
  trunk:         { fill: '#f9b29c', case_: '#c84816', base: 5 },
  trunk_link:    { fill: '#f9b29c', case_: '#c84816', base: 3.5 },
  primary:       { fill: '#fcd966', case_: '#a06b00', base: 4.5 },
  primary_link:  { fill: '#fcd966', case_: '#a06b00', base: 3 },
  major_road:    { fill: '#fcd966', case_: '#a06b00', base: 4.5 },
  secondary:     { fill: '#f7fabf', case_: '#707d05', base: 3.5 },
  secondary_link:{ fill: '#f7fabf', case_: '#707d05', base: 2.5 },
  tertiary:      { fill: '#ffffff', case_: '#8f8f8f', base: 3 },
  tertiary_link: { fill: '#ffffff', case_: '#8f8f8f', base: 2 },
  minor_road:    { fill: '#ffffff', case_: '#c0c0c0', base: 2 },
  residential:   { fill: '#ffffff', case_: '#c0c0c0', base: 2 },
  service:       { fill: '#f5f5f5', case_: '#d0d0d0', base: 1 },
  track:         { fill: '#a0a0a0', case_: null, base: 1.5, dash: [6, 3] },
  path:          { fill: '#a0a0a0', case_: null, base: 1,   dash: [4, 3] },
  footway:       { fill: '#a0a0a0', case_: null, base: 1,   dash: [4, 2] },
  cycleway:      { fill: '#6699cc', case_: null, base: 1,   dash: [4, 4] },
  ferry:         { fill: '#80deea', case_: null, base: 1.5, dash: [12, 6] }
};

const MAIN_ROAD_KINDS = new Set(['highway', 'motorway', 'trunk', 'major_road', 'primary']);
const HIGH_ZOOM_KINDS = new Set(['path', 'footway', 'cycleway', 'service', 'residential']);

// zIndex bands: cases 10-17, fills 20-27, labels 30-37
const ROAD_IMPORTANCE = {
  highway: 7, motorway: 7,
  trunk: 6,   major_road: 6,
  motorway_link: 5, trunk_link: 5, primary: 5,
  primary_link: 4,
  secondary: 3, secondary_link: 3,
  tertiary: 2, tertiary_link: 2,
  minor_road: 1, residential: 1,
  service: 0, track: 0, path: 0, footway: 0, cycleway: 0, ferry: 0
};

function roadStyles(kind, z) {
  if (z < 5 && !MAIN_ROAD_KINDS.has(kind)) return null;
  if (z < 7 && !MAIN_ROAD_KINDS.has(kind) && kind !== 'secondary') return null;
  if (z < 10 && HIGH_ZOOM_KINDS.has(kind)) return null;

  const spec = ROAD_SPECS[kind] || ROAD_SPECS['minor_road'];
  const scale = z >= 15 ? 2.0 : z >= 14 ? 1.4 : z >= 12 ? 0.9 : z >= 10 ? 0.55 : z >= 8 ? 0.4 : z >= 6 ? 0.3 : 0.2;
  const fillWidth = spec.base * scale;
  const importance = ROAD_IMPORTANCE[kind] ?? 0;

  if (spec.dash) {
    return new ol.style.Style({
      stroke: new ol.style.Stroke({ color: spec.fill, width: fillWidth, lineDash: spec.dash }),
      zIndex: 20 + importance
    });
  }

  const caseWidth = fillWidth + (z >= 12 ? 2.5 : 1.5);
  return [
    new ol.style.Style({ stroke: new ol.style.Stroke({ color: spec.case_, width: caseWidth }), zIndex: 10 + importance }),
    new ol.style.Style({ stroke: new ol.style.Stroke({ color: spec.fill, width: fillWidth }), zIndex: 20 + importance })
  ];
}

function getLabel(feature) {
  return feature.get('name:en') || feature.get('name');
}

// Protomaps provides kind (broad: 'highway','major_road','minor_road') and
// kind_detail (specific: 'motorway','trunk','primary'...). Check both so the
// thresholds work regardless of which field carries the road classification.
function roadLabelMinZoom(kind, kindDetail) {
  if (HIGH_ZOOM_KINDS.has(kind) || HIGH_ZOOM_KINDS.has(kindDetail)) return 14;
  if (MAIN_ROAD_KINDS.has(kind) || MAIN_ROAD_KINDS.has(kindDetail)) return 8;
  if (kind === 'secondary' || kindDetail === 'secondary' ||
      kind === 'secondary_link' || kindDetail === 'secondary_link') return 10;
  return 12;
}

function roadNameStyle(feature, z) {
  const name = getLabel(feature);
  if (!name) return null;
  const kind = feature.get('kind') || '';
  const kindDetail = feature.get('kind_detail') || '';
  if (z < roadLabelMinZoom(kind, kindDetail)) return null;
  const importance = ROAD_IMPORTANCE[kind] ?? ROAD_IMPORTANCE[kindDetail] ?? 0;
  const fontSize = z >= 14 ? 11 : 10;
  return new ol.style.Style({
    text: new ol.style.Text({
      text: name,
      font: `${fontSize}px Arial, sans-serif`,
      fill: new ol.style.Fill({ color: '#555' }),
      stroke: new ol.style.Stroke({ color: '#ffffff', width: 3 }),
      placement: 'line',
      overflow: false
    }),
    zIndex: 30 + importance
  });
}

// Route number shields (ref property). Protomaps includes ref on highway features
// at low zoom levels, so shields can appear from z6 for major roads.
// Uses backgroundFill/backgroundStroke to create a badge appearance.
function roadShieldStyle(feature, z, kind, kindDetail) {
  const ref = feature.get('ref');
  if (!ref) return null;
  const isMain = MAIN_ROAD_KINDS.has(kind) || MAIN_ROAD_KINDS.has(kindDetail);
  const isTrunkish = kind === 'trunk' || kindDetail === 'trunk' ||
                     kind === 'highway' || kindDetail === 'motorway';
  if (isMain && z < 6) return null;
  if (!isMain && z < 10) return null;

  const spec = ROAD_SPECS[kindDetail] || ROAD_SPECS[kind] || ROAD_SPECS['minor_road'];
  // Pick text color: dark on light fills (yellow/white), light on dark fills
  const textColor = (spec.fill === '#e892a2' || spec.fill === '#f9b29c') ? '#ffffff' : '#333333';

  return new ol.style.Style({
    text: new ol.style.Text({
      text: String(ref),
      font: `bold ${z >= 10 ? 10 : 9}px Arial, sans-serif`,
      fill: new ol.style.Fill({ color: textColor }),
      backgroundFill: new ol.style.Fill({ color: spec.fill }),
      backgroundStroke: new ol.style.Stroke({ color: spec.case_ || '#999', width: 1 }),
      padding: [1, 3, 1, 3],
      placement: 'point',
      overflow: true
    }),
    zIndex: 38 + (ROAD_IMPORTANCE[kind] ?? ROAD_IMPORTANCE[kindDetail] ?? 0)
  });
}

const PLACE_SPECS = {
  continent:     { minZ: 0,  maxSize: 16, minSize: 13, weight: '700', color: '#a3a3a3', upper: true },
  macroregion:   { minZ: 2,  maxSize: 14, minSize: 12, weight: '600', color: '#b3b3b3', upper: true },
  country:       { minZ: 1,  maxSize: 18, minSize: 13, weight: '700', color: '#a3a3a3', upper: true },
  region:        { minZ: 4,  maxSize: 15, minSize: 12, weight: '600', color: '#b3b3b3', upper: true },
  state:         { minZ: 4,  maxSize: 15, minSize: 12, weight: '600', color: '#b3b3b3', upper: true },
  province:      { minZ: 4,  maxSize: 15, minSize: 12, weight: '600', color: '#b3b3b3', upper: true },
  county:        { minZ: 7,  maxSize: 13, minSize: 11, weight: '500', color: '#999999', upper: true },
  macrocounty:   { minZ: 6,  maxSize: 13, minSize: 11, weight: '500', color: '#b3b3b3', upper: true },
  city:          { minZ: 3,  maxSize: 18, minSize: 14, weight: '700', color: '#5c5c5c' },
  town:          { minZ: 8,  maxSize: 14, minSize: 12, weight: '500', color: '#5c5c5c' },
  village:       { minZ: 11, maxSize: 12, minSize: 11, weight: '400', color: '#5c5c5c' },
  hamlet:        { minZ: 12, maxSize: 11, minSize: 10, weight: '400', color: '#7c7c7c' },
  suburb:        { minZ: 12, maxSize: 12, minSize: 11, weight: '400', color: '#8f8f8f' },
  neighborhood:  { minZ: 13, maxSize: 11, minSize: 10, weight: '400', color: '#8f8f8f' },
  neighbourhood: { minZ: 13, maxSize: 11, minSize: 10, weight: '400', color: '#8f8f8f' },
  locality:      { minZ: 3,  maxSize: 16, minSize: 10, weight: '400', color: '#5c5c5c' }
};

// Protomaps encodes all settlements (cities, towns, villages) as kind=locality and
// uses pmap:min_zoom per-feature to distinguish importance (2=major city, 12=hamlet).
// Tiles are already filtered by zoom, so defaulting to 2 is safe — at z5 only major
// cities are present in the tile data at all.
function localityStyle(feature, z, name) {
  const featureMinZ = feature.get('pmap:min_zoom') ?? feature.get('min_zoom') ?? 2;
  if (z < featureMinZ) return null;
  const importance = Math.max(0, 12 - featureMinZ);
  const fontSize = Math.round(10 + importance * 0.55 + Math.min(1, (z - featureMinZ) / 4) * 3);
  const weight = featureMinZ <= 4 ? '700' : featureMinZ <= 7 ? '600' : featureMinZ <= 9 ? '500' : '400';
  const color = featureMinZ <= 7 ? '#4a4a4a' : '#5c5c5c';
  return new ol.style.Style({
    text: new ol.style.Text({
      text: name,
      font: `${weight} ${fontSize}px Arial, sans-serif`,
      fill: new ol.style.Fill({ color }),
      stroke: new ol.style.Stroke({ color: '#e0e0e0', width: 3 }),
      overflow: true,
      placement: 'point'
    })
  });
}

function placeStyle(feature, z) {
  const name = getLabel(feature);
  if (!name) return null;
  const kind = feature.get('kind') || '';

  // Protomaps uses locality for all settlements; delegate to per-feature zoom
  if (kind === 'locality' || kind === 'neighbourhood' || kind === 'neighborhood') {
    return localityStyle(feature, z, name);
  }

  const spec = PLACE_SPECS[kind];
  if (!spec) return null;
  if (z < spec.minZ) return null;

  const t = Math.min(1, (z - spec.minZ) / 4);
  const fontSize = Math.round(spec.minSize + t * (spec.maxSize - spec.minSize));

  return new ol.style.Style({
    text: new ol.style.Text({
      text: spec.upper ? name.toUpperCase() : name,
      font: `${spec.weight} ${fontSize}px Arial, sans-serif`,
      fill: new ol.style.Fill({ color: spec.color }),
      stroke: new ol.style.Stroke({ color: '#e0e0e0', width: 3 }),
      overflow: true,
      placement: 'point'
    })
  });
}

function buildingStyle(feature, z) {
  if (z < 13) return null;
  const alpha = Math.min(1, 0.55 + (z - 13) * 0.25).toFixed(2);
  const styles = [
    new ol.style.Style({
      fill: new ol.style.Fill({ color: `rgba(210,200,185,${alpha})` }),
      stroke: new ol.style.Stroke({ color: `rgba(120,105,90,${alpha})`, width: 1 }),
      zIndex: 8
    })
  ];
  if (z >= 15) {
    const name = getLabel(feature);
    if (name) {
      styles.push(new ol.style.Style({
        text: new ol.style.Text({
          text: name,
          font: '10px Arial, sans-serif',
          fill: new ol.style.Fill({ color: '#555' }),
          stroke: new ol.style.Stroke({ color: 'rgba(255,255,255,0.85)', width: 2 }),
          overflow: true
        })
      }));
    }
  }
  if (z >= 17) {
    const hnum = feature.get('housenumber') || feature.get('addr:housenumber');
    if (hnum) {
      styles.push(new ol.style.Style({
        text: new ol.style.Text({
          text: String(hnum),
          font: '9px Arial, sans-serif',
          fill: new ol.style.Fill({ color: '#888' }),
          stroke: new ol.style.Stroke({ color: 'rgba(255,255,255,0.9)', width: 2 }),
          overflow: true
        })
      }));
    }
  }
  return styles;
}

function vectorStyleFn(feature, resolution) {
  const z = Math.log2(156543.03392804103 / resolution);
  const layerName = feature.get('layer');
  const kind = feature.get('kind') || '';

  switch (layerName) {
    case 'earth':     return EARTH_STYLE;
    case 'landuse': {
      const color = LANDUSE_COLORS[kind];
      return color ? new ol.style.Style({ fill: new ol.style.Fill({ color }), zIndex: 2 }) : null;
    }
    case 'water': {
      const wname = getLabel(feature);
      if (!wname || z < 6) return WATER_STYLE;
      return [
        WATER_STYLE,
        new ol.style.Style({
          text: new ol.style.Text({
            text: wname,
            font: `italic ${z >= 10 ? 11 : 10}px Arial, sans-serif`,
            fill: new ol.style.Fill({ color: '#728dd4' }),
            stroke: new ol.style.Stroke({ color: 'rgba(255,255,255,0.85)', width: 2 }),
            overflow: true
          })
        })
      ];
    }
    case 'roads': {
      const kindDetail = feature.get('kind_detail') || '';
      const geomStyle = roadStyles(kind, z);
      const nameStyle = roadNameStyle(feature, z);
      const shieldStyle = roadShieldStyle(feature, z, kind, kindDetail);
      if (!geomStyle && !nameStyle && !shieldStyle) return null;
      const arr = Array.isArray(geomStyle) ? [...geomStyle] : (geomStyle ? [geomStyle] : []);
      if (nameStyle) arr.push(nameStyle);
      if (shieldStyle) arr.push(shieldStyle);
      return arr.length === 1 ? arr[0] : arr;
    }
    case 'buildings': return buildingStyle(feature, z);
    case 'places':    return placeStyle(feature, z);
    case 'pois': {
      if (z < 14) return null;
      const hnum = feature.get('housenumber');
      if (hnum && z >= 17) {
        return new ol.style.Style({
          text: new ol.style.Text({
            text: String(hnum),
            font: '9px Arial, sans-serif',
            fill: new ol.style.Fill({ color: '#888' }),
            stroke: new ol.style.Stroke({ color: 'rgba(255,255,255,0.9)', width: 2 }),
            overflow: true
          })
        });
      }
      const pname = getLabel(feature);
      if (!pname) return null;
      return new ol.style.Style({
        text: new ol.style.Text({
          text: pname,
          font: '10px Arial, sans-serif',
          fill: new ol.style.Fill({ color: '#5c5c5c' }),
          stroke: new ol.style.Stroke({ color: '#e0e0e0', width: 2.5 }),
          overflow: true
        })
      });
    }
    case 'addresses': {
      if (z < 17) return null;
      const hnum = feature.get('housenumber');
      if (!hnum) return null;
      return new ol.style.Style({
        text: new ol.style.Text({
          text: String(hnum),
          font: '9px Arial, sans-serif',
          fill: new ol.style.Fill({ color: '#888' }),
          stroke: new ol.style.Stroke({ color: 'rgba(255,255,255,0.9)', width: 2 }),
          overflow: true
        })
      });
    }
    case 'transit':
      return (kind === 'rail' || kind === 'subway') ? TRANSIT_RAIL : TRANSIT_OTHER;
    case 'boundaries':
      if (z < 3) return null;
      return kind === 'country' ? BOUNDARY_COUNTRY : BOUNDARY_REGION;
    default:          return null;
  }
}
