'use strict';
// The cache stats box.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Cache stats ───────────────────────────────────────────────────────────────

/** Latest GET /stats payload; per-layer figures are keyed by layer id. */
let cacheStats = { totals: null, layers: {} };
let cacheStatsEl;

function initStats() {
  cacheStatsEl = document.getElementById('cache-stats');
}

/**
 * Loads GET /stats and repaints anything showing cache figures. Sent with credentials so a
 * logged-in user sees their restricted layers; the response is already filtered by read access,
 * so whatever comes back is what this caller is allowed to know about.
 */
async function loadStats() {
  try {
    const stats = await apiJson('/stats');
    cacheStats = {
      totals: {
        cachedTiles: stats.cachedTiles,
        cachedBytes: stats.cachedBytes,
        tilesServed: stats.tilesServedByInstance,
      },
      layers: Object.fromEntries((stats.layers || []).map((l) => [l.name, l])),
    };
  } catch (e) {
    return; // Stats are decoration; a failure must not disturb the map.
  }
  renderCacheStats();
  // Keep the manage-layers list in step, but never yank the user out of the edit form.
  if (isLayerListShowing()) renderLayerManagerList();
}

function renderCacheStats() {
  const totals = cacheStats.totals;
  if (!totals) {
    cacheStatsEl.classList.add('hidden');
    return;
  }
  cacheStatsEl.innerHTML = [
    ['Cached', `${formatCount(totals.cachedTiles)} tiles`],
    ['Size', formatBytes(totals.cachedBytes)],
    ['Served', formatCount(totals.tilesServed)],
  ]
    .map(
      ([label, value]) =>
        `<span><span class="cache-stat-label">${label}</span>` +
        `<span class="cache-stat-value">${escapeHtml(value)}</span></span>`
    )
    .join('');
  cacheStatsEl.classList.remove('hidden');
}

/** Cached tiles/bytes for one layer, or null when /stats did not report it. */
function layerStats(layerId) {
  return cacheStats.layers[layerId] || null;
}
