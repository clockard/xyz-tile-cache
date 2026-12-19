'use strict';
// The downloads panel: preloads and export jobs.
// Classic script: shares top-level declarations with the other js/*.js files.

// ── Downloads panel ───────────────────────────────────────────────────────────

let downloadsPollInterval = null;
/** The preloads last shown, with `bounds` = [w, s, e, n]. */
let currentDownloads = [];
// Id of the preload showing an inline "are you sure?" row. Keyed by id rather than list position
// so the 5s downloads poll can re-render underneath a pending confirmation without losing it.
let preloadDeleteConfirm = null;
let downloadsBtn, downloadsPanel, downloadsList, exportsSection, exportsList;

/** Binds the Downloads button and the panel's preload and export lists. */
function initDownloads() {
  downloadsBtn = document.getElementById('downloads-btn');
  downloadsPanel = document.getElementById('downloads-panel');
  downloadsList = document.getElementById('downloads-list');
  exportsSection = document.getElementById('exports-section');
  exportsList = document.getElementById('exports-list');

  downloadsBtn.addEventListener('click', toggleDownloadsPanel);
  document.getElementById('close-downloads').addEventListener('click', closeDownloadsPanel);
  downloadsList.addEventListener('click', onDownloadsClick);
  exportsList.addEventListener('click', (e) => {
    const btn = e.target.closest('.export-download-btn');
    if (!btn) return;
    downloadExportJob(btn.dataset.jobId, btn.dataset.filename);
  });
}

function onDownloadsClick(e) {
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
}

function toggleDownloadsPanel() {
  if (downloadsPanel.classList.contains('open')) {
    closeDownloadsPanel();
  } else {
    openDownloadsPanel();
  }
}

function openDownloadsPanel() {
  downloadsPanel.classList.add('open');
  downloadsBtn.classList.add('active');
  loadDownloads();
  startDownloadPolling();
}

function closeDownloadsPanel() {
  downloadsPanel.classList.remove('open');
  downloadsBtn.classList.remove('active');
  preloadDeleteConfirm = null;
  clearDownloadBbox();
  stopDownloadPolling();
}

function startDownloadPolling() {
  stopDownloadPolling();
  downloadsPollInterval = setInterval(loadDownloads, 5000);
}

function stopDownloadPolling() {
  if (downloadsPollInterval !== null) {
    clearInterval(downloadsPollInterval);
    downloadsPollInterval = null;
  }
}

async function loadDownloads() {
  // Stats ride along with the poll: a running preload is the main thing that moves the totals.
  await Promise.all([loadPreloads(), loadExportJobs(), loadStats()]);
}

/**
 * Re-fetch after a login/logout so the admin-only delete buttons appear or disappear immediately
 * instead of on the next 5s poll. The poll only runs while the panel is open, so neither does this.
 */
async function refreshDownloadsIfOpen() {
  preloadDeleteConfirm = null;
  if (downloadsPanel.classList.contains('open')) await loadDownloads();
}

async function loadPreloads() {
  try {
    renderDownloads(await apiJson('/preloads'));
  } catch (e) {
    downloadsList.innerHTML = '<li class="empty-state">Preloads unavailable</li>';
  }
}

async function loadExportJobs() {
  if (!isLoggedIn()) {
    exportsSection.classList.add('hidden');
    exportsList.innerHTML = '';
    return;
  }
  try {
    renderExportJobs(await apiJson('/exports'));
  } catch (e) {
    exportsSection.classList.add('hidden');
  }
}

function renderExportJobs(jobs) {
  if (!jobs || jobs.length === 0) {
    exportsSection.classList.add('hidden');
    exportsList.innerHTML = '';
    return;
  }
  exportsSection.classList.remove('hidden');
  const statusLabels = { PENDING: 'Pending', RUNNING: 'Building…', DONE: 'Ready', FAILED: 'Failed' };
  exportsList.innerHTML = jobs.map((job) => {
    const statusLabel = statusLabels[job.status] || job.status;
    const statusClass = job.status.toLowerCase();
    const actionHtml = job.status === 'DONE'
      ? `<button class="export-download-btn" data-job-id="${escapeHtml(job.id)}" data-filename="${escapeHtml(job.filename || '')}">Download</button>`
      : job.status === 'FAILED' && job.error
        ? `<div class="export-error">${escapeHtml(job.error)}</div>`
        : '';
    return `<li class="export-item">
      <div class="export-item-header">
        <span class="export-filename">${escapeHtml(job.filename || job.id)}</span>
        <span class="export-status-badge ${statusClass}">${escapeHtml(statusLabel)}</span>
      </div>
      ${actionHtml}
    </li>`;
  }).join('');
}

// Exports run past 100 MB. Reading one into a Blob puts the whole archive in the page before any
// of it reaches disk, and past a certain size the browser abandons the response -- a 200 in the
// network log followed by ERR_FAILED. The bytes themselves arrive fine, so piping the body to a
// file handle instead keeps the page's memory flat whatever the size. Browsers without the File
// System Access API still take the Blob path, which holds up at the sizes it can manage.
/** The save-picker file type for an export's file name. */
function saveTypeFor(name) {
  if (name.endsWith('.mbtiles')) {
    return { description: 'MBTiles', accept: { 'application/vnd.sqlite3': ['.mbtiles'] } };
  }
  if (name.endsWith('.pmtiles')) {
    return { description: 'PMTiles', accept: { 'application/vnd.pmtiles': ['.pmtiles'] } };
  }
  return { description: 'Zip archive', accept: { 'application/zip': ['.zip'] } };
}

async function downloadExportJob(jobId, filename) {
  const name = filename || ('tile-export-' + Date.now() + '.zip');
  let handle = null;
  if (window.showSaveFilePicker) {
    try {
      // Asked for before the fetch: the picker needs the click's user activation, and an awaited
      // request would have outlived it by the time it returned.
      handle = await window.showSaveFilePicker({
        suggestedName: name,
        types: [saveTypeFor(name)]
      });
    } catch (e) {
      if (e.name === 'AbortError') return;
      handle = null;
    }
  }
  try {
    const dlResp = await api(`/exports/${encodeURIComponent(jobId)}/download`, { what: 'Download' });
    if (handle) {
      await dlResp.body.pipeTo(await handle.createWritable());
    } else {
      const blob = await dlResp.blob();
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = name;
      document.body.appendChild(a);
      a.click();
      a.remove();
      // Revoked on a later tick: browsers start reading the object URL asynchronously after the
      // click, and tearing it down in the same tick can cancel the save.
      setTimeout(() => URL.revokeObjectURL(url), 60_000);
    }
    loadDownloads();
  } catch (e) {
    showToast(e instanceof ApiError ? e.message : 'Download failed', 'error');
  }
}

function renderDownloads(preloads) {
  if (!preloads || preloads.length === 0) {
    currentDownloads = [];
    downloadsList.innerHTML = '<li class="empty-state">No preloads yet</li>';
    return;
  }

  currentDownloads = preloads.map((p) => ({
    ...p,
    bounds: bboxToBounds(p.boundingBox)
  }));

  downloadsList.innerHTML = currentDownloads.map((p, i) => {
    const date = p.createdAt ? new Date(p.createdAt).toLocaleString() : 'Unknown date';
    const sizeLine = p.sizeBytes != null ? `${formatBytes(p.sizeBytes)} &bull; ` : '';
    const hasBbox = Array.isArray(p.bounds) && p.bounds.length === 4;
    const boundsLine = hasBbox
      ? `W ${p.bounds[0].toFixed(2)} S ${p.bounds[1].toFixed(2)} ` +
        `E ${p.bounds[2].toFixed(2)} N ${p.bounds[3].toFixed(2)}<br>`
      : '';
    const hint = hasBbox ? ' title="Click to show on map"' : '';
    const layerLabels = buildLayerLabels(p);
    const layersLine = layerLabels.length
      ? `<div class="download-layers">${layerLabels.map((l) => `<span class="layer-chip">${escapeHtml(l)}</span>`).join('')}</div>`
      : '';
    const isPublic =
      (!p.allowedUsers || p.allowedUsers.length === 0) &&
      (!p.allowedGroups || p.allowedGroups.length === 0);
    const accessLine = isAdmin() && !isPublic
      ? `<div class="download-access">Restricted</div>`
      : '';

    return `<li class="download-item" data-index="${i}" data-id="${escapeHtml(p.id || '')}"${hint}>
      <div class="download-item-header">
        <div class="download-name">${escapeHtml(p.name || '(unnamed)')}${accessLine}</div>
        ${preloadStatusBadge(p)}
      </div>
      ${layersLine}
      ${preloadProgressHtml(p)}
      <div class="download-meta">
        ${sizeLine}Zoom &le; ${p.maxZoom}<br>
        ${boundsLine}${date}
      </div>
      ${preloadErrorHtml(p)}
      ${preloadActionsHtml(p)}
    </li>`;
  }).join('');
  // Widths go through the CSSOM rather than inline style attributes, which a strict CSP blocks.
  downloadsList.querySelectorAll('[data-percent]').forEach((bar) => {
    bar.style.width = `${bar.dataset.percent}%`;
  });
}

const PRELOAD_STATUS_LABELS = {
  PENDING: 'Queued',
  RUNNING: 'Running',
  DONE: 'Done',
  FAILED: 'Failed'
};

function preloadStatusBadge(p) {
  if (!p.status) return '';
  const label = PRELOAD_STATUS_LABELS[p.status] || p.status;
  return `<span class="status-badge ${escapeHtml(p.status.toLowerCase())}">${escapeHtml(label)}</span>`;
}

/**
 * Tile progress bar. Only raster preloads report counts — a vector extract has no intermediate
 * progress, so `progress` is null there and the status badge carries the whole story. A finished
 * job shows its tile tally as text rather than a permanently full bar.
 */
function preloadProgressHtml(p) {
  const progress = p.progress;
  if (!progress || !progress.totalTiles) return '';
  const failedNote = progress.failedTiles
    ? ` &bull; ${formatCount(progress.failedTiles)} failed`
    : '';
  if (p.status === 'DONE') {
    return `<div class="preload-progress-text">${formatCount(progress.completedTiles ?? 0)} tiles cached${failedNote}</div>`;
  }
  const percent = Math.max(0, Math.min(100, progress.percentComplete || 0));
  const barClass = p.status === 'FAILED' ? 'preload-progress-bar failed' : 'preload-progress-bar';
  return `<div class="preload-progress">
      <div class="preload-progress-track"><div class="${barClass}" data-percent="${percent}"></div></div>
      <div class="preload-progress-text">
        ${percent}% &bull; ${formatCount(progress.completedTiles ?? 0)} / ${formatCount(progress.totalTiles)} tiles${failedNote}
      </div>
    </div>`;
}

/** Why a preload failed, or what a queued one waits for (another PMTiles download). */
function preloadErrorHtml(p) {
  if (!p.errorMessage) return '';
  if (p.status === 'FAILED') return `<div class="preload-error">${escapeHtml(p.errorMessage)}</div>`;
  return p.status === 'PENDING' ? `<div class="preload-note">${escapeHtml(p.errorMessage)}</div>` : '';
}

/**
 * Delete affordance for a preload. DELETE /preloads/{id} is gated on the admin role server-side,
 * so non-admins get no button rather than one that always fails 401.
 */
function preloadActionsHtml(p) {
  if (!isAdmin() || !p.id) return '';
  if (preloadDeleteConfirm !== p.id) {
    return `<div class="download-actions">
      <button class="download-delete-btn" title="Remove this preload from the list">Delete</button>
    </div>`;
  }
  // Deleting cancels a running job, but only stops further work: tiles already written stay in
  // the cache. Say so rather than implying this frees disk.
  const runningNote =
    p.status === 'RUNNING' || p.status === 'PENDING'
      ? 'This stops the download in progress. '
      : '';
  return `<div class="download-confirm">
    <div class="download-confirm-text">Remove from the list? ${runningNote}Cached tiles are kept.</div>
    <div class="download-actions">
      <button class="btn-danger download-confirm-del">Remove</button>
      <button class="download-cancel-del">Cancel</button>
    </div>
  </div>`;
}

async function executeDeletePreload(id) {
  try {
    await api(`/preloads/${encodeURIComponent(id)}`, { method: 'DELETE', what: 'Delete' });
    preloadDeleteConfirm = null;
    showToast('Preload removed', 'success');
    await loadDownloads();
  } catch (e) {
    if (e.status !== 404) {
      showToast(e.message, 'error');
      return;
    }
    // Someone else removed it, or the poll is showing a stale list — resync either way.
    showToast('Preload not found', 'error');
    preloadDeleteConfirm = null;
    await loadDownloads();
  }
}


function buildLayerLabels(p) {
  if (!Array.isArray(p.layers)) return [];
  return p.layers.map((id) => {
    const l = layerMap[id];
    return l ? (l.name || id) : id;
  });
}

function bboxToBounds(bbox) {
  if (!bbox) return null;
  return [bbox.west, bbox.south, bbox.east, bbox.north];
}
