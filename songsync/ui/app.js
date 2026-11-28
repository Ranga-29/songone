const $ = (id) => document.getElementById(id);

const desktopWindow = new URLSearchParams(window.location.search).get('desktop_window');
if (/^\d{1,5}$/.test(desktopWindow)) {
  document.title = `Song Sync (${desktopWindow})`;
}

let currentState = null;
let lyricsVisible = false;
let currentTab = 'home';
const modal = $('modal-card');

async function api(path, method = 'GET', body = null) {
  const opts = { method, headers: {} };
  if (body !== null) {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(body);
  }
  const res = await fetch(path, opts);
  if (!res.ok) throw new Error(`Song Sync returned ${res.status}`);
  return res.json();
}

// Offline waveform drawn from a fixed envelope so the home screen needs no remote assets.
const signal = document.querySelector('.signal-wave');
for (let i = 0; i < 53; i++) {
  const x = i / 52;
  const envelope = Math.sin(x * Math.PI);
  const variation = Math.abs(Math.sin(51 * x) * Math.cos(21 * x) + 0.18 * Math.cos(130 * x));
  const bar = document.createElement('i');
  bar.style.setProperty('--level', `${5 + 92 * envelope * variation}%`);
  bar.style.setProperty('--strength', 0.28 + envelope * 0.72);
  signal.appendChild(bar);
}

function fmtClock(ms) {
  const sec = Math.max(0, Math.floor((ms || 0) / 1000));
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return `${m}:${s < 10 ? '0' : ''}${s}`;
}

function switchTab(tab) {
  currentTab = tab;
  closePlayerMenu();
  document.querySelectorAll('.nav-btn').forEach((button) => {
    const selected = button.dataset.tab === tab;
    button.classList.toggle('active', selected);
    if (selected) button.setAttribute('aria-current', 'page');
    else button.removeAttribute('aria-current');
  });
  document.querySelectorAll('.tab-view').forEach((v) => v.classList.toggle('active', v.id === `tab-${tab}`));
  if (tab === 'player') $('mini-bar').classList.add('hidden');
  document.querySelector(`#tab-${tab} h1`).focus({ preventScroll: true });
  window.scrollTo(0, 0);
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
  $('player-lyrics-toggle').setAttribute('aria-pressed', String(vis));
  $('player-lyrics-toggle').textContent = vis ? 'Hide lyrics' : 'Show lyrics';
  if (vis) scrollToActiveLyric();
}

$('player-art-card').addEventListener('click', () => {
  if (currentState?.title) setLyricsVisible(true);
});
$('player-art-card').addEventListener('keydown', (event) => {
  if ((event.key === 'Enter' || event.key === ' ') && currentState?.title) {
    event.preventDefault();
    setLyricsVisible(true);
  }
});

$('lyrics-close-btn').addEventListener('click', () => {
  setLyricsVisible(false);
  $('player-lyrics-toggle').focus({ preventScroll: true });
});
$('player-lyrics-toggle').addEventListener('click', () => {
  setLyricsVisible(!lyricsVisible);
  if (lyricsVisible) $('lyrics-scroll').focus({ preventScroll: true });
});
$('lyrics-alt-btn').addEventListener('click', async () => {
  try {
    await api('/api/lyrics/alt', 'POST');
  } catch {
    $('player-feedback').textContent = 'Could not switch lyrics version.';
  }
});

async function identify(event) {
  const button = event.currentTarget;
  const status = button.id === 'home-identify-btn' ? $('home-identify-status') : $('player-feedback');
  button.disabled = true;
  status.textContent = 'Starting microphone…';
  try {
    await api('/api/identify', 'POST');
    status.textContent = '';
    switchTab('player');
    pollState();
  } catch {
    status.textContent = 'Could not start listening. Check the app connection and try again.';
  } finally {
    button.disabled = false;
  }
}
$('home-identify-btn').addEventListener('click', identify);
$('player-identify-btn').addEventListener('click', identify);

const uploadButtons = [$('home-upload-btn'), $('lib-upload-btn')];
for (const button of uploadButtons) button.addEventListener('click', async (event) => {
  const fromHome = event.currentTarget.id === 'home-upload-btn';
  const status = $(fromHome ? 'home-upload-status' : 'lib-upload-status');
  uploadButtons.forEach((btn) => { btn.disabled = true; });
  if (fromHome) $('home-view-library').classList.add('hidden');
  status.textContent = 'Opening the file picker…';
  try {
    const result = await api('/api/upload/dialog', 'POST');
    if (result && result.ok) {
      status.textContent = 'Audio added to your library.';
      if (fromHome) $('home-view-library').classList.remove('hidden');
      if (currentTab === 'library') refreshLibrary();
    } else {
      status.textContent = result?.cancelled ? '' : (result?.error || 'Could not add this audio file.');
    }
  } catch {
    status.textContent = 'Could not add the audio file. Try again.';
  } finally {
    uploadButtons.forEach((btn) => { btn.disabled = false; });
  }
});
$('home-settings-btn').addEventListener('click', openSettingsModal);
$('home-view-library').addEventListener('click', () => switchTab('library'));
$('player-library-btn').addEventListener('click', () => switchTab('library'));
$('player-timing-btn').addEventListener('click', openTimingModal);

const transportButtons = {
  pause: [$('player-listen-btn'), $('mini-play-btn')],
  stop: [$('player-stop-btn'), $('mini-action-btn')],
};
const transportControls = Object.values(transportButtons).flat();
for (const [action, buttons] of Object.entries(transportButtons)) {
  for (const button of buttons) button.addEventListener('click', async () => {
    transportControls.forEach((control) => { control.disabled = true; });
    $('player-feedback').textContent = '';
    try {
      await api(`/api/${action}`, 'POST');
      await pollState();
    } catch {
      if (currentTab !== 'player') switchTab('player');
      $('player-feedback').textContent = 'Could not update playback. Try again.';
    } finally {
      transportControls.forEach((control) => { control.disabled = false; });
      if (action === 'pause' && button.offsetWidth) button.focus({ preventScroll: true });
      if (action === 'stop' && currentTab === 'player') $('player-identify-btn').focus({ preventScroll: true });
    }
  });
}
$('mini-expand').addEventListener('click', () => switchTab('player'));
$('mini-dismiss-btn').addEventListener('click', async () => {
  $('mini-bar').classList.add('hidden');
  if (currentState) currentState.mini_dismissed = true;
  try {
    await api('/api/mini/dismiss', 'POST');
  } catch (_) {}
});

// Online Search
let searchTimer = null;
let searchRequest = 0;
async function doOnlineSearch() {
  clearTimeout(searchTimer);
  const query = $('online-search-input').value.trim();
  const request = ++searchRequest;
  const list = $('online-search-results');
  const status = $('online-search-status');
  list.innerHTML = '';
  status.textContent = '';
  if (!query) return;
  status.textContent = 'Searching…';
  let results;
  try {
    const data = await api(`/api/search?q=${encodeURIComponent(query)}`);
    results = data.results || [];
  } catch {
    if (request === searchRequest) status.textContent = 'Search is unavailable. Try again.';
    return;
  }
  if (request !== searchRequest) return;
  status.textContent = results.length
    ? `${results.length} ${results.length === 1 ? 'result' : 'results'}`
    : 'No songs found. Try another title or artist.';
  results.forEach((item) => {
    const row = document.createElement('div');
    row.className = 'list-item';
    row.innerHTML = `
      <div class="item-main">
        <div class="item-tile" aria-hidden="true">♫</div>
        <div class="item-copy">
          <div class="item-title">${escapeHtml(item.title)} ${item.explicit ? '<span class="badge">E</span>' : ''}</div>
          <div class="item-sub">${escapeHtml(item.artist)}${item.album ? ' · ' + escapeHtml(item.album) : ''}</div>
        </div>
      </div>
      <button class="btn-secondary-sm" type="button">Play &amp; sync</button>`;
    const artworkUrl = safeArtworkUrl(item.artwork_url);
    if (artworkUrl) {
      const tile = row.querySelector('.item-tile');
      const art = new Image();
      art.alt = '';
      art.addEventListener('load', () => tile.replaceChildren(art), { once: true });
      art.src = artworkUrl;
    }
    row.querySelector('button').addEventListener('click', async (event) => {
      const button = event.currentTarget;
      button.disabled = true;
      try {
        await api('/api/play/search', 'POST', item);
        switchTab('player');
      } catch {
        status.textContent = 'Could not start this track. Try again.';
      } finally {
        button.disabled = false;
      }
    });
    list.appendChild(row);
  });
}
$('online-search-form').addEventListener('submit', (event) => {
  event.preventDefault();
  doOnlineSearch();
});
$('online-search-input').addEventListener('input', () => {
  clearTimeout(searchTimer);
  ++searchRequest;
  $('online-search-results').innerHTML = '';
  $('online-search-status').textContent = '';
  if (!$('online-search-input').value.trim()) return;
  searchTimer = setTimeout(doOnlineSearch, 450);
});

// Playback options
const pop = $('player-menu-popup');
const playerMenu = $('player-more-btn');
function closePlayerMenu() {
  pop.classList.add('hidden');
  playerMenu.setAttribute('aria-expanded', 'false');
}
playerMenu.addEventListener('click', (e) => {
  e.stopPropagation();
  if (!pop.classList.contains('hidden')) {
    closePlayerMenu();
    return;
  }
  const rect = e.currentTarget.getBoundingClientRect();
  pop.classList.remove('hidden');
  playerMenu.setAttribute('aria-expanded', 'true');
  const pw = pop.offsetWidth || 250;
  const ph = pop.offsetHeight || 260;
  const x = Math.max(12, Math.min(window.innerWidth - pw - 12, rect.right - pw));
  const y = rect.bottom + 8 + ph > window.innerHeight ? Math.max(12, rect.top - ph - 8) : rect.bottom + 8;
  pop.style.left = `${x}px`;
  pop.style.top = `${y}px`;
  $('vol-slider').focus({ preventScroll: true });
});
document.addEventListener('click', (e) => {
  if (!pop.contains(e.target) && !playerMenu.contains(e.target)) closePlayerMenu();
});
window.addEventListener('resize', closePlayerMenu);
window.addEventListener('scroll', closePlayerMenu, { passive: true });

pop.querySelectorAll('.pop-item').forEach((btn) => {
  btn.addEventListener('click', async () => {
    closePlayerMenu();
    playerMenu.focus();
    const act = btn.dataset.act;
    if (act === 'details') openTrackDetailsModal();
    else if (act === 'mark') {
      try {
        await api('/api/mark', 'POST');
        $('player-feedback').textContent = 'Sync issue recorded.';
      } catch {
        $('player-feedback').textContent = 'Could not record the sync issue. Try again.';
      }
    }
    else if (act === 'settings') openSettingsModal();
  });
});

const volSlider = $('vol-slider');
let volDragging = false;
let volDebounce = null;

async function sendVolume(val) {
  const vol = Number(val) / 100;
  if (currentState?.settings) currentState.settings.volume = vol;
  $('volume-value').textContent = `${val}%`;
  try {
    await api('/api/volume', 'POST', { volume: vol });
  } catch {
    volSlider.value = Math.round((currentState?.settings?.volume ?? 1) * 100);
    $('volume-value').textContent = `${volSlider.value}%`;
    $('player-feedback').textContent = 'Could not change the volume. Try again.';
  }
}

volSlider.addEventListener('input', () => {
  volDragging = true;
  $('volume-value').textContent = `${volSlider.value}%`;
  clearTimeout(volDebounce);
  volDebounce = setTimeout(() => {
    sendVolume(volSlider.value);
  }, 40);
});

volSlider.addEventListener('change', () => {
  clearTimeout(volDebounce);
  sendVolume(volSlider.value);
});

volSlider.addEventListener('pointerdown', () => { volDragging = true; });
window.addEventListener('pointerup', () => {
  if (volDragging) {
    clearTimeout(volDebounce);
    sendVolume(volSlider.value);
    setTimeout(() => { volDragging = false; }, 350);
  }
});

// Modals
function openModal(title, htmlBuilder) {
  $('modal-title').textContent = title;
  const body = $('modal-body');
  body.innerHTML = '';
  htmlBuilder(body);
  if (typeof modal.showModal === 'function') {
    if (!modal.open) modal.showModal();
  } else {
    modal.setAttribute('open', '');
  }
}

function closeModal() {
  if (modal && modal.open) {
    if (typeof modal.close === 'function') {
      try { modal.close(); } catch (_) { modal.removeAttribute('open'); }
    } else {
      modal.removeAttribute('open');
    }
  }
}

$('modal-close').addEventListener('click', () => closeModal());
modal.addEventListener('click', (event) => {
  if (event.target !== modal) return;
  const bounds = modal.getBoundingClientRect();
  if (event.clientX < bounds.left || event.clientX > bounds.right ||
      event.clientY < bounds.top || event.clientY > bounds.bottom) closeModal();
});
modal.addEventListener('cancel', () => {
  closeModal();
});

document.addEventListener('keydown', (event) => {
  if (event.key === 'Escape') {
    if (!pop.classList.contains('hidden')) {
      closePlayerMenu();
      playerMenu.focus();
    } else if (modal && modal.open) {
      closeModal();
    }
  }
});

function openTimingModal() {
  openModal('Sync timing', (body) => {
    const off = currentState?.settings?.manual_offset_ms || 0;
    body.innerHTML = `
      <p class="modal-copy">If Song Sync sounds ahead of the nearby music, delay playback. If it sounds behind, advance playback.</p>
      <div class="setting-row">
        <span>Current offset</span>
        <strong id="modal-offset-val">${off >= 0 ? '+' : ''}${off} ms</strong>
      </div>
      <div class="modal-actions">
        <button id="m-later" class="btn-secondary-sm" type="button">Delay 25 ms</button>
        <button id="m-earlier" class="btn-secondary-sm" type="button">Advance 25 ms</button>
        <button id="m-reset" class="btn-ghost-md" type="button">Reset</button>
      </div>
      <p class="action-status" role="status"></p>`;
    const status = body.querySelector('[role=status]');
    const changeOffset = async (event, adjustment) => {
      const buttons = [...body.querySelectorAll('button')];
      buttons.forEach((button) => { button.disabled = true; });
      status.textContent = '';
      try {
        await api('/api/offset', 'POST', adjustment);
        await pollState();
      } catch {
        status.textContent = 'Could not adjust the timing. Try again.';
      } finally {
        buttons.forEach((button) => { button.disabled = false; });
        event.target.focus();
      }
    };
    body.querySelector('#m-earlier').onclick = (event) => changeOffset(event, { delta_ms: 25 });
    body.querySelector('#m-later').onclick = (event) => changeOffset(event, { delta_ms: -25 });
    body.querySelector('#m-reset').onclick = (event) => changeOffset(event, { reset: true });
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

async function updateSetting(patch) {
  if (currentState?.settings) Object.assign(currentState.settings, patch);
  try {
    await api('/api/settings', 'POST', patch);
  } catch {
    $('player-feedback').textContent = 'Could not save setting.';
  }
}

async function openSettingsModal() {
  let devs;
  try {
    devs = await api('/api/devices');
  } catch {
    openModal('Settings', (body) => { body.textContent = 'Could not load audio devices. Try opening settings again.'; });
    return;
  }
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
      `<label class="setting-row"><span>Audio EQ</span>
        <select id="s-audio-mode" class="text-field" style="max-width:190px">
          <option value="NORMAL">Normal</option>
          <option value="BASS_FOCUS">Bass Focus</option>
          <option value="TREBLE_FOCUS">Treble Focus</option>
          <option value="VOCAL_FOCUS">Vocals Only</option>
        </select></label>
       <label class="setting-row"><span>Channel routing</span>
        <select id="s-routing" class="text-field" style="max-width:190px">
          <option value="STEREO">Stereo (L/R)</option>
          <option value="LEFT_ONLY">Left channel only</option>
          <option value="RIGHT_ONLY">Right channel only</option>
          <option value="MONO_LEFT">Mono (Left → Both)</option>
          <option value="MONO_RIGHT">Mono (Right → Both)</option>
        </select></label>
       <label class="setting-row"><span>Microphone</span>
        <select id="s-in-dev" class="text-field" style="max-width:190px">
          <option value="">System default</option>
          ${(devs.inputs || []).map((d) => `<option value="${escapeHtml(d.id)}">${escapeHtml(d.name)}</option>`).join('')}
        </select></label>
       <label class="setting-row"><span>Output device</span>
        <select id="s-out-dev" class="text-field" style="max-width:190px">
          <option value="">System default</option>
          ${(devs.outputs || []).map((d) => `<option value="${escapeHtml(d.id)}">${escapeHtml(d.name)}</option>`).join('')}
        </select></label>
       ${s.dev_mode ? `
       <div class="setting-row">
         <span>Diagnostics</span>
         <button id="s-export-log" class="btn-secondary-sm" type="button">Export sync log</button>
       </div>
       <p id="s-export-status" class="action-status" role="status"></p>` : ''}`;

    body.querySelector('#s-audio-mode').value = s.audio_mode || 'NORMAL';
    body.querySelector('#s-routing').value = s.channel_routing || 'STEREO';
    body.querySelector('#s-in-dev').value = s.input_device_id || '';
    body.querySelector('#s-out-dev').value = s.output_device_id || '';

    body.querySelectorAll('input[type="checkbox"]').forEach((cb) => {
      cb.addEventListener('change', () => updateSetting({ [cb.dataset.key]: cb.checked }));
    });
    body.querySelector('#s-audio-mode').addEventListener('change', (e) => updateSetting({ audio_mode: e.target.value }));
    body.querySelector('#s-routing').addEventListener('change', (e) => updateSetting({ channel_routing: e.target.value }));
    body.querySelector('#s-in-dev').addEventListener('change', (e) => updateSetting({ input_device_id: e.target.value }));
    body.querySelector('#s-out-dev').addEventListener('change', (e) => updateSetting({ output_device_id: e.target.value }));

    const exportBtn = body.querySelector('#s-export-log');
    if (exportBtn) {
      exportBtn.onclick = async () => {
        exportBtn.disabled = true;
        const expStatus = body.querySelector('#s-export-status');
        expStatus.textContent = 'Exporting log…';
        try {
          const res = await api('/api/log/export', 'POST');
          expStatus.textContent = res.path ? `Exported to ${res.path}` : 'Log exported.';
        } catch {
          expStatus.textContent = 'Could not export log.';
        } finally {
          exportBtn.disabled = false;
        }
      };
    }
  });
}

// LIBRARY
let libraryRequest = 0;
let libSearchTimer = null;
const historyDate = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' });

function confirmLibraryChange(title, description, actionLabel, path, payload) {
  openModal(title, (body) => {
    body.innerHTML = `<p class="modal-copy"></p>
      <div class="modal-actions">
        <button type="button" class="btn-secondary-sm" autofocus>Cancel</button>
        <button type="button" class="btn-primary-lg btn-danger"></button>
      </div>
      <p class="action-status" role="status"></p>`;
    body.querySelector('.modal-copy').textContent = description;
    const [cancel, confirm] = body.querySelectorAll('button');
    cancel.onclick = () => closeModal();
    confirm.textContent = actionLabel;
    const status = body.querySelector('[role=status]');
    confirm.onclick = async () => {
      confirm.disabled = true;
      status.textContent = '';
      try {
        const result = await api(path, 'POST', payload);
        if (!result.ok) throw new Error();
        closeModal();
        refreshLibrary();
      } catch {
        status.textContent = 'Could not complete this action. Try again.';
      } finally {
        confirm.disabled = false;
      }
    };
  });
}

$('lib-search-input').addEventListener('input', () => {
  clearTimeout(libSearchTimer);
  libSearchTimer = setTimeout(() => refreshLibrary(), 250);
});

$('lib-new-pl-btn').addEventListener('click', () => {
  openModal('New playlist', (body) => {
    body.innerHTML = `<form><label for="pl-name-in">Playlist name</label>
      <input id="pl-name-in" class="text-field" placeholder="Enter a name" required autofocus />
      <div class="modal-actions">
        <button type="button" id="pl-cancel" class="btn-secondary-sm">Cancel</button>
        <button type="submit" id="pl-create-ok" class="btn-primary-lg">Create playlist</button>
      </div>
      <p class="action-status" role="status"></p></form>`;
    const input = body.querySelector('#pl-name-in');
    const status = body.querySelector('[role=status]');
    body.querySelector('#pl-cancel').onclick = () => closeModal();
    body.querySelector('form').onsubmit = async (event) => {
      event.preventDefault();
      const name = input.value.trim();
      if (!name) return;
      const button = body.querySelector('#pl-create-ok');
      button.disabled = true;
      try {
        await api('/api/playlist/create', 'POST', { name });
        closeModal();
        refreshLibrary();
      } catch {
        status.textContent = 'Could not create this playlist. Try again.';
      } finally {
        button.disabled = false;
      }
    };
  });
});
$('lib-clear-hist-btn').addEventListener('click', () => confirmLibraryChange(
  'Clear playback history?', 'This removes all entries from Recently played.', 'Clear history', '/api/history/clear', null,
));

async function refreshLibrary() {
  const q = $('lib-search-input').value.trim();
  const request = ++libraryRequest;
  const status = $('lib-status');
  let data;
  try {
    data = await api(`/api/library?q=${encodeURIComponent(q)}`);
  } catch {
    if (request === libraryRequest) status.textContent = 'Could not load your library. Try again.';
    return;
  }
  if (request !== libraryRequest) return;
  status.textContent = '';
  const uploads = data.uploads || [];
  const playlists = data.playlists || [];
  $('lib-upload-count').textContent = uploads.length;
  $('lib-upload-count').setAttribute('aria-label', `${uploads.length} audio files`);
  $('lib-playlist-count').textContent = playlists.length;
  $('lib-playlist-count').setAttribute('aria-label', `${playlists.length} playlists`);

  const plEl = $('lib-playlists');
  plEl.innerHTML = playlists.length ? '' : `<div class="muted-sm">${q ? 'No matching playlists.' : 'Create a playlist to group audio files.'}</div>`;
  playlists.forEach((pl) => {
    const songCount = pl.song_ids?.length || 0;
    const row = document.createElement('div');
    row.className = 'list-item';
    row.innerHTML = `
      <button class="item-main" aria-label="Open playlist ${escapeHtml(pl.name)}" type="button">
        <span class="item-tile" aria-hidden="true">▤</span>
        <span class="item-copy"><span class="item-title">${escapeHtml(pl.name)}</span>
             <span class="item-sub">${songCount} ${songCount === 1 ? 'song' : 'songs'}</span></span>
      </button>
      <button class="btn-ghost-sm" data-act="delete" aria-label="Delete playlist ${escapeHtml(pl.name)}" type="button">Delete</button>`;
    row.querySelector('.item-main').onclick = () => openModal(pl.name, async (body) => {
      if (!(pl.song_ids || []).length) { body.innerHTML = '<div class="muted-sm">Playlist is empty.</div>'; return; }
      const loading = document.createElement('p');
      loading.className = 'muted-sm';
      loading.textContent = 'Loading songs…';
      body.appendChild(loading);
      let library;
      try {
        library = q ? await api('/api/library') : data;
      } catch {
        loading.textContent = 'Could not load playlist songs. Try again.';
        return;
      }
      if (!loading.isConnected) return;
      loading.remove();
      const uploadsById = new Map((library.uploads || []).map((song) => [song.id, song]));
      pl.song_ids.forEach((sid) => {
        const s = uploadsById.get(sid);
        if (!s) return;
        const sr = document.createElement('div');
        sr.className = 'list-item';
        sr.innerHTML = `<button class="item-main" type="button"><span class="item-title">${escapeHtml(s.title)}</span></button>
                        <button class="btn-ghost-sm" data-act="remove" type="button">Remove</button>`;
        sr.querySelector('.item-main').onclick = async () => {
          try {
            await api('/api/play/upload', 'POST', { id: s.id });
            closeModal();
            switchTab('player');
          } catch {
            const errP = document.createElement('p');
            errP.className = 'action-status';
            errP.textContent = 'Could not start this audio file. Try again.';
            body.prepend(errP);
          }
        };
        sr.querySelector('[data-act=remove]').onclick = async () => {
          try {
            await api('/api/playlist/remove', 'POST', { playlist_id: pl.id, song_id: s.id });
            closeModal();
            refreshLibrary();
          } catch {
            const errP = document.createElement('p');
            errP.className = 'action-status';
            errP.textContent = 'Could not remove song. Try again.';
            body.prepend(errP);
          }
        };
        body.appendChild(sr);
      });
    });
    row.querySelector('[data-act=delete]').onclick = () => confirmLibraryChange(
      'Delete playlist?', `Remove the playlist “${pl.name}” and its song list from Song Sync.`,
      'Delete playlist', '/api/playlist/delete', { playlist_id: pl.id },
    );
    plEl.appendChild(row);
  });

  const upEl = $('lib-uploads');
  upEl.innerHTML = uploads.length ? '' : `<div class="muted-sm">${q ? 'No matching audio files.' : 'Add an audio file from this PC to get started.'}</div>`;
  uploads.forEach((s) => {
    const row = document.createElement('div');
    row.className = 'list-item';
    row.innerHTML = `
      <button class="item-main" aria-label="Play ${escapeHtml(s.title)}" title="Play audio file" type="button">
        <span class="item-tile" aria-hidden="true">▶</span>
        <span class="item-copy"><span class="item-title">${escapeHtml(s.title)}</span>
             <span class="item-sub">${escapeHtml(s.artist || s.file_name)}</span></span>
      </button>
      <div class="item-actions">
        <button class="btn-ghost-sm" data-act="add" aria-label="Add ${escapeHtml(s.title)} to a playlist" type="button">Add to playlist</button>
        <button class="btn-ghost-sm" data-act="del" aria-label="Delete ${escapeHtml(s.title)} from the library" type="button">Delete</button>
      </div>`;
    row.querySelector('.item-main').onclick = async () => {
      try {
        await api('/api/play/upload', 'POST', { id: s.id });
        switchTab('player');
      } catch {
        $('lib-status').textContent = 'Could not play this audio file. Try again.';
      }
    };
    row.querySelector('[data-act="add"]').onclick = () => openModal('Add to playlist', async (body) => {
      const loading = document.createElement('p');
      loading.className = 'muted-sm';
      loading.textContent = 'Loading playlists…';
      body.appendChild(loading);
      let library;
      try {
        library = q ? await api('/api/library') : data;
      } catch {
        loading.textContent = 'Could not load playlists. Try again.';
        return;
      }
      if (!loading.isConnected) return;
      if (!library.playlists?.length) {
        loading.textContent = 'Create a playlist from the Library first.';
        return;
      }
      loading.remove();
      library.playlists.forEach((pl) => {
        const b = document.createElement('button');
        b.className = 'pop-item';
        b.type = 'button';
        b.textContent = pl.name;
        b.onclick = async () => {
          try {
            await api('/api/playlist/add', 'POST', { playlist_id: pl.id, song_id: s.id });
            closeModal();
            refreshLibrary();
          } catch {
            const errP = document.createElement('p');
            errP.className = 'action-status';
            errP.textContent = 'Could not add to playlist. Try again.';
            body.prepend(errP);
          }
        };
        body.appendChild(b);
      });
    });
    row.querySelector('[data-act="del"]').onclick = () => confirmLibraryChange(
      'Remove audio file?', `Remove “${s.title}” and its playlist entries from Song Sync.`,
      'Remove file', '/api/upload/delete', { id: s.id },
    );
    upEl.appendChild(row);
  });

  const hEl = $('lib-history');
  hEl.innerHTML = (data.history || []).length ? '' : `<div class="muted-sm">${q ? 'No matching history.' : 'No recent playback.'}</div>`;
  $('lib-clear-hist-btn').disabled = !(data.history || []).length;
  (data.history || []).forEach((h) => {
    const row = document.createElement('div');
    row.className = 'list-item';
    const date = new Date(h.timestamp_ms);
    const timestamp = Number.isFinite(date.getTime()) ? ` · ${escapeHtml(historyDate.format(date))}` : '';
    row.innerHTML = `
      <div class="item-main">
        <div class="item-tile" aria-hidden="true">♪</div>
        <div class="item-copy"><div class="item-title">${escapeHtml(h.title)}</div>
             <div class="item-sub">${escapeHtml(h.artist || 'Unknown artist')}${timestamp}</div></div>
      </div>`;
    hEl.appendChild(row);
  });
}

function escapeHtml(str) {
  return String(str || '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

function safeArtworkUrl(value) {
  try {
    const url = new URL(value);
    return url.protocol === 'https:' ? url.href : '';
  } catch {
    return '';
  }
}

const artwork = $('player-art-img');
let currentArtwork = '';
artwork.addEventListener('load', () => {
  artwork.classList.remove('hidden');
  $('player-art-placeholder').classList.add('hidden');
});
artwork.addEventListener('error', () => {
  artwork.classList.add('hidden');
  $('player-art-placeholder').classList.remove('hidden');
});

const lyricsScroll = $('lyrics-scroll');
let renderedLyrics = '';
let activeCue = -1;

function scrollToActiveLyric() {
  const line = lyricsScroll.querySelector('.lyric-line.active');
  if (!line || !lyricsVisible || currentTab !== 'player') return;
  const top = line.getBoundingClientRect().top - lyricsScroll.getBoundingClientRect().top;
  const behavior = window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth';
  lyricsScroll.scrollTo({ top: lyricsScroll.scrollTop + top - (lyricsScroll.clientHeight - line.offsetHeight) / 2, behavior });
}

function updateLyrics(lyrics, showReading) {
  const synced = lyrics.synced || [];
  const plain = lyrics.plain || [];
  const cue = synced.length ? (lyrics.cue_index ?? -1) : -1;
  const signature = JSON.stringify([synced, plain, lyrics.instrumental, showReading]);
  $('lyrics-alt-btn').classList.toggle('hidden', (lyrics.alt_count || 0) <= 1);
  if (signature !== renderedLyrics) {
    renderedLyrics = signature;
    activeCue = -1;
    lyricsScroll.scrollTop = 0;
    if (synced.length) {
      lyricsScroll.innerHTML = synced.map((line) => `
        <div class="lyric-line"><div>${escapeHtml(line.text)}</div>
          ${showReading && line.reading ? `<div class="lyric-reading">${escapeHtml(line.reading)}</div>` : ''}
        </div>`).join('');
    } else if (plain.length) {
      lyricsScroll.innerHTML = plain.map((line) => `<div class="lyric-line plain">${escapeHtml(line)}</div>`).join('');
    } else {
      lyricsScroll.innerHTML = `<div class="muted">${lyrics.instrumental ? 'Instrumental track' : 'No lyrics loaded yet.'}</div>`;
    }
  }
  if (cue !== activeCue) {
    lyricsScroll.children[activeCue]?.classList.remove('active');
    lyricsScroll.children[cue]?.classList.add('active');
    activeCue = cue;
    scrollToActiveLyric();
  }
}

// POLLING
let polling = false;
let failedPolls = 0;
async function pollState() {
  if (polling) return;
  polling = true;
  try {
    const st = await api('/api/state');
    if (st.desktop_window_ready && document.title !== 'Song Sync') document.title = 'Song Sync';
    failedPolls = 0;
    currentState = st;
    const sessionActive = Boolean(st.active || st.identifying || st.started);
    const hasTrack = Boolean(st.title);
    const sessionMessage = sessionActive || st.sync_state === 'ERROR' || st.sync_state === 'NO_MATCH';
    const hasStatus = sessionMessage || hasTrack;
    const playerTitle = st.title || (sessionActive ? 'Identifying a song' : 'No song playing');
    if ($('player-title').textContent !== playerTitle) $('player-title').textContent = playerTitle;
    $('player-artist').textContent = st.artist || '';
    $('player-album').textContent = st.album || '';
    $('player-idle-copy').classList.toggle('hidden', hasStatus || hasTrack);
    $('player-status-row').classList.toggle('hidden', !hasStatus);
    const status = sessionMessage ? (st.status || 'Ready') : 'Playback stopped';
    if ($('player-status').textContent !== status) $('player-status').textContent = status;
    $('player-status-dot').classList.toggle('live', st.sync_state === 'SYNCED');
    const listening = st.mic_active === true;
    $('sidebar-mic').textContent = listening ? 'Microphone on' : 'Microphone ready';
    document.querySelector('.mic-pill .status-dot').classList.toggle('live', listening);

    const nextArtwork = safeArtworkUrl(st.artwork_url);
    if (nextArtwork !== currentArtwork) {
      currentArtwork = nextArtwork;
      artwork.classList.add('hidden');
      $('player-art-placeholder').classList.remove('hidden');
      if (currentArtwork) artwork.src = currentArtwork;
      else artwork.removeAttribute('src');
    }

    const dur = st.duration_ms || 0;
    const pos = st.position_ms || 0;
    const pct = dur > 0 ? Math.min(100, Math.max(0, (pos / dur) * 100)) : 0;
    $('player-progress').classList.toggle('hidden', !dur || !sessionActive);
    $('scrubber-track').setAttribute('aria-valuenow', String(Math.round(pct)));
    $('scrubber-fill').style.width = `${pct}%`;
    $('time-pos').textContent = fmtClock(pos);
    $('time-rem').textContent = dur > 0 ? `−${fmtClock(Math.max(0, dur - pos))}` : '−0:00';
    const off = st.settings?.manual_offset_ms || 0;
    $('time-offset').textContent = off !== 0 ? `${off >= 0 ? '+' : ''}${off} ms` : '';
    const modalOffset = $('modal-offset-val');
    if (modalOffset) modalOffset.textContent = `${off >= 0 ? '+' : ''}${off} ms`;

    if (st.settings && !volDragging && document.activeElement !== volSlider) {
      volSlider.value = Math.round((st.settings.volume ?? 1) * 100);
      $('volume-value').textContent = `${volSlider.value}%`;
    }

    const pauseLabel = st.paused ? 'Resume' : 'Pause';
    for (const button of transportButtons.pause) {
      button.classList.toggle('hidden', !st.started);
      button.textContent = pauseLabel;
    }
    for (const button of transportButtons.stop) {
      button.classList.toggle('hidden', !sessionActive);
    }
    const identifyButton = $('player-identify-btn');
    identifyButton.classList.toggle('hidden', sessionActive && !st.started);
    identifyButton.classList.toggle('btn-primary-lg', !st.started);
    identifyButton.classList.toggle('btn-ghost-md', Boolean(st.started));
    identifyButton.textContent = st.started ? 'Identify another song' : 'Identify & sync';
    $('player-library-btn').classList.toggle('hidden', sessionActive);
    $('player-track-actions').classList.toggle('hidden', !hasTrack && !sessionActive);
    $('player-lyrics-toggle').classList.toggle('hidden', !hasTrack);
    if (!hasTrack && lyricsVisible) setLyricsVisible(false);
    $('player-timing-btn').classList.toggle('hidden', !sessionActive);

    const showMini = (sessionActive || hasTrack) && !st.mini_dismissed && currentTab !== 'player';
    $('mini-bar').classList.toggle('hidden', !showMini);
    if (showMini) {
      $('mini-title').textContent = st.title || (sessionActive ? 'Listening…' : 'Stopped');
      $('mini-sub').textContent = st.status || '';
      $('mini-progress').style.width = `${pct}%`;
      $('mini-dismiss-btn').classList.toggle('hidden', sessionActive);
    }

    updateLyrics(st.lyrics || {}, st.settings?.show_tamil_reading);
  } catch {
    if (++failedPolls >= 3) {
      $('sidebar-mic').textContent = 'App disconnected';
      document.querySelector('.mic-pill .status-dot').classList.remove('live');
      $('player-status-row').classList.remove('hidden');
      $('player-status-dot').classList.remove('live');
      $('player-status').textContent = 'Connection lost. Reopen Song Sync.';
    }
  } finally {
    polling = false;
  }
}

setInterval(pollState, 300);
pollState();
