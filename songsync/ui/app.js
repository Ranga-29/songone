const $ = (id) => document.getElementById(id);

let currentState = null;
let lyricsVisible = false;
let currentTab = 'home';

async function api(path, method = 'GET', body = null) {
  const opts = { method, headers: {} };
  if (body !== null) {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(body);
  }
  const res = await fetch(path, opts);
  return res.json();
}

function fmtClock(ms) {
  const sec = Math.max(0, Math.floor((ms || 0) / 1000));
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return `${m}:${s < 10 ? '0' : ''}${s}`;
}

function switchTab(tab) {
  currentTab = tab;
  document.querySelectorAll('.nav-btn').forEach((b) => b.classList.toggle('active', b.dataset.tab === tab));
  document.querySelectorAll('.tab-view').forEach((v) => v.classList.toggle('active', v.id === `tab-${tab}`));
  if (tab === 'library') refreshLibrary();
}

document.querySelectorAll('.nav-btn').forEach((b) => {
  b.addEventListener('click', () => switchTab(b.dataset.tab));
});

function setLyricsVisible(vis) {
  lyricsVisible = vis;
  $('player-art-card').classList.toggle('hidden', vis);
  $('lyrics-panel').classList.toggle('hidden', !vis);
  $('player-lyrics-toggle').classList.toggle('active', vis);
  $('player-lyrics-toggle').textContent = vis ? 'Hide lyrics' : 'Lyrics';
}

$('player-art-card').addEventListener('click', () => setLyricsVisible(!lyricsVisible));
$('lyrics-close-btn').addEventListener('click', () => setLyricsVisible(false));
$('player-lyrics-toggle').addEventListener('click', () => setLyricsVisible(!lyricsVisible));
$('lyrics-alt-btn').addEventListener('click', () => api('/api/lyrics/alt', 'POST'));

$('home-identify-btn').addEventListener('click', async () => {
  await api('/api/identify', 'POST');
  switchTab('player');
});
$('player-identify-btn').addEventListener('click', () => api('/api/identify', 'POST'));
$('home-upload-btn').addEventListener('click', async () => {
  const r = await api('/api/upload/dialog', 'POST');
  if (r && r.ok) refreshLibrary();
});
$('home-settings-btn').addEventListener('click', openSettingsModal);
$('home-more-btn').addEventListener('click', openSettingsModal);

$('player-listen-btn').addEventListener('click', () => {
  if (!currentState) return;
  if (currentState.started) api('/api/pause', 'POST');
  else if (currentState.active) api('/api/stop', 'POST');
});

$('mini-expand').addEventListener('click', () => switchTab('player'));
$('mini-action-btn').addEventListener('click', () => api('/api/stop', 'POST'));
$('mini-dismiss-btn').addEventListener('click', () => api('/api/mini/dismiss', 'POST'));

// Online Search
let searchTimer = null;
async function doOnlineSearch() {
  const q = $('online-search-input').value.trim();
  if (!q) { $('online-search-results').innerHTML = ''; return; }
  const data = await api(`/api/search?q=${encodeURIComponent(q)}`);
  const list = $('online-search-results');
  list.innerHTML = '';
  (data.results || []).forEach((item) => {
    const row = document.createElement('div');
    row.className = 'list-item';
    row.innerHTML = `
      <div class="item-main">
        <div class="item-tile">${item.artwork_url ? `<img src="${item.artwork_url}" />` : '♫'}</div>
        <div style="min-width:0">
          <div class="item-title">${escapeHtml(item.title)} ${item.explicit ? '<span class="badge">E</span>' : ''}</div>
          <div class="item-sub">${escapeHtml(item.artist)}${item.album ? ' · ' + escapeHtml(item.album) : ''}</div>
        </div>
      </div>
      <button class="btn-secondary-sm">Play &amp; sync</button>`;
    row.querySelector('button').addEventListener('click', async () => {
      await api('/api/play/search', 'POST', item);
      switchTab('player');
    });
    list.appendChild(row);
  });
}
$('online-search-btn').addEventListener('click', doOnlineSearch);
$('online-search-input').addEventListener('input', () => {
  clearTimeout(searchTimer);
  searchTimer = setTimeout(doOnlineSearch, 450);
});

// 3-Dot Player Menu + Vertical Volume Slider
const pop = $('player-menu-popup');
$('player-more-btn').addEventListener('click', (e) => {
  e.stopPropagation();
  if (!pop.classList.contains('hidden')) {
    pop.classList.add('hidden');
    return;
  }
  const rect = e.currentTarget.getBoundingClientRect();
  pop.classList.remove('hidden');
  const pw = pop.offsetWidth || 250;
  const ph = pop.offsetHeight || 260;
  const x = Math.max(12, Math.min(window.innerWidth - pw - 12, rect.right - pw));
  const y = rect.bottom + 8 + ph > window.innerHeight ? Math.max(12, rect.top - ph - 8) : rect.bottom + 8;
  pop.style.left = `${x}px`;
  pop.style.top = `${y}px`;
});
document.addEventListener('click', (e) => {
  if (!pop.contains(e.target) && e.target !== $('player-more-btn')) pop.classList.add('hidden');
});

pop.querySelectorAll('.pop-item').forEach((btn) => {
  btn.addEventListener('click', () => {
    pop.classList.add('hidden');
    const act = btn.dataset.act;
    if (act === 'timing') openTimingModal();
    else if (act === 'audio') openSettingsModal();
    else if (act === 'details') openTrackDetailsModal();
    else if (act === 'mark') api('/api/mark', 'POST');
    else if (act === 'home') switchTab('home');
    else if (act === 'library') switchTab('library');
    else if (act === 'settings') openSettingsModal();
  });
});

// Vertical volume slider drag
const volSlider = $('vol-slider');
let volDragging = false;
function updateVolFromY(clientY) {
  const rect = volSlider.getBoundingClientRect();
  const frac = Math.max(0, Math.min(1, 1 - (clientY - rect.top) / rect.height));
  $('vol-fill').style.height = `${Math.round(frac * 100)}%`;
  api('/api/volume', 'POST', { volume: frac });
}
volSlider.addEventListener('mousedown', (e) => { volDragging = true; updateVolFromY(e.clientY); });
window.addEventListener('mousemove', (e) => { if (volDragging) updateVolFromY(e.clientY); });
window.addEventListener('mouseup', () => { volDragging = false; });

// Modals
function openModal(title, htmlBuilder) {
  $('modal-title').textContent = title;
  const body = $('modal-body');
  body.innerHTML = '';
  htmlBuilder(body);
  $('modal-backdrop').classList.remove('hidden');
}
$('modal-close').addEventListener('click', () => $('modal-backdrop').classList.add('hidden'));
$('modal-backdrop').addEventListener('click', (e) => {
  if (e.target === $('modal-backdrop')) $('modal-backdrop').classList.add('hidden');
});

function openTimingModal() {
  openModal('Sync timing', (body) => {
    const off = currentState?.settings?.manual_offset_ms || 0;
    body.innerHTML = `
      <p class="muted">If playback sounds slightly ahead or behind nearby music, nudge timing in 25 ms steps.</p>
      <div class="setting-row">
        <span>Current offset</span>
        <strong id="modal-offset-val">${off >= 0 ? '+' : ''}${off} ms</strong>
      </div>
      <div style="display:flex; gap:10px;">
        <button id="m-earlier" class="btn-secondary-lg" style="flex:1">−25 ms Earlier</button>
        <button id="m-reset" class="btn-ghost-md" style="padding:0 14px">Reset</button>
        <button id="m-later" class="btn-secondary-lg" style="flex:1">+25 ms Later</button>
      </div>`;
    const refreshVal = (d) => {
      const el = $('modal-offset-val');
      if (el && currentState) el.textContent = `${d >= 0 ? '+' : ''}${d} ms`;
    };
    body.querySelector('#m-earlier').onclick = async () => { await api('/api/offset', 'POST', { delta_ms: -25 }); refreshVal((currentState.settings.manual_offset_ms -= 25)); };
    body.querySelector('#m-later').onclick = async () => { await api('/api/offset', 'POST', { delta_ms: 25 }); refreshVal((currentState.settings.manual_offset_ms += 25)); };
    body.querySelector('#m-reset').onclick = async () => { await api('/api/offset', 'POST', { reset: true }); refreshVal((currentState.settings.manual_offset_ms = 0)); };
  });
}

function openTrackDetailsModal() {
  openModal('Track details', (body) => {
    body.innerHTML = `
      <div class="setting-row"><span>Title</span><strong>${escapeHtml(currentState?.title || '—')}</strong></div>
      <div class="setting-row"><span>Artist</span><strong>${escapeHtml(currentState?.artist || '—')}</strong></div>
      <div class="setting-row"><span>Album</span><strong>${escapeHtml(currentState?.album || '—')}</strong></div>
      <div class="setting-row"><span>Sync state</span><strong>${escapeHtml(currentState?.sync_state || 'IDLE')}</strong></div>
      <div class="setting-row"><span>Mic level</span><strong>${currentState?.mic_dbfs ?? '—'} dBFS</strong></div>`;
  });
}

async function openSettingsModal() {
  const devs = await api('/api/devices');
  openModal('Settings', (body) => {
    const s = currentState?.settings || {};
    const toggle = (key, label, val) => `
      <label class="setting-row">
        <span>${label}</span>
        <input type="checkbox" data-key="${key}" ${val ? 'checked' : ''} />
      </label>`;
    body.innerHTML =
      toggle('fast_mode', 'Fast Mode (faster match & lock)', s.fast_mode) +
      toggle('clean_mode', 'Clean Mode (prefer clean versions)', s.clean_mode) +
      toggle('hq_mode', 'High Quality Audio', s.hq_mode) +
      toggle('cache_recent_songs', 'Cache last 3 songs internally', s.cache_recent_songs) +
      toggle('show_tamil_reading', 'Show Tamil transliteration', s.show_tamil_reading) +
      toggle('dev_mode', 'Developer mode & diagnostics', s.dev_mode) +
      `<div class="setting-row"><span>Audio EQ</span>
        <select id="s-audio-mode" class="text-field" style="max-width:190px">
          <option value="NORMAL">Normal</option>
          <option value="BASS_FOCUS">Bass Focus</option>
          <option value="TREBLE_FOCUS">Treble Focus</option>
          <option value="VOCAL_FOCUS">Vocals Only</option>
        </select></div>
       <div class="setting-row"><span>Channel routing</span>
        <select id="s-routing" class="text-field" style="max-width:190px">
          <option value="STEREO">Stereo (L/R)</option>
          <option value="LEFT_ONLY">Left channel only</option>
          <option value="RIGHT_ONLY">Right channel only</option>
          <option value="MONO_LEFT">Mono (Left → Both)</option>
          <option value="MONO_RIGHT">Mono (Right → Both)</option>
        </select></div>
       <div class="setting-row"><span>Microphone</span>
        <select id="s-in-dev" class="text-field" style="max-width:190px">
          <option value="">System default</option>
          ${(devs.inputs || []).map((d) => `<option value="${d.id}">${escapeHtml(d.name)}</option>`).join('')}
        </select></div>
       <div class="setting-row"><span>Output device</span>
        <select id="s-out-dev" class="text-field" style="max-width:190px">
          <option value="">System default</option>
          ${(devs.outputs || []).map((d) => `<option value="${d.id}">${escapeHtml(d.name)}</option>`).join('')}
        </select></div>`;

    body.querySelector('#s-audio-mode').value = s.audio_mode || 'NORMAL';
    body.querySelector('#s-routing').value = s.channel_routing || 'STEREO';
    body.querySelector('#s-in-dev').value = s.input_device_id || '';
    body.querySelector('#s-out-dev').value = s.output_device_id || '';

    body.querySelectorAll('input[type="checkbox"]').forEach((cb) => {
      cb.addEventListener('change', () => api('/api/settings', 'POST', { [cb.dataset.key]: cb.checked }));
    });
    body.querySelector('#s-audio-mode').addEventListener('change', (e) => api('/api/settings', 'POST', { audio_mode: e.target.value }));
    body.querySelector('#s-routing').addEventListener('change', (e) => api('/api/settings', 'POST', { channel_routing: e.target.value }));
    body.querySelector('#s-in-dev').addEventListener('change', (e) => api('/api/settings', 'POST', { input_device_id: e.target.value }));
    body.querySelector('#s-out-dev').addEventListener('change', (e) => api('/api/settings', 'POST', { output_device_id: e.target.value }));
  });
}

// LIBRARY
$('lib-search-input').addEventListener('input', () => refreshLibrary());
$('lib-new-pl-btn').addEventListener('click', () => {
  openModal('New playlist', (body) => {
    body.innerHTML = `<input id="pl-name-in" class="text-field" placeholder="Playlist name…" />
                      <button id="pl-create-ok" class="btn-primary-lg">Create</button>`;
    body.querySelector('#pl-create-ok').onclick = async () => {
      const name = body.querySelector('#pl-name-in').value.trim();
      if (name) {
        await api('/api/playlist/create', 'POST', { name });
        $('modal-backdrop').classList.add('hidden');
        refreshLibrary();
      }
    };
  });
});
$('lib-clear-hist-btn').addEventListener('click', async () => {
  await api('/api/history/clear', 'POST');
  refreshLibrary();
});

async function refreshLibrary() {
  const q = $('lib-search-input').value.trim();
  const data = await api(`/api/library?q=${encodeURIComponent(q)}`);
  const uploadsById = new Map((data.uploads || []).map((s) => [s.id, s]));

  const plEl = $('lib-playlists');
  plEl.innerHTML = (data.playlists || []).length ? '' : '<div class="muted-sm">No playlists yet</div>';
  (data.playlists || []).forEach((pl) => {
    const row = document.createElement('div');
    row.className = 'list-item';
    row.innerHTML = `
      <div class="item-main">
        <div class="item-tile">▤</div>
        <div><div class="item-title">${escapeHtml(pl.name)}</div>
             <div class="item-sub">${(pl.song_ids || []).length} songs</div></div>
      </div>
      <button class="btn-ghost-sm">Delete</button>`;
    row.querySelector('.item-main').onclick = () => openModal(pl.name, (body) => {
      if (!(pl.song_ids || []).length) { body.innerHTML = '<div class="muted-sm">Playlist is empty.</div>'; return; }
      pl.song_ids.forEach((sid) => {
        const s = uploadsById.get(sid);
        if (!s) return;
        const sr = document.createElement('div');
        sr.className = 'list-item';
        sr.innerHTML = `<div class="item-main"><div class="item-title">${escapeHtml(s.title)}</div></div>
                        <button class="btn-ghost-sm">Remove</button>`;
        sr.querySelector('.item-main').onclick = async () => {
          $('modal-backdrop').classList.add('hidden');
          await api('/api/play/upload', 'POST', { id: s.id });
          switchTab('player');
        };
        sr.querySelector('button').onclick = async () => {
          await api('/api/playlist/remove', 'POST', { playlist_id: pl.id, song_id: s.id });
          $('modal-backdrop').classList.add('hidden');
          refreshLibrary();
        };
        body.appendChild(sr);
      });
    });
    row.querySelector('button').onclick = async () => {
      await api('/api/playlist/delete', 'POST', { playlist_id: pl.id });
      refreshLibrary();
    };
    plEl.appendChild(row);
  });

  const upEl = $('lib-uploads');
  upEl.innerHTML = (data.uploads || []).length ? '' : '<div class="muted-sm">No uploaded songs</div>';
  (data.uploads || []).forEach((s) => {
    const row = document.createElement('div');
    row.className = 'list-item';
    row.innerHTML = `
      <div class="item-main">
        <div class="item-tile">♫</div>
        <div><div class="item-title">${escapeHtml(s.title)}</div>
             <div class="item-sub">${escapeHtml(s.artist || s.file_name)}</div></div>
      </div>
      <div style="display:flex; gap:6px">
        <button class="btn-secondary-sm" data-act="add">+ Playlist</button>
        <button class="btn-ghost-sm" data-act="del">Delete</button>
      </div>`;
    row.querySelector('.item-main').onclick = async () => {
      await api('/api/play/upload', 'POST', { id: s.id });
      switchTab('player');
    };
    row.querySelector('[data-act="add"]').onclick = () => openModal('Add to playlist', (body) => {
      (data.playlists || []).forEach((pl) => {
        const b = document.createElement('button');
        b.className = 'pop-item';
        b.textContent = pl.name;
        b.onclick = async () => {
          await api('/api/playlist/add', 'POST', { playlist_id: pl.id, song_id: s.id });
          $('modal-backdrop').classList.add('hidden');
          refreshLibrary();
        };
        body.appendChild(b);
      });
    });
    row.querySelector('[data-act="del"]').onclick = async () => {
      await api('/api/upload/delete', 'POST', { id: s.id });
      refreshLibrary();
    };
    upEl.appendChild(row);
  });

  const hEl = $('lib-history');
  hEl.innerHTML = (data.history || []).length ? '' : '<div class="muted-sm">No past songs yet</div>';
  (data.history || []).forEach((h) => {
    const row = document.createElement('div');
    row.className = 'list-item';
    const dt = new Date(h.timestamp_ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
    row.innerHTML = `
      <div class="item-main">
        <div class="item-tile">♪</div>
        <div><div class="item-title">${escapeHtml(h.title)}</div>
             <div class="item-sub">${escapeHtml(h.artist || 'Unknown artist')} · ${dt}</div></div>
      </div>`;
    hEl.appendChild(row);
  });
}

function escapeHtml(str) {
  return String(str || '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

// POLLING
async function pollState() {
  try {
    const st = await api('/api/state');
    currentState = st;
    $('player-title').textContent = st.title || 'No track loaded';
    $('player-artist').textContent = st.artist || '';
    $('player-album').textContent = st.album || '';
    $('player-status').textContent = st.status || 'Ready';
    $('player-status-dot').classList.toggle('live', st.sync_state === 'SYNCED');
    $('sidebar-mic').textContent = st.active ? `Mic ${st.mic_dbfs} dBFS` : 'Mic ready';

    if (st.artwork_url) {
      $('player-art-img').src = st.artwork_url;
      $('player-art-img').classList.remove('hidden');
      $('player-art-placeholder').classList.add('hidden');
    } else {
      $('player-art-img').classList.add('hidden');
      $('player-art-placeholder').classList.remove('hidden');
    }

    const dur = st.duration_ms || 0;
    const pos = st.position_ms || 0;
    const pct = dur > 0 ? Math.min(100, Math.max(0, (pos / dur) * 100)) : 0;
    $('scrubber-fill').style.width = `${pct}%`;
    $('time-pos').textContent = fmtClock(pos);
    $('time-rem').textContent = dur > 0 ? `−${fmtClock(Math.max(0, dur - pos))}` : '−0:00';
    const off = st.settings?.manual_offset_ms || 0;
    $('time-offset').textContent = off !== 0 ? `${off >= 0 ? '+' : ''}${off} ms` : '';

    if (!volDragging && st.settings) {
      $('vol-fill').style.height = `${Math.round((st.settings.volume ?? 1) * 100)}%`;
    }

    const listenBtn = $('player-listen-btn');
    if (st.started) {
      listenBtn.disabled = false;
      listenBtn.textContent = st.paused ? 'Resume' : 'Pause';
    } else if (st.active) {
      listenBtn.disabled = false;
      listenBtn.textContent = 'Stop';
    } else {
      listenBtn.disabled = true;
      listenBtn.textContent = 'Listen';
    }

    const showMini = (st.active || st.identifying || st.started) && !st.mini_dismissed && currentTab !== 'player';
    $('mini-bar').classList.toggle('hidden', !showMini);
    if (showMini) {
      $('mini-title').textContent = st.title || 'Listening…';
      $('mini-sub').textContent = st.status || '';
      $('mini-progress').style.width = `${pct}%`;
      $('mini-dismiss-btn').classList.toggle('hidden', st.started || st.active);
    }

    // Lyrics
    const lyr = st.lyrics || {};
    $('lyrics-alt-btn').classList.toggle('hidden', (lyr.alt_count || 0) <= 1);
    const scroll = $('lyrics-scroll');
    if ((lyr.synced || []).length > 0) {
      scroll.innerHTML = lyr.synced.map((line, idx) => `
        <div class="lyric-line ${idx === lyr.cue_index ? 'active' : ''}">
          <div>${escapeHtml(line.text)}</div>
          ${st.settings?.show_tamil_reading && line.reading ? `<div class="lyric-reading">${escapeHtml(line.reading)}</div>` : ''}
        </div>`).join('');
      const activeEl = scroll.querySelector('.lyric-line.active');
      if (activeEl) activeEl.scrollIntoView({ block: 'center', behavior: 'smooth' });
    } else if ((lyr.plain || []).length > 0) {
      scroll.innerHTML = lyr.plain.map((l) => `<div class="lyric-line active" style="opacity:0.85">${escapeHtml(l)}</div>`).join('');
    } else {
      scroll.innerHTML = `<div class="muted">${lyr.instrumental ? 'Instrumental track' : 'No lyrics loaded yet.'}</div>`;
    }
  } catch (_) {}
}

setInterval(pollState, 300);
pollState();
