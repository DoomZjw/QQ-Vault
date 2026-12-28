'use strict';
/* 群藏 Web UI — 被 App 的本地 HTTP 服务承载，也可由 scripts/dev_server.py 预览。
   数据来自 /vault/...（私密归档），设置/同步/导入导出走 /api/... 和 Android bridge。 */

const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => Array.from(r.querySelectorAll(s));

const THEME_META = {
  qq: {
    name: 'QQ 风格', short: 'QQ', desc: '蓝白渐变顶栏 · 企鹅蓝尖角气泡 · 群头衔徽章',
    dot: '#0099ff',
    lightBar: '#0099ff', lightBarIcons: false,
    darkBar: '#121926', darkBarIcons: false,
    preview: { bg: '#eef1f6', bar: 'linear-gradient(90deg,#12b7f5,#0099ff)', b1: '#ffffff', b2: '#0099ff' },
  },
  native: {
    name: '类原生 Material You', short: 'Material', desc: 'M3 色调层级 · 胶囊聚合圆角 · 无阴影卡片',
    dot: '#6750a4',
    lightBar: '#f3edf7', lightBarIcons: true,
    darkBar: '#141218', darkBarIcons: false,
    preview: { bg: '#f7f2fa', bar: '#e8def8', b1: '#ffffff', b2: '#d0bcff' },
  },
  telegram: {
    name: 'Telegram 风格', short: 'Telegram', desc: '底纹画布 · 气泡内嵌时间双勾 · 七彩发送者名',
    dot: '#3390ec',
    lightBar: '#517da2', lightBarIcons: false,
    darkBar: '#17212b', darkBarIcons: false,
    preview: { bg: 'linear-gradient(135deg,#d6e7cf,#b8d7ce)', bar: '#517da2', b1: '#ffffff', b2: '#effdde' },
  },
};

const state = {
  profiles: [], active: null, profile: null, index: null, group: null, gid: null,
  settings: {}, groups: {}, members: {}, membersByUid: {}, membersByName: {}, msgById: {}, msgBySeq: {}, themes: [],
  view: 'chat', darkMode: false,
  images: [], videos: [], mediaItems: [],
  lbList: [], lbIdx: 0,
  gallerySender: 'all', galleryKind: 'all', gallerySort: 'desc', galleryCols: 3, galleryFavOnly: false,
  chatLimit: 200, chatSenderFilter: null,
  searchOpen: false, searchQuery: '', searchMatches: [], searchCur: -1,
  memberQuery: '', groupFilter: '', chatTab: 'all',
  sidebarOpen: false, accountExpanded: false,
  syncing: false, syncLog: '', lastGid: {},
  pushedDepth: 0, overlayStack: [],
  appInfo: { version: '1.3.1', author: 'DoomZjw', authorUrl: 'https://github.com/DoomZjw', repo: 'DoomZjw/QQ-Vault', repoUrl: 'https://github.com/DoomZjw/QQ-Vault' },
  updateInfo: null, checkingUpdate: false, downloadingUpdate: false, updateDlStatus: null,
};

const LS = {
  get(k, d) { try { const v = localStorage.getItem('qqvault:' + k); return v == null ? d : JSON.parse(v); } catch (e) { return d; } },
  set(k, v) { try { localStorage.setItem('qqvault:' + k, JSON.stringify(v)); } catch (e) {} },
};
const esc = (s) => String(s == null ? '' : s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const escAttr = esc;
const initial = (name) => { const s = String(name || '?').trim(); return s ? s[0].toUpperCase() : '?'; };
const profileBase = () => `/vault/profiles/${encodeURIComponent(state.active)}/`;
const mediaUrl = (p) => profileBase() + String(p || '').split('/').map(encodeURIComponent).join('/');
const avatarUrl = (p) => {
  if (!p) return '';
  const v = (state.index && state.index.syncedAt) || 0;
  return mediaUrl(p) + (v ? `?v=${v}` : '');
};
const fmtTime = (ts) => { if (!ts) return ''; const d = new Date(ts * 1000); return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`; };
const fmtDate = (ts) => { if (!ts) return '未知日期'; const d = new Date(ts * 1000); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`; };
const fmtShortDate = (ts) => {
  if (!ts) return '';
  const d = new Date(ts * 1000), now = new Date();
  if (d.getFullYear() === now.getFullYear() && d.getMonth() === now.getMonth() && d.getDate() === now.getDate()) return fmtTime(ts);
  if (d.getFullYear() === now.getFullYear()) return `${d.getMonth() + 1}/${d.getDate()}`;
  return `${String(d.getFullYear()).slice(2)}/${d.getMonth() + 1}/${d.getDate()}`;
};
const fmtDateTime = (ts) => ts ? `${fmtDate(ts)} ${fmtTime(ts)}` : '未知时间';
const fmtBytes = (b) => {
  b = Number(b) || 0;
  if (b < 1024) return b + ' B';
  if (b < 1024 * 1024) return (b / 1024).toFixed(1) + ' KB';
  if (b < 1024 * 1024 * 1024) return (b / (1024 * 1024)).toFixed(1) + ' MB';
  return (b / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
};
const fmtDuration = (ms) => {
  const s = Math.max(0, Math.round((Number(ms) || 0) / 1000));
  const m = Math.floor(s / 60), r = s % 60;
  return `${m}:${String(r).padStart(2, '0')}`;
};
const hashColorIdx = (key) => {
  const s = String(key || '0'); let h = 0;
  for (let i = 0; i < s.length; i++) h = ((h * 31) + s.charCodeAt(i)) | 0;
  return Math.abs(h) % 7;
};
const isDesktop = () => window.matchMedia && window.matchMedia('(min-width: 860px)').matches;

function toast(msg, ms = 1900) {
  const t = $('#toast'); if (!t) return;
  t.textContent = msg; t.classList.add('show');
  clearTimeout(toast._t); toast._t = setTimeout(() => t.classList.remove('show'), ms);
}
function copyString(text) {
  if (!text) return;
  if (window.QQVaultBridge && window.QQVaultBridge.copyText) { window.QQVaultBridge.copyText(text); return; }
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(text).then(() => toast('已复制')).catch(() => toast('复制失败'));
  } else {
    try {
      const ta = document.createElement('textarea'); ta.value = text; ta.style.position = 'fixed'; ta.style.opacity = '0';
      document.body.appendChild(ta); ta.select(); document.execCommand('copy'); ta.remove(); toast('已复制');
    } catch (e) { toast('复制失败'); }
  }
}

function showSyncIndicator(phase, detail) {
  const el = $('#sync-indicator'); if (!el) return;
  el.classList.remove('hidden');
  const p = $('#sync-phase'), d = $('#sync-detail');
  if (p) p.textContent = phase || '同步中…';
  if (d) d.textContent = detail || '';
  updateSyncUiState(true);
}
function hideSyncIndicator() {
  const el = $('#sync-indicator'); if (el) el.classList.add('hidden');
  updateSyncUiState(false);
}
function updateSyncUiState(syncing) {
  const dot = $('#menu-sync-dot'); if (dot) dot.classList.toggle('hidden', !syncing);
  const sbBtn = $('#sb-sync-btn'); if (sbBtn) { sbBtn.classList.toggle('syncing', syncing); sbBtn.disabled = syncing; }
  const lab = $('#sb-sync-label');
  if (lab) {
    if (syncing) lab.textContent = '同步中…';
    else if (state.settings.lastSyncAt) lab.textContent = '同步 · ' + fmtShortDate(state.settings.lastSyncAt);
    else lab.textContent = '立即同步';
  }
}
function inferRangeLabel(h) {
  h = Number(h) || 0;
  if (h <= 0) return '精确匹配（0 小时）';
  if (h >= 72) return '±3 天（72 小时）';
  if (h % 24 === 0) return `±${h / 24} 天（${h} 小时）`;
  return `±${h} 小时`;
}

async function apiGet(url) {
  const r = await fetch(url, { cache: 'no-store' });
  if (!r.ok) throw new Error('HTTP ' + r.status);
  return r.json();
}
async function apiPost(url, obj) {
  const r = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(obj || {}) });
  return r.json().catch(() => ({}));
}

/* ---------------- sidebar drawer ---------------- */
function openSidebar() {
  if (isDesktop()) return;
  state.sidebarOpen = true;
  const sb = $('#sidebar'), bd = $('#drawer-backdrop');
  if (sb) sb.classList.add('open');
  if (bd) { bd.classList.remove('hidden'); requestAnimationFrame(() => bd.classList.add('open')); }
  updateJumpBtn();
}
function closeSidebar() {
  state.sidebarOpen = false;
  const sb = $('#sidebar'), bd = $('#drawer-backdrop');
  if (sb) sb.classList.remove('open');
  if (bd) { bd.classList.remove('open'); setTimeout(() => { if (!state.sidebarOpen) bd.classList.add('hidden'); }, 220); }
  updateJumpBtn();
}

/* ---------------- overlay history & Android back ---------------- */
function overlayPush(kind) {
  try { history.pushState({ qov: 1 }, ''); state.pushedDepth = (state.pushedDepth || 0) + 1; state.overlayStack.push(kind || 'sheet'); } catch (e) {}
}
window.addEventListener('popstate', () => {
  if (state.pushedDepth > 0) state.pushedDepth--;
  const top = state.overlayStack.pop();
  if (top === 'menu') { hideMenuDirect(); return; }
  if (top === 'lightbox') { hideLightboxDirect(); return; }
  if (top === 'sheet') { hideSheetDirect(); return; }
  if (!$('#menu').classList.contains('hidden')) { hideMenuDirect(); return; }
  if (!$('#lightbox').classList.contains('hidden')) { hideLightboxDirect(); return; }
  if (!$('#sheet').classList.contains('hidden')) hideSheetDirect();
});
window.qqvaultBack = function () {
  const tm = $('#task-modal');
  if (tm && !tm.classList.contains('hidden')) return true;
  if (!$('#menu').classList.contains('hidden')) { closeMenu(); return true; }
  if (!$('#lightbox').classList.contains('hidden')) {
    if (typeof lbState !== 'undefined' && lbState.scale > 1.05) { lbResetZoom(); return true; }
    closeLightbox(); return true;
  }
  if (!$('#sheet').classList.contains('hidden')) {
    if (state.sheetKind === 'ignored') { openStorageSettings(); return true; }
    if (state.sheetKind === 'settings-sub') { openSettings(); return true; }
    closeSheet(); return true;
  }
  if (state.sidebarOpen && !isDesktop()) { closeSidebar(); return true; }
  if (state.searchOpen) { closeSearch(); return true; }
  if (state.view !== 'chat') { setView('chat'); return true; }
  return false;
};
function hideLightboxDirect() {
  $('#lightbox').classList.add('hidden');
  ['#lb-cur-img', '#lb-prev-img', '#lb-next-img'].forEach((sel) => { const el = $(sel); if (el) { el.removeAttribute('src'); el.style.visibility = 'hidden'; el.style.transform = ''; el.style.transition = ''; } });
  const track = $('#lb-track'); if (track) { track.style.transition = 'none'; track.style.transform = 'translateX(0)'; }
  state.lbList = []; state.lbIdx = 0;
  if (typeof lbState !== 'undefined') { lbState.scale = 1; lbState.tx = 0; lbState.ty = 0; lbState.mode = null; lbState.animating = false; }
  updateJumpBtn();
}
function hideSheetDirect() { $('#sheet').classList.add('hidden'); state.sheetKind = ''; updateJumpBtn(); }
function hideMenuDirect() { const m = $('#menu'); if (m) m.classList.add('hidden'); const b = $('#menu-body'); if (b) b.innerHTML = ''; }
function overlayClose(kind) {
  const top = state.overlayStack[state.overlayStack.length - 1];
  if (top === kind && state.pushedDepth > 0) { try { history.back(); return; } catch (e) {} }
  const idx = state.overlayStack.lastIndexOf(kind);
  if (idx >= 0) state.overlayStack.splice(idx, 1);
  if (kind === 'lightbox') hideLightboxDirect(); else if (kind === 'menu') hideMenuDirect(); else hideSheetDirect();
}
function closeAllOverlays() {
  if (!$('#menu').classList.contains('hidden')) hideMenuDirect();
  if (!$('#lightbox').classList.contains('hidden')) hideLightboxDirect();
  if (!$('#sheet').classList.contains('hidden')) hideSheetDirect();
  state.overlayStack = [];
  if (state.sidebarOpen) closeSidebar();
}

/* ---------------- jump to bottom ---------------- */
function updateJumpBtn() {
  const v = $('#view'), btn = $('#jump-bottom'); if (!v || !btn) return;
  const can = state.view === 'chat' && v.scrollHeight > v.clientHeight + 60;
  const atBottom = v.scrollTop + v.clientHeight >= v.scrollHeight - 90;
  const blocked = !$('#lightbox').classList.contains('hidden') || !$('#sheet').classList.contains('hidden') || state.sidebarOpen;
  btn.classList.toggle('hidden', !can || atBottom || blocked);
}

/* ---------------- long press & menus ---------------- */
let lpTimer = null, lpStart = null, lpFiredAt = 0;
function lpSuppressed() { return Date.now() - lpFiredAt < 700; }
function attachLongPress(el, handler) {
  if (!el) return;
  const fire = () => { lpFiredAt = Date.now(); handler(); };
  const start = (x, y) => { lpStart = { x, y }; clearTimeout(lpTimer); lpTimer = setTimeout(fire, 520); };
  const move = (x, y) => { if (lpStart && (Math.abs(x - lpStart.x) > 12 || Math.abs(y - lpStart.y) > 12)) { clearTimeout(lpTimer); lpStart = null; } };
  const end = () => { clearTimeout(lpTimer); lpStart = null; };
  el.addEventListener('touchstart', (e) => { if (e.touches.length > 1) { clearTimeout(lpTimer); lpStart = null; return; } const t = e.touches[0]; start(t.clientX, t.clientY); }, { passive: true });
  el.addEventListener('touchmove', (e) => { const t = e.touches[0]; move(t.clientX, t.clientY); }, { passive: true });
  el.addEventListener('touchend', end, { passive: true });
  el.addEventListener('touchcancel', end, { passive: true });
  el.addEventListener('mousedown', (e) => { if (e.button === 0) start(e.clientX, e.clientY); });
  el.addEventListener('mousemove', (e) => move(e.clientX, e.clientY));
  el.addEventListener('mouseup', end);
  el.addEventListener('mouseleave', end);
  el.addEventListener('contextmenu', (e) => { e.preventDefault(); fire(); });
}

function saveImageFile(file, md5) {
  if (!file) { toast('没有可保存的图片文件'); return; }
  if (window.QQVaultBridge && window.QQVaultBridge.mediaAction) { window.QQVaultBridge.mediaAction(state.active, state.gid, md5 || '', file, 'save'); toast('正在保存到相册…'); }
  else if (window.QQVaultBridge && window.QQVaultBridge.saveImage) { window.QQVaultBridge.saveImage(state.active, file); toast('正在保存到相册…'); }
  else toast('保存到相册功能在 App 内可用');
}
function mediaActionAvailable() { return !!(window.QQVaultBridge && window.QQVaultBridge.mediaAction); }

function openMediaMenu(info) {
  if (!info || !info.md5) return;
  const uin = state.active, gid = state.gid;
  const html = `<div class="set-group"><div class="hint" style="margin-bottom:8px">${esc(info.file ? info.file.split('/').pop() : info.md5)}${info.quality ? ' · ' + esc(String(info.quality).toUpperCase()) : ''}</div>
    ${info.msgId ? '<button class="menu-btn" id="m-locate">定位到聊天位置</button>' : ''}
    ${info.file ? '<button class="menu-btn primary" id="m-save">保存到系统相册</button>' : ''}
    <button class="menu-btn" id="m-del">删除（本次）</button>
    <button class="menu-btn danger" id="m-purge">永久删除（不再同步）</button>
    <div class="hint" style="margin-top:6px">删除：从本机归档移除，下次同步可能恢复。永久删除：加入忽略列表（可在设置里恢复），不影响 QQ 原始缓存。</div></div>`;
  openMenuSheet('媒体操作', html);
  const loc = $('#m-locate');
  if (loc) loc.addEventListener('click', () => { closeAllOverlays(); setTimeout(() => locateMessage(info.msgId), 60); });
  const sv = $('#m-save');
  if (sv) sv.addEventListener('click', () => { saveImageFile(info.file, info.md5); closeMenu(); });
  $('#m-del').addEventListener('click', () => {
    if (!mediaActionAvailable()) { toast('App 内可用'); return; }
    window.QQVaultBridge.mediaAction(uin, gid, info.md5, info.file || '', 'delete');
    toast('已从本机归档删除');
    closeMenu();
  });
  $('#m-purge').addEventListener('click', () => {
    const warn = `<div class="set-group"><div class="hint" style="color:#ff3b30;font-size:13px;line-height:1.7">永久删除这张图？<br>本机归档会移除它，并且之后同步都会跳过它（可在设置 → 永久删除管理中恢复）。QQ 缓存不受影响。</div>
      <button class="menu-btn danger" id="m-purge-yes">确认永久删除</button>
      <button class="menu-btn" id="m-purge-no">取消</button></div>`;
    $('#menu-title').textContent = '永久删除';
    $('#menu-body').innerHTML = warn;
    $('#m-purge-no').addEventListener('click', closeMenu);
    $('#m-purge-yes').addEventListener('click', () => {
      if (!mediaActionAvailable()) { toast('App 内可用'); return; }
      window.QQVaultBridge.mediaAction(uin, gid, info.md5, info.file || '', 'purge');
      toast('已永久删除，之后不再同步这张图');
      closeMenu();
    });
  });
}

function msgPlainText(msg) {
  return (msg.segments || []).map((s) => {
    if (s.k === 'text') return s.text || '';
    if (s.k === 'face') return `[表情${s.text ? ' ' + s.text : ''}]`;
    if (s.k === 'forward') return `[聊天记录] ${s.title || ''}`;
    if (s.k === 'image') return '[图片]';
    if (s.k === 'video') return '[视频]';
    if (s.k === 'system') return s.text || '';
    return '';
  }).filter(Boolean).join('\n').trim();
}

function openMessageMenu(msg) {
  if (!msg) return;
  const si = senderInfo(msg);
  const txt = msgPlainText(msg);
  const html = `<div class="set-group">
    <div class="hint" style="margin-bottom:8px">${esc(si.name)} (${esc(si.uin || '未知')}) · ${esc(fmtDateTime(msg.ts))}</div>
    ${txt ? '<button class="menu-btn primary" id="mm-copy">复制消息文字</button>' : ''}
    <button class="menu-btn" id="mm-sender">只看 TA 的消息</button>
    <button class="menu-btn" id="mm-info">查看消息详情</button>
  </div>`;
  openMenuSheet('消息操作', html);
  const cp = $('#mm-copy');
  if (cp) cp.addEventListener('click', () => { copyString(txt); closeMenu(); });
  $('#mm-sender').addEventListener('click', () => {
    closeMenu();
    setChatSenderFilter({ uin: si.uin, uid: si.uid, name: si.name });
  });
  $('#mm-info').addEventListener('click', () => {
    const segSummary = (msg.segments || []).map((s) => s.k + (s.quality ? `(${s.quality})` : '')).join(', ') || 'empty';
    $('#menu-title').textContent = '消息详情';
    $('#menu-body').innerHTML = `<div class="set-card">
      <div class="set-row"><span>发送者</span><span class="hint">${esc(si.name)}</span></div>
      <div class="set-row"><span>QQ 号</span><span class="hint">${esc(si.uin || '—')}</span></div>
      <div class="set-row"><span>发送时间</span><span class="hint">${esc(fmtDateTime(msg.ts))}</span></div>
      <div class="set-row"><span>消息 ID / Seq</span><span class="hint">${esc(msg.id)} / #${esc(msg.seq || 0)}</span></div>
      <div class="set-row"><span>内容段</span><span class="hint">${esc(segSummary)}</span></div>
      ${msg.recalled ? '<div class="set-row"><span>状态</span><span class="hint" style="color:#ff3b30">已撤回</span></div>' : ''}
      ${msg.cross ? '<div class="set-row"><span>来源</span><span class="hint">跨账号补齐</span></div>' : ''}
    </div>`;
  });
}

/* ---------------- locate message & reply jump ---------------- */
function filteredChatMessages() {
  const all = (state.group && state.group.messages) || [];
  if (!state.chatSenderFilter) return all;
  const f = state.chatSenderFilter;
  return all.filter((m) => {
    const si = senderInfo(m);
    if (f.uin && si.uin && String(si.uin) === String(f.uin)) return true;
    if (f.uid && si.uid && si.uid === f.uid) return true;
    return si.name === f.name;
  });
}

function locateMessage(msgId) {
  if (!msgId) { toast('找不到对应消息'); return; }
  closeAllOverlays();
  if (state.chatSenderFilter) {
    const inFiltered = filteredChatMessages().some((m) => String(m.id) === String(msgId));
    if (!inFiltered) clearChatSenderFilter(true);
  }
  const msgs = filteredChatMessages();
  const idx = msgs.findIndex((m) => String(m.id) === String(msgId));
  if (idx < 0) { toast('这条消息不在当前归档里'); return; }
  const needed = msgs.length - idx + 25;
  if (needed > state.chatLimit) state.chatLimit = needed;
  state._stickBottom = false;
  if (state.view !== 'chat') {
    state.view = 'chat';
    updateViewUi();
    LS.set('ui', { view: 'chat', groups: state.lastGid });
  }
  renderChat(true);
  requestAnimationFrame(() => {
    const el = $$('.msg', $('#view')).find((m) => String(m.dataset.mid) === String(msgId));
    if (!el) return;
    el.scrollIntoView({ block: 'center', behavior: 'smooth' });
    el.classList.remove('msg-flash');
    void el.offsetWidth;
    el.classList.add('msg-flash');
    setTimeout(() => el.classList.remove('msg-flash'), 2100);
    updateJumpBtn();
  });
}

function jumpToReply(seq, targetId) {
  const msgs = (state.group && state.group.messages) || [];
  let found = null;
  if (targetId && String(targetId) !== '0') found = msgs.find((m) => String(m.id) === String(targetId));
  if (!found && seq && String(seq) !== '0') found = msgs.find((m) => String(m.seq) === String(seq));
  if (found) locateMessage(found.id);
  else toast('原消息不在当前归档记录中');
}

/* ---------------- search & date jump ---------------- */
function openSearch() {
  state.searchOpen = true;
  $('#search-bar').classList.remove('hidden');
  const inp = $('#search-input');
  inp.placeholder = state.view === 'gallery' ? '搜索发图人、转发标题或文件名…' : state.view === 'members' ? '搜索成员昵称、群名片或 QQ 号…' : '搜索消息文字、转发记录或发送者…';
  inp.value = state.searchQuery;
  updateSearchControls();
  inp.focus();
}
function closeSearch() {
  state.searchOpen = false;
  state.searchQuery = '';
  state.searchMatches = [];
  state.searchCur = -1;
  state.memberQuery = '';
  $('#search-bar').classList.add('hidden');
  $('#search-input').value = '';
  render();
}
function updateSearchControls() {
  const isChat = state.view === 'chat';
  $('#search-prev').classList.toggle('hidden', !isChat);
  $('#search-next').classList.toggle('hidden', !isChat);
  $('#search-clear').classList.toggle('hidden', !state.searchQuery);
  const cnt = $('#search-count');
  if (!isChat || !state.searchQuery) { cnt.textContent = ''; return; }
  cnt.textContent = state.searchMatches.length ? `${state.searchCur + 1}/${state.searchMatches.length}` : '0 条';
}
function runSearch(q) {
  state.searchQuery = String(q || '').trim();
  if (state.view === 'gallery') { updateSearchControls(); renderGallery(); return; }
  if (state.view === 'members') { state.memberQuery = state.searchQuery; updateSearchControls(); renderMembers(); return; }
  state.searchMatches = [];
  state.searchCur = -1;
  if (state.searchQuery) {
    const low = state.searchQuery.toLowerCase();
    const msgs = filteredChatMessages();
    for (const m of msgs) {
      const si = senderInfo(m);
      if ((si.name || '').toLowerCase().includes(low)) { state.searchMatches.push(m.id); continue; }
      const hay = (m.segments || []).map((s) => {
        if (s.k === 'text') return s.text || '';
        if (s.k === 'system') return s.text || '';
        if (s.k === 'forward') {
          let t = (s.title || '') + ' ' + (s.preview || []).join(' ');
          for (const it of s.items || []) t += ' ' + msgPlainText(it);
          return t;
        }
        return '';
      }).join(' ').toLowerCase();
      if (hay.includes(low)) state.searchMatches.push(m.id);
    }
    if (state.searchMatches.length) {
      state.searchCur = state.searchMatches.length - 1;
      locateMessage(state.searchMatches[state.searchCur]);
    } else {
      renderChat(true);
    }
  } else {
    renderChat(true);
  }
  updateSearchControls();
}
function stepSearch(dir) {
  if (!state.searchMatches.length) return;
  const n = state.searchMatches.length;
  state.searchCur = (state.searchCur + dir + n) % n;
  updateSearchControls();
  locateMessage(state.searchMatches[state.searchCur]);
}

function openDateJumpSheet() {
  const msgs = filteredChatMessages();
  if (!msgs.length) { toast('没有可跳转的消息'); return; }
  const byDate = new Map();
  for (const m of msgs) {
    const d = fmtDate(m.ts);
    if (!byDate.has(d)) byDate.set(d, { date: d, count: 0, firstId: m.id });
    byDate.get(d).count++;
  }
  const days = Array.from(byDate.values()).reverse();
  let html = `<div class="hint" style="margin-bottom:8px">共 ${days.length} 天有聊天记录，点选日期直接定位到当天首条消息。</div><div class="set-card">`;
  for (const d of days) {
    html += `<button class="list-item date-jump-item" data-mid="${escAttr(d.firstId)}"><span class="t"><b>${esc(d.date)}</b></span><span class="hint">${d.count} 条</span></button>`;
  }
  html += '</div>';
  openSheet('按日期跳转', html);
  $$('.date-jump-item', $('#sheet-body')).forEach((b) => b.addEventListener('click', () => {
    const mid = b.dataset.mid;
    closeSheet();
    setTimeout(() => locateMessage(mid), 80);
  }));
}

function setChatSenderFilter(f) {
  state.chatSenderFilter = f;
  state.chatLimit = 250;
  updateFilterBanner();
  if (state.view !== 'chat') setView('chat');
  else renderChat();
}
function clearChatSenderFilter(silent) {
  state.chatSenderFilter = null;
  updateFilterBanner();
  if (!silent && state.view === 'chat') renderChat();
}
function updateFilterBanner() {
  const b = $('#filter-banner'), t = $('#filter-banner-text');
  if (!state.chatSenderFilter || state.view !== 'chat') { b.classList.add('hidden'); return; }
  const count = filteredChatMessages().length;
  t.textContent = `正在只看「${state.chatSenderFilter.name}」的消息 · 共 ${count} 条`;
  b.classList.remove('hidden');
}

/* ---------------- group selection & sync ---------------- */
async function startSyncFlow(forcePick) {
  if (state.syncing || state._discovering) return;
  closeSidebar();
  state._discovering = true;
  const eb = $('#empty-sync'); if (eb) { eb.disabled = true; eb.textContent = '正在读取会话列表…'; }
  const pb = $('#pick-groups'); if (pb) pb.disabled = true;
  showSyncIndicator('正在读取 QQ 数据库与会话列表…', '首次读取大库可能需要约半分钟，请稍候');
  try {
    const start = await apiPost('/api/discover-groups', {});
    if (!start || !start.ok) {
      toast('读取群列表失败: ' + ((start && start.error) || '网页预览模式不支持'), 3200);
      return;
    }
    let disc = null;
    for (let i = 0; i < 1800; i++) {
      await new Promise((r) => setTimeout(r, 350));
      const st = await apiGet('/api/discover-status').catch(() => null);
      if (!st) continue;
      if (st.running) {
        const last = Array.isArray(st.log) && st.log.length ? String(st.log[st.log.length - 1]).replace(/^\[\d+ms\]\s*/, '') : '';
        showSyncIndicator(st.phase || '正在读取会话列表…', last);
        continue;
      }
      if (st.error) { toast('读取群列表失败: ' + st.error, 3600); return; }
      disc = st.result;
      break;
    }
    if (!disc || !disc.ok) { toast('读取群列表超时或失败', 3200); return; }
    hideSyncIndicator();
    const uin = disc.uin; const groups = disc.groups || [];
    let sel = disc.selected;
    if (!sel && state.settings.selectedGroups && state.settings.selectedGroups[uin]) sel = state.settings.selectedGroups[uin];
    if (!forcePick && sel && sel.length) { doSync(); return; }
    showGroupChooser(uin, groups, sel || []);
  } catch (e) {
    toast('读取群列表失败: ' + (e.message || '网页预览模式不支持'), 3200);
  } finally {
    state._discovering = false;
    if (!state.syncing) hideSyncIndicator();
    const eb2 = $('#empty-sync'); if (eb2) { eb2.disabled = false; eb2.textContent = '选择群并同步'; }
    const pb2 = $('#pick-groups'); if (pb2) pb2.disabled = false;
  }
}
function showGroupChooser(uin, groups, preselected) {
  const pre = new Set((preselected || []).map(String));
  const grpList = (groups || []).filter((g) => (g.chatType || 'group') !== 'c2c');
  const c2cList = (groups || []).filter((g) => g.chatType === 'c2c');
  const all = preselected && preselected.length ? pre : new Set(grpList.map((g) => String(g.id)));
  const renderRows = (arr, cls) => arr.map((g) =>
    `<label class="list-item"><input type="checkbox" class="grp-cb ${cls}" value="${escAttr(g.id)}" ${all.has(String(g.id)) ? 'checked' : ''} style="width:18px;height:18px"><span class="t"><b>${esc(g.name || g.id)}</b><small>${esc(g.peerUin || g.id)} · ${g.messageCount || 0} 条${g.chatType === 'c2c' ? ' · 私聊' : ` · ${g.memberCount || 0} 人`}</small></span></label>`
  ).join('');
  let html = `<div class="hint" style="margin-bottom:10px">勾选要镜像的群聊或私聊，未勾选的会话不会被归档。以后随时可重新选择。</div>`;
  if (grpList.length) {
    html += `<div class="set-group"><h4>群聊（${grpList.length}）</h4><div class="set-card">${renderRows(grpList, 'cb-group')}</div></div>`;
  }
  if (c2cList.length) {
    html += `<div class="set-group"><h4>私聊（${c2cList.length}）</h4><div class="set-card">${renderRows(c2cList, 'cb-c2c')}</div></div>`;
  }
  html += `<div style="display:flex;gap:8px;margin-top:12px">
    <button class="btn secondary" id="grp-all" style="flex:1">全选群聊</button>
    ${c2cList.length ? '<button class="btn secondary" id="c2c-all" style="flex:1">全选私聊</button>' : ''}
    <button class="btn" id="grp-ok" style="flex:1.2">确定并同步</button>
  </div>`;
  openSheet('选择要读取的会话', html);
  $('#grp-all').addEventListener('click', () => {
    const cbs = $$('.cb-group', $('#sheet-body'));
    const allOn = cbs.every((c) => c.checked);
    cbs.forEach((c) => { c.checked = !allOn; });
  });
  const ca = $('#c2c-all');
  if (ca) ca.addEventListener('click', () => {
    const cbs = $$('.cb-c2c', $('#sheet-body'));
    const allOn = cbs.every((c) => c.checked);
    cbs.forEach((c) => { c.checked = !allOn; });
  });
  $('#grp-ok').addEventListener('click', async () => {
    const gids = $$('.grp-cb', $('#sheet-body')).filter((c) => c.checked).map((c) => c.value);
    if (!gids.length) { toast('至少选择一个会话'); return; }
    const r = await apiPost('/api/select-groups', { uin, gids });
    if (!r || !r.ok) { toast('保存选择失败: ' + ((r && r.error) || '')); return; }
    state.settings.selectedGroups = Object.assign({}, state.settings.selectedGroups || {}, { [uin]: gids });
    closeSheet();
    doSync();
  });
}

/* ---------------- avatars (with frame fixed inside .avatar-wrap!) ---------------- */
function frameSrc(si) {
  if (!si) return '';
  if (si.frame) return avatarUrl(si.frame);
  if (si.uin) return avatarUrl(`avatars/frame_${si.uin}.png`);
  return '';
}
function avatarHtml(path, name, size = 'sm', idAttr = '', framePath = '') {
  const url = path ? avatarUrl(path) : '';
  const idPart = idAttr ? ` id="${escAttr(idAttr)}"` : '';
  return `<span class="avatar-wrap ${size}"${idPart}><span class="avatar-init">${esc(initial(name))}</span>${url ? `<img class="avatar" src="${escAttr(url)}" alt="" onerror="this.remove()">` : ''}${framePath ? `<img class="avatar-frame" src="${escAttr(framePath)}" alt="" onerror="this.remove()">` : ''}</span>`;
}

/* ---------------- theme & dark mode ---------------- */
function syncSystemBars() {
  const tid = state.settings.theme || 'qq';
  const meta = THEME_META[tid] || THEME_META.qq;
  const hex = state.darkMode ? meta.darkBar : meta.lightBar;
  const lightIcons = state.darkMode ? meta.darkBarIcons : meta.lightBarIcons;
  if (window.QQVaultBridge && window.QQVaultBridge.setSystemBars) {
    try { window.QQVaultBridge.setSystemBars(hex, lightIcons); } catch (e) {}
  }
}
function applyTheme(id, silent) {
  const t = state.themes.find((x) => x.id === id) || state.themes[0];
  if (!t) return;
  $('#theme-css').href = 'themes/' + t.file;
  document.body.dataset.theme = t.id;
  state.settings.theme = t.id;
  renderSidebarThemeStrip();
  syncSystemBars();
  if (!silent) saveSettings({ theme: t.id });
}
function applyDarkMode(on, silent) {
  state.darkMode = !!on;
  document.body.dataset.mode = state.darkMode ? 'dark' : 'light';
  state.settings.darkMode = state.darkMode;
  LS.set('darkMode', state.darkMode);
  syncSystemBars();
  if (!silent) saveSettings({ darkMode: state.darkMode });
}
function renderSidebarThemeStrip() {
  const strip = $('#sb-theme-strip'); if (!strip) return;
  const cur = state.settings.theme || 'qq';
  strip.innerHTML = state.themes.map((t) => {
    const m = THEME_META[t.id] || { short: t.name || t.id, dot: '#0099ff' };
    return `<button class="sb-theme-pill ${cur === t.id ? 'active' : ''}" data-sb-theme="${escAttr(t.id)}"><i class="dot" style="background:${escAttr(m.dot)}"></i><span>${esc(m.short)}</span></button>`;
  }).join('');
  $$('[data-sb-theme]', strip).forEach((b) => b.addEventListener('click', () => {
    applyTheme(b.dataset.sbTheme);
    toast('已切换：' + ((THEME_META[b.dataset.sbTheme] && THEME_META[b.dataset.sbTheme].name) || b.dataset.sbTheme));
  }));
}

/* ---------------- sidebar rendering ---------------- */
function renderSidebarAccounts() {
  const list = $('#sb-account-list'); if (!list) return;
  let html = '';
  for (const p of state.profiles) {
    const on = String(p.uin) === String(state.active);
    html += `<button class="sb-acc-row ${on ? 'active' : ''}" data-uin="${escAttr(p.uin)}">
      ${avatarHtml(p.avatar || `avatars/${p.uin}.jpg`, p.nickname || p.uin, 'sm')}
      <span class="t"><b>${esc(p.nickname || p.uin)}</b><small>${esc(p.uin)}</small></span>
      ${on ? '<span>✓</span>' : ''}
    </button>`;
  }
  html += `<button class="sb-acc-row" id="sb-import-acc"><span class="t"><b>+ 导入其他账号归档</b><small>支持 .zip 群归档自动合并</small></span></button>`;
  list.innerHTML = html;
  $$('[data-uin]', list).forEach((b) => b.addEventListener('click', async () => {
    state.accountExpanded = false;
    list.classList.add('hidden');
    $('#sb-account-toggle').classList.remove('expanded');
    await loadProfile(b.dataset.uin);
    render();
    closeSidebar();
  }));
  const imp = $('#sb-import-acc', list);
  if (imp) imp.addEventListener('click', () => {
    closeSidebar();
    if (window.QQVaultBridge && window.QQVaultBridge.importArchive) window.QQVaultBridge.importArchive();
    else toast('导入功能在 App 内可用');
  });
}

function renderSidebarGroups() {
  const wrap = $('#sb-groups'); if (!wrap) return;
  const all = (state.index && state.index.groups) || [];
  const hasC2c = all.some((g) => g.chatType === 'c2c');
  const tabs = $('#sb-chat-tabs');
  if (tabs) {
    tabs.classList.toggle('hidden', !hasC2c);
    $$('.sb-ctab', tabs).forEach((b) => b.classList.toggle('active', b.dataset.ctype === state.chatTab));
  }
  const fwrap = $('#sb-group-filter-wrap');
  if (fwrap) fwrap.classList.toggle('hidden', all.length < 5);
  const q = (state.groupFilter || '').trim().toLowerCase();
  const list = all.slice().sort((a, b) => (b.lastTs || 0) - (a.lastTs || 0)).filter((g) => {
    const ct = g.chatType || 'group';
    if (hasC2c && state.chatTab !== 'all' && ct !== state.chatTab) return false;
    return !q || String(g.name || '').toLowerCase().includes(q) || String(g.id || '').includes(q) || String(g.peerUin || '').includes(q);
  });
  if (!list.length) {
    wrap.innerHTML = `<div class="hint" style="padding:12px 10px">${all.length ? '没有匹配的会话' : '暂无已归档会话'}</div>`;
    return;
  }
  wrap.innerHTML = list.map((g) => {
    const on = String(g.id) === String(state.gid);
    const isC2c = g.chatType === 'c2c';
    const av = g.avatar || (isC2c ? (g.peerUin ? `avatars/${g.peerUin}.jpg` : '') : `avatars/group_${g.id}.jpg`);
    return `<button class="sb-group-item ${on ? 'active' : ''}" data-gid="${escAttr(g.id)}">
      ${avatarHtml(av, g.name || g.id, 'sm')}
      <span class="sb-g-main">
        <span class="sb-g-top"><span class="sb-g-name">${isC2c ? '<i class="sb-c2c-tag">私聊</i>' : ''}${esc(g.name || g.id)}</span><span class="sb-g-date">${esc(fmtShortDate(g.lastTs))}</span></span>
        <span class="sb-g-meta">${g.messageCount || 0} 条 · ${g.images || 0} 图</span>
      </span>
    </button>`;
  }).join('');
  $$('.sb-group-item', wrap).forEach((b) => b.addEventListener('click', async () => {
    const gid = b.dataset.gid;
    closeSidebar();
    if (gid !== String(state.gid)) {
      await loadGroup(gid);
      state._scrolledGid = null;
      state.chatLimit = 200;
      state.chatSenderFilter = null;
      updateFilterBanner();
    }
    render();
  }));
}

function updateNavBadges() {
  const mc = (state.group && state.group.messages && state.group.messages.length) || 0;
  const gc = state.mediaItems.length;
  const mb = (state.group && state.group.members && state.group.members.length) || 0;
  const b1 = $('#nav-badge-chat'), b2 = $('#nav-badge-gallery'), b3 = $('#nav-badge-members');
  if (b1) b1.textContent = mc || '';
  if (b2) b2.textContent = gc || '';
  if (b3) b3.textContent = mb || '';
}

function updateViewUi() {
  document.body.dataset.view = state.view;
  $('#view-toggle').textContent = state.view === 'gallery' ? '聊天' : '图墙';
  $('#date-btn').classList.toggle('hidden', state.view !== 'chat');
  $$('.sb-nav-item').forEach((b) => b.classList.toggle('active', b.dataset.nav === state.view));
  updateFilterBanner();
  updateJumpBtn();
}

function setView(v) {
  state.view = v;
  state._stickBottom = false;
  updateViewUi();
  LS.set('ui', { view: v, groups: state.lastGid });
  saveSettings({ view: v });
  $('#view').scrollTop = 0;
  render();
  requestAnimationFrame(updateJumpBtn);
}

/* ---------------- boot & events ---------------- */
async function boot() {
  try {
    const profs = await apiGet('/vault/profiles.json');
    state.profiles = profs.profiles || [];
    apiGet('/api/app-info').then((info) => { if (info && info.ok) state.appInfo = info; }).catch(() => {});
    document.addEventListener('click', (e) => {
      const btn = e.target && e.target.closest ? e.target.closest('[data-ext-video]') : null;
      if (btn && window.QQVaultBridge && window.QQVaultBridge.openExternalVideo) {
        e.stopPropagation();
        window.QQVaultBridge.openExternalVideo(state.active, btn.dataset.extVideo);
      }
    });
    try { state.settings = await apiGet('/api/settings'); } catch (e) { state.settings = await apiGet('/vault/settings.json').catch(() => ({})); }
    try { const th = await apiGet('/themes/index.json'); state.themes = th.themes || th || []; } catch (e) { state.themes = [{ id: 'qq', name: 'QQ 风格', file: 'qq.css' }]; }
    const saved = LS.get('ui', {});
    state.view = saved.view || state.settings.view || 'chat';
    if (!['chat', 'gallery', 'members'].includes(state.view)) state.view = 'chat';
    state.lastGid = saved.groups || {};
    state.galleryCols = LS.get('galleryCols', 3);
    state.gallerySort = LS.get('gallerySort', 'desc');
    const dm = state.settings.darkMode != null ? state.settings.darkMode : LS.get('darkMode', false);
    applyDarkMode(dm, true);
    applyTheme(state.settings.theme || 'qq', true);
    bindGlobal();
    updateViewUi();
    updateSyncUiState(false);
    const want = profs.active || (state.profiles[0] && state.profiles[0].uin);
    if (want) { await loadProfile(want); render(); }
    else showEmptyState();
    watchRunningSync();
  } catch (e) {
    $('#view').innerHTML = `<div class="empty">加载失败：${esc(e.message || e)}<br><br>${esc(location.href)}</div>`;
  }
}

function showEmptyState() {
  $('#profile-name').textContent = '还没有归档';
  $('#profile-uin').textContent = '';
  $('#group-name').textContent = '群藏';
  $('#group-meta').textContent = '尚未同步群聊';
  const paw = $('#profile-avatar-wrap'); if (paw) paw.outerHTML = avatarHtml('', '?', 'md', 'profile-avatar-wrap');
  const gaw = $('#group-avatar-wrap'); if (gaw) gaw.outerHTML = avatarHtml('', '群', 'sm', 'group-avatar-wrap');
  renderSidebarAccounts();
  renderSidebarGroups();
  updateNavBadges();
  const v = $('#view');
  v.innerHTML = `<div class="empty">还没有同步过 QQ 群聊<br><br><button class="btn" id="empty-sync">选择群并同步</button><div class="hint" style="margin-top:14px">首次同步会先列出群让你选择，然后请求 root 权限（SukiSU 弹窗里允许并记住）</div></div>`;
  const b = $('#empty-sync'); if (b) b.addEventListener('click', () => startSyncFlow());
}

function bindGlobal() {
  $('#menu-btn').addEventListener('click', () => state.sidebarOpen ? closeSidebar() : openSidebar());
  $('#drawer-backdrop').addEventListener('click', closeSidebar);
  $('#dark-toggle').addEventListener('click', () => {
    applyDarkMode(!state.darkMode);
    toast(state.darkMode ? '已切换到深色模式' : '已切换到浅色模式');
  });
  $('#sb-account-toggle').addEventListener('click', () => {
    state.accountExpanded = !state.accountExpanded;
    $('#sb-account-list').classList.toggle('hidden', !state.accountExpanded);
    $('#sb-account-toggle').classList.toggle('expanded', state.accountExpanded);
  });
  $$('.sb-nav-item').forEach((b) => b.addEventListener('click', () => {
    closeSidebar();
    setView(b.dataset.nav);
  }));
  $('#sb-pick-groups').addEventListener('click', () => startSyncFlow(true));
  $$('.sb-ctab').forEach((b) => b.addEventListener('click', () => { state.chatTab = b.dataset.ctype || 'all'; renderSidebarGroups(); }));
  $('#sb-group-filter').addEventListener('input', (e) => { state.groupFilter = e.target.value; renderSidebarGroups(); });
  $('#sb-sync-btn').addEventListener('click', () => startSyncFlow());
  $('#settings-btn').addEventListener('click', () => { closeSidebar(); openSettings(); });

  $('#group-btn').addEventListener('click', () => {
    if (!state.group) { openSidebar(); return; }
    setView(state.view === 'members' ? 'chat' : 'members');
  });
  $('#view-toggle').addEventListener('click', () => setView(state.view === 'gallery' ? 'chat' : 'gallery'));
  $('#search-btn').addEventListener('click', () => state.searchOpen ? closeSearch() : openSearch());
  $('#date-btn').addEventListener('click', openDateJumpSheet);

  let searchTimer = null;
  $('#search-input').addEventListener('input', (e) => {
    clearTimeout(searchTimer);
    const val = e.target.value;
    searchTimer = setTimeout(() => runSearch(val), 180);
  });
  $('#search-clear').addEventListener('click', () => { $('#search-input').value = ''; runSearch(''); $('#search-input').focus(); });
  $('#search-prev').addEventListener('click', () => stepSearch(-1));
  $('#search-next').addEventListener('click', () => stepSearch(1));
  $('#search-close').addEventListener('click', closeSearch);
  $('#filter-banner-clear').addEventListener('click', () => clearChatSenderFilter());

  $('#sheet').addEventListener('click', (e) => { if (e.target.id === 'sheet') closeSheet(); });
  $('.sheet-close').addEventListener('click', closeSheet);
  $('#menu').addEventListener('click', (e) => { if (e.target.id === 'menu') closeMenu(); });
  $('.menu-close').addEventListener('click', closeMenu);

  $('#lb-close').addEventListener('click', closeLightbox);
  $('#lb-prev').addEventListener('click', () => stepLightbox(-1));
  $('#lb-next').addEventListener('click', () => stepLightbox(1));
  $('#lb-fav').addEventListener('click', toggleFav);
  $('#lb-locate').addEventListener('click', () => { const img = state.lbList[state.lbIdx]; if (img && img.msgId) locateMessage(img.msgId); else toast('无关联聊天消息'); });
  $('#lb-save').addEventListener('click', () => { const img = state.lbList[state.lbIdx]; if (img) saveImageFile(img.file, img.md5); });
  $('#lb-more').addEventListener('click', () => { const img = state.lbList[state.lbIdx]; if (img) openMediaMenu(img); });

  const view = $('#view');
  view.addEventListener('scroll', () => {
    const atBottom = view.scrollTop + view.clientHeight >= view.scrollHeight - 90;
    if (!state._programmaticScroll) state._stickBottom = atBottom;
    updateJumpBtn();
    // Auto-load older messages smoothly when scrolling near top of chat
    if (state.view === 'chat' && view.scrollTop < 120 && !state._loadingMore) {
      const total = filteredChatMessages().length;
      if (state.chatLimit < total) {
        state._loadingMore = true;
        const oldH = view.scrollHeight;
        state.chatLimit = Math.min(total, state.chatLimit + 200);
        renderChat(true);
        view.scrollTop += (view.scrollHeight - oldH);
        setTimeout(() => { state._loadingMore = false; }, 160);
      }
    }
  });
  view.addEventListener('load', () => { if (state._stickBottom && state.view === 'chat') view.scrollTop = view.scrollHeight; updateJumpBtn(); }, true);
  $('#jump-bottom').addEventListener('click', () => { state._stickBottom = true; view.scrollTo({ top: view.scrollHeight, behavior: 'smooth' }); updateJumpBtn(); });
  view.addEventListener('click', (e) => {
    const a = e.target.closest ? e.target.closest('a.ext-link') : null;
    if (!a) return;
    e.preventDefault();
    const u = a.getAttribute('href');
    if (window.QQVaultBridge && window.QQVaultBridge.openExternal) window.QQVaultBridge.openExternal(u);
    else { try { window.open(u, '_blank', 'noopener'); } catch (err) {} }
  });

  // Left-edge swipe to open mobile sidebar, swipe-left on sidebar to close
  let edgeTouch = null;
  document.addEventListener('touchstart', (e) => {
    if (isDesktop() || e.touches.length !== 1) return;
    if (!$('#lightbox').classList.contains('hidden') || !$('#sheet').classList.contains('hidden') || !$('#menu').classList.contains('hidden')) return;
    const t = e.touches[0];
    if (!state.sidebarOpen && t.clientX < 28) edgeTouch = { mode: 'open', x: t.clientX, y: t.clientY };
    else if (state.sidebarOpen && t.clientX < 320) edgeTouch = { mode: 'close', x: t.clientX, y: t.clientY };
  }, { passive: true });
  document.addEventListener('touchend', (e) => {
    if (!edgeTouch) return;
    const t = e.changedTouches[0];
    const dx = t.clientX - edgeTouch.x, dy = t.clientY - edgeTouch.y;
    if (Math.abs(dx) > 55 && Math.abs(dx) > Math.abs(dy) * 1.4) {
      if (edgeTouch.mode === 'open' && dx > 0) openSidebar();
      else if (edgeTouch.mode === 'close' && dx < 0) closeSidebar();
    }
    edgeTouch = null;
  }, { passive: true });

  initLightboxGestures();
  attachLongPress($('#lb-cur-img'), () => { const im = state.lbList[state.lbIdx]; if (im && im.md5) openMediaMenu(im); });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') { window.qqvaultBack(); }
    if (!$('#lightbox').classList.contains('hidden')) {
      if (e.key === 'ArrowLeft') stepLightbox(-1);
      if (e.key === 'ArrowRight') stepLightbox(1);
    }
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'f') { e.preventDefault(); openSearch(); }
  });
}

/* ---------------- data loading ---------------- */
async function loadProfile(uin) {
  state.active = String(uin); state.profile = null; state.index = null; state.groups = {};
  state.index = await apiGet(`/vault/profiles/${encodeURIComponent(uin)}/index.json`);
  state.profile = state.profiles.find((p) => String(p.uin) === String(uin)) || { uin: state.index.uin, nickname: state.index.nickname };
  $('#profile-name').textContent = state.profile.nickname || state.index.nickname || state.profile.uin;
  $('#profile-uin').textContent = 'QQ ' + (state.profile.uin || state.index.uin || '');
  const pav = state.profile.avatar || state.index.avatar || `avatars/${state.active}.jpg`;
  const pw = $('#profile-avatar-wrap');
  if (pw) pw.outerHTML = avatarHtml(pav, state.profile.nickname || state.profile.uin, 'md', 'profile-avatar-wrap', frameSrc({ uin: state.active }));
  state.groups = {};
  (state.index.groups || []).forEach((g) => { state.groups[String(g.id)] = g; });
  const groups = state.index.groups || [];
  const want = state.lastGid[state.active] || (groups[0] && String(groups[0].id));
  renderSidebarAccounts();
  if (want && state.groups[want]) await loadGroup(want);
  else { state.group = null; state.gid = null; state.members = {}; state.images = []; state.videos = []; state.mediaItems = []; renderSidebarGroups(); updateNavBadges(); }
  LS.set('ui', { view: state.view, groups: Object.assign({}, state.lastGid, state.active ? { [state.active]: state.gid } : {}) });
}

async function loadGroup(gid) {
  state.gid = String(gid);
  state.group = await apiGet(`/vault/profiles/${encodeURIComponent(state.active)}/groups/${encodeURIComponent(gid)}.json`);
  state.members = {}; state.membersByUid = {}; state.membersByName = {};
  state.msgById = {}; state.msgBySeq = {};
  for (const m of state.group.members || []) {
    state.members[String(m.uin)] = m;
    if (m.uid) state.membersByUid[m.uid] = m;
    if (m.name) state.membersByName[m.name] = m;
  }
  for (const m of state.group.messages || []) {
    if (m.id != null) state.msgById[String(m.id)] = m;
    if (m.seq && Number(m.seq) > 0) state.msgBySeq[String(m.seq)] = m;
  }
  collectMedia();
  const g = state.groups[state.gid] || state.group;
  const isC2c = (state.group.chatType || g.chatType) === 'c2c';
  $('#group-name').textContent = g.name || state.group.name || state.gid;
  $('#group-meta').textContent = isC2c
    ? `私聊 · ${(state.group.messages || []).length} 条 · ${state.mediaItems.length} 媒体`
    : `${(state.group.members || []).length} 人 · ${(state.group.messages || []).length} 条 · ${state.mediaItems.length} 媒体`;
  const puin = state.group.peerUin || g.peerUin || '';
  const gav = g.avatar || (isC2c ? (puin ? `avatars/${puin}.jpg` : '') : (state.group.name ? `avatars/group_${state.gid}.jpg` : ''));
  const gw = $('#group-avatar-wrap');
  if (gw) gw.outerHTML = avatarHtml(gav, g.name || state.gid, 'sm', 'group-avatar-wrap');
  state.lastGid[state.active] = state.gid;
  LS.set('ui', { view: state.view, groups: state.lastGid });
  renderSidebarGroups();
  updateNavBadges();
}

function senderInfo(msg) {
  const s = (msg && msg.sender) || {};
  const m = state.members[String(s.uin)] || state.membersByUid[s.uid] || {};
  return {
    uin: s.uin, uid: s.uid,
    name: m.card || m.name || s.name || (s.uin ? String(s.uin) : '未知'),
    role: m.role || '', avatar: m.avatar || (s.uin ? `avatars/${s.uin}.jpg` : ''), frame: m.frame || s.frame || '',
  };
}

function forwardHasNestedIncomplete(seg) {
  if (!seg || seg.k !== 'forward') return false;
  const items = seg.items || [];
  if (!items.length) return true;
  for (const it of items) for (const cs of it.segments || []) {
    if (cs.k === 'forward' && forwardHasNestedIncomplete(cs)) return true;
  }
  return false;
}

function collectMedia() {
  const imgs = [], vids = [], all = [];
  const addImg = (s, senderName, ts, msgId, fwdKey, fwdTitle, stackWarn, inferred) => {
    if (s.status !== 'ok' || !s.file) return;
    const item = {
      kind: 'image', md5: s.md5, file: s.file, name: s.name || '', quality: s.quality || '',
      status: s.status, sender: senderName, ts, msgId, fwdKey, fwdTitle,
      stackWarn: !!stackWarn, inferred: !!inferred,
      caption: s.caption || `${senderName} · ${fmtDateTime(ts)}`,
    };
    imgs.push(item); all.push(item);
  };
  const addVid = (s, senderName, ts, msgId, fwdKey, fwdTitle, stackWarn) => {
    if (s.status !== 'ok' && s.status !== 'thumb') return;
    if (!s.file && !s.thumb) return;
    const item = {
      kind: 'video', md5: s.md5, file: s.file || '', thumb: s.thumb || '', name: s.name || '',
      duration: s.duration || 0, status: s.status, sender: senderName, ts, msgId, fwdKey, fwdTitle,
      stackWarn: !!stackWarn,
      caption: `${senderName} · 视频 · ${fmtDateTime(ts)}`,
    };
    vids.push(item); all.push(item);
  };
  const walk = (segs, senderName, ts, msgId, fwdKey, fwdTitle, stackWarn) => {
    for (const s of segs || []) {
      if (s.k === 'image') addImg(s, senderName, ts, msgId, fwdKey, fwdTitle, stackWarn, false);
      else if (s.k === 'video') addVid(s, senderName, ts, msgId, fwdKey, fwdTitle, stackWarn);
      else if (s.k === 'forward') {
        const top = !fwdKey;
        const key = fwdKey || `${msgId}:${s.resid || s.title || 'fwd'}`;
        const title = fwdTitle || s.title || '聊天记录';
        let warn = stackWarn;
        if (top && forwardHasNestedIncomplete(s)) warn = true;
        for (const it of s.items || []) {
          const nm = (it.sender && it.sender.name) || (state.members[String(it.sender && it.sender.uin)] || {}).name || 'QQ用户';
          walk(it.segments, nm, it.ts, msgId, key, title, warn);
        }
        if (s.inferred && s.inferred.length) {
          for (const inf of s.inferred) addImg(inf, '嵌套转发推断', inf.ts || ts, msgId, key, title, true, true);
        }
      }
    }
  };
  for (const msg of (state.group && state.group.messages) || []) walk(msg.segments, senderInfo(msg).name, msg.ts, msg.id, null, null, false);
  state.images = imgs;
  state.videos = vids;
  state.mediaItems = all;
}

/* ---------------- QQ classic faces & reactions ---------------- */
const QQ_FACES = {
  0:['😮','惊讶'],1:['😒','撇嘴'],2:['😍','色'],3:['😳','发呆'],4:['😎','得意'],5:['😢','流泪'],6:['😊','害羞'],7:['🤐','闭嘴'],
  8:['😴','睡'],9:['😭','大哭'],10:['😅','尴尬'],11:['😡','发怒'],12:['😜','调皮'],13:['😁','呲牙'],14:['🙂','微笑'],15:['😞','难过'],
  16:['😎','酷'],18:['😫','抓狂'],19:['🤮','吐'],20:['🤭','偷笑'],21:['🥰','可爱'],22:['🙄','白眼'],23:['😤','傲慢'],24:['😋','饥饿'],
  25:['😪','困'],26:['😱','惊恐'],27:['😓','流汗'],28:['😄','憨笑'],29:['😌','悠闲'],30:['💪','奋斗'],31:['🤬','咒骂'],32:['❓','疑问'],
  33:['🤫','嘘'],34:['😵','晕'],35:['😣','折磨'],36:['😔','衰'],37:['💀','骷髅'],38:['🔨','敲打'],39:['👋','再见'],41:['🫨','发抖'],
  42:['❤️','爱情'],43:['🤸','跳跳'],46:['🐷','猪头'],49:['🤗','拥抱'],53:['🎂','蛋糕'],54:['⚡','闪电'],55:['💣','炸弹'],56:['🗡️','刀'],
  59:['💩','便便'],60:['☕','咖啡'],61:['🍚','饭'],63:['🌹','玫瑰'],64:['🥀','凋谢'],66:['❤️','爱心'],67:['💔','心碎'],69:['🎁','礼物'],
  74:['☀️','太阳'],75:['🌙','月亮'],76:['👍','赞'],77:['👎','踩'],78:['🤝','握手'],79:['✌️','胜利'],85:['💋','飞吻'],89:['🍉','西瓜'],
  96:['😰','冷汗'],97:['😅','擦汗'],98:['🤨','抠鼻'],99:['👏','鼓掌'],100:['😳','糗大了'],101:['😏','坏笑'],102:['😤','左哼哼'],103:['😤','右哼哼'],
  104:['🥱','哈欠'],105:['😒','鄙视'],106:['🥺','委屈'],107:['😢','快哭了'],108:['😈','阴险'],109:['😘','亲亲'],110:['😨','吓'],111:['🥺','可怜'],
  112:['🔪','菜刀'],113:['🍺','啤酒'],114:['🏀','篮球'],116:['💋','示爱'],118:['🙏','抱拳'],119:['🤙','勾引'],120:['✊','拳头'],121:['👎','差劲'],
  122:['🤟','爱你'],123:['🙅','NO'],124:['👌','OK'],125:['💃','转圈'],129:['👋','挥手'],144:['🎉','喝彩'],146:['🤬','爆筋'],147:['🍭','棒棒糖'],
  171:['🍵','茶'],172:['👁️','眨眼睛'],173:['😭','泪奔'],174:['🤷','无奈'],175:['😍','卖萌'],176:['🤓','小纠结'],177:['🤯','喷血'],178:['😏','斜眼笑'],
  179:['🐶','doge'],180:['🤩','惊喜'],181:['😠','骚扰'],182:['😂','笑哭'],183:['😝','我最美'],185:['🐕','羊驼'],187:['👻','幽灵'],190:['🌼','菊花'],
  212:['🤔','托腮'],262:['🤕','脑阔疼'],263:['😮‍💨','沧桑'],264:['🤦','捂脸'],265:['👀','辣眼睛'],266:['😮','哦哟'],267:['🙂','头秃'],268:['❓','问号脸'],
  269:['😏','暗中观察'],270:['🤔','emm'],271:['🍉','吃瓜'],272:['😁','呵呵哒'],273:['🍋','我酸了'],274:['👀','太南了'],276:['😈','辣椒酱'],277:['🐶','汪汪'],
  278:['😅','汗'],279:['🤯','打脸'],280:['👏','击掌'],281:['😆','无眼笑'],282:['🫡','敬礼'],283:['🤣','狂笑'],284:['😐','面无表情'],285:['🐟','摸鱼'],
  286:['😈','魔鬼笑'],287:['🥹','哦'],289:['👀','睁眼'],293:['🐟','摸鱼'],294:['🤩','期待'],295:['🎉','拿到红包'],297:['🙏','拜谢'],298:['🧧','元宝'],
  299:['🐮','牛啊'],300:['胖','胖三斤'],305:['😘','右亲亲'],306:['💪','牛气冲天'],307:['🐱','喵喵'],311:['📞','打call'],312:['🎉','变形'],314:['🧐','仔细分析'],
  315:['💪','加油'],316:['🙂','我没事'],317:['🐶','菜汪'],318:['🙏','崇拜'],319:['🫶','比心'],320:['🎉','庆祝'],323:['😒','嫌弃'],324:['🍬','吃糖'],
  325:['😱','惊吓'],326:['😠','生气'],332:['🪧','举牌'],333:['🎆','烟花'],334:['🐯','虎虎生威'],336:['⚡','豹富'],337:['🌺','花朵脸'],338:['😌','我想开了'],
  339:['😋','舔屏'],341:['👋','打招呼'],342:['🥲','酸Q'],343:['🙂','我方了'],344:['🤡','大怨种'],345:['🧧','红包多多'],346:['👍','你真棒棒'],347:['🐰','大展宏兔'],
  350:['🥰','贴贴'],351:['🔨','敲敲'],352:['🤝','一起加油'],353:['🙏','祈祷'],354:['😳','尊嘟假嘟'],355:['✌️','耶'],356:['🔥','666'],424:['🔥','续火'],
};

function faceInfo(id, rawText) {
  const rec = QQ_FACES[Number(id)];
  const cleanText = String(rawText || '').replace(/^\/+/, '').replace(/^\[|\]$/g, '').trim();
  if (rec) return { emoji: rec[0], label: cleanText || rec[1] };
  return { emoji: '🙂', label: cleanText || (id ? `#${id}` : '表情') };
}

function reactionInfo(r) {
  const idStr = String((r && r.id) || '').trim();
  const num = parseInt(idStr, 10);
  // Unicode code point (e.g. 128077 -> 👍, 10084 -> ❤️) when type == 2 or num > 1000
  if (!isNaN(num) && (Number(r.type) === 2 || num > 1000)) {
    try { return { emoji: String.fromCodePoint(num), title: 'Emoji ' + idStr }; } catch (e) {}
  }
  if (!isNaN(num) && QQ_FACES[num]) {
    return { emoji: QQ_FACES[num][0], title: QQ_FACES[num][1] };
  }
  return { emoji: idStr.length <= 4 ? idStr : '✨', title: '表情 #' + idStr };
}

function resolveReplyTarget(s, msg) {
  const candidates = [
    s && s.replyMsgId,
    s && s.targetId,
  ].filter((x) => x && String(x) !== '0');
  for (const id of candidates) {
    if (state.msgById[String(id)]) return state.msgById[String(id)];
  }
  const seq = (s && s.seq) || (msg && msg.replySeq) || 0;
  if (seq && state.msgBySeq[String(seq)]) return state.msgBySeq[String(seq)];
  return null;
}

function replyBoxHtml(s, msg) {
  const orig = resolveReplyTarget(s, msg);
  const seq = (s && s.seq) || (msg && msg.replySeq) || 0;
  const targetId = (orig && orig.id) || (s && (s.replyMsgId || s.targetId)) || '';
  const senderName = (s && s.senderName) || (orig ? senderInfo(orig).name : '') || '';
  let preview = (s && s.summary) || '';
  let thumb = '';
  if (orig) {
    if (!preview) preview = msgPlainText(orig) || '空白消息';
    for (const os of orig.segments || []) {
      if (os.k === 'image' && os.status === 'ok' && os.file) { thumb = os.file; break; }
      if (os.k === 'video' && os.thumb) { thumb = os.thumb; break; }
    }
  }
  if (!preview) preview = seq ? `原消息 #${seq}` : '引用消息';
  const ts = (s && s.ts) || (orig && orig.ts) || 0;
  return `<button class="reply-quote reply-box" data-reply-seq="${escAttr(seq)}" data-reply-target="${escAttr(targetId)}">
    <span class="rq-body">
      <span class="rq-head">${esc(senderName || '回复消息')}${ts ? `<span class="rq-ts">${esc(fmtShortDate(ts))}</span>` : ''}</span>
      <span class="rq-text">${esc(preview)}</span>
    </span>
    ${thumb ? `<img class="rq-thumb" loading="lazy" src="${escAttr(mediaUrl(thumb))}" alt="">` : ''}
  </button>`;
}

/* ---------------- chat render ---------------- */
function highlightEsc(text) {
  const escaped = esc(text);
  if (!state.searchQuery || state.view !== 'chat') return escaped;
  const qEsc = esc(state.searchQuery).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  try { return escaped.replace(new RegExp(qEsc, 'gi'), (m) => `<mark class="hl">${m}</mark>`); }
  catch (e) { return escaped; }
}
function linkify(text) {
  return highlightEsc(text).replace(/(https?:\/\/[^\s<]+)/g, (u) => `<a class="ext-link" href="${u}">${u}</a>`).replace(/\n/g, '<br>');
}

function faceInlineHtml(s, solo) {
  const f = faceInfo(s.id, s.text);
  return `<span class="qq-face ${solo ? 'solo' : ''}" title="${escAttr('[' + f.label + ']')}">${f.emoji}<span class="qq-face-name">${esc(f.label)}</span></span>`;
}

function segHtml(s, msg) {
  switch (s.k) {
    case 'text': return `<div class="seg text">${linkify(s.text || '')}</div>`;
    case 'image': {
      if (s.status === 'deleted') return `<div class="img-missing">${s.permanent ? '已永久删除（不再同步）' : '已删除（下次同步可能恢复）'}</div>`;
      if (s.status === 'ok' && s.file) {
        const cls = s.isEmoji ? 'seg-img emoji-img' : 'seg-img';
        return `<span class="seg-img-wrap ${s.isEmoji ? 'emoji-wrap' : ''}" data-img="${escAttr(s.md5 || '')}" data-file="${escAttr(s.file)}" data-q="${escAttr(s.quality || '')}" data-ts="${msg && msg.ts || 0}">
          <img class="${cls}" loading="lazy" src="${escAttr(mediaUrl(s.file))}" alt="${s.isEmoji ? '表情' : '图片'}" onerror="this.parentElement.classList.add('broken');this.remove()">
          ${!s.isEmoji && ['raw', 'img', 'thumb'].includes(s.quality) ? `<span class="q">${esc(s.quality)}</span>` : ''}</span>`;
      }
      return `<div class="img-missing">${s.isEmoji ? '收藏表情未缓存' : '图片未缓存'}<small>先在 QQ 里点开加载一次再同步；也可能已过期</small></div>`;
    }
    case 'sticker': {
      if (s.status === 'ok' && s.file) {
        return `<span class="seg-img-wrap emoji-wrap" data-img="${escAttr(s.md5 || '')}" data-file="${escAttr(s.file)}" data-q="img" data-ts="${msg && msg.ts || 0}">
          <img class="seg-img emoji-img" loading="lazy" src="${escAttr(mediaUrl(s.file))}" alt="${escAttr(s.text || '表情包')}" onerror="this.parentElement.classList.add('broken');this.remove()"></span>`;
      }
      return `<div class="placeholder-card">表情包${s.text ? ' · ' + esc(s.text) : ''}</div>`;
    }
    case 'forward': {
      const preview = (s.preview || []).slice(0, 4).map((t) => `<div>${highlightEsc(t)}</div>`).join('') || `<div>${esc(s.summary || '查看聊天记录')}</div>`;
      return `<button class="fwd-card" data-fwd="${escAttr(s.resid || '')}" data-ts="${msg && msg.ts || 0}">
        <div class="fwd-title">${highlightEsc(s.title || '[聊天记录]')}</div>
        <div class="fwd-preview">${preview}</div>
        <div class="fwd-summary"><span>${esc(s.summary || (s.items && s.items.length ? `查看 ${s.items.length} 条转发消息` : '聊天记录'))}${s.inferred && s.inferred.length ? `<span class="inferred-tag">推断${s.inferred.length}张</span>` : ''}</span><span>›</span></div></button>`;
    }
    case 'reply':
      return replyBoxHtml(s, msg);
    case 'video': {
      if (s.file && s.status === 'ok') {
        const extBtn = (window.QQVaultBridge && window.QQVaultBridge.openExternalVideo)
          ? `<button class="vid-ext-chip" data-ext-video="${escAttr(s.file)}">外部播放器打开 ↗</button>` : '';
        return `<div class="seg"><video class="seg-img" controls preload="metadata" poster="${s.thumb ? escAttr(mediaUrl(s.thumb)) : ''}" src="${escAttr(mediaUrl(s.file))}"></video>${extBtn}</div>`;
      }
      if (s.thumb && s.status === 'thumb') return `<div class="seg"><div class="video-ph"><img src="${escAttr(mediaUrl(s.thumb))}" alt="视频封面" loading="lazy"><span class="play-badge">▶</span><span class="vnote">视频未缓存${s.duration ? ' · ' + fmtDuration(s.duration) : ''} · 在 QQ 里播放后再同步</span></div></div>`;
      return `<div class="placeholder-card">视频${s.duration ? ` · ${fmtDuration(s.duration)}` : ''}${s.name ? ` · ${esc(s.name)}` : ''}（QQ 本地未缓存）</div>`;
    }
    case 'file': return `<div class="placeholder-card">文件 · ${esc(s.name || '未命名')}${s.size ? ` · ${fmtBytes(s.size)}` : ''}（已预留）</div>`;
    case 'face': return `<div class="seg text">${faceInlineHtml(s, true)}</div>`;
    case 'system': return `<div class="placeholder-card">${highlightEsc(s.text || '系统消息')}</div>`;
    case 'voice': return `<div class="placeholder-card">语音消息（已预留）</div>`;
    case 'redpacket': return `<div class="placeholder-card">红包/钱包消息（已预留）</div>`;
    default: return `<div class="placeholder-card">其他消息类型${s.rawType != null ? ' #' + esc(s.rawType) : ''}（已预留）</div>`;
  }
}

function segsHtml(segs, msg) {
  const arr = segs || [];
  let out = '';
  let i = 0;
  // If msg has replySeq but no explicit reply segment, prepend a resolved reply quote box
  if (msg && msg.replySeq && !arr.some((x) => x.k === 'reply')) {
    out += replyBoxHtml({ seq: msg.replySeq }, msg);
  }
  while (i < arr.length) {
    if (arr[i].k === 'text' || arr[i].k === 'face') {
      let run = '';
      const start = i;
      while (i < arr.length && (arr[i].k === 'text' || arr[i].k === 'face')) {
        if (arr[i].k === 'text') run += linkify(arr[i].text || '');
        else run += faceInlineHtml(arr[i], arr.length === 1);
        i++;
      }
      out += `<div class="seg text">${run}</div>`;
      continue;
    }
    out += segHtml(arr[i], msg);
    i++;
  }
  return out;
}
function roleTag(role) {
  return role === 'owner' ? '<span class="role-tag owner">群主</span>' : role === 'admin' ? '<span class="role-tag admin">管理员</span>' : '';
}

function isMediaOnlySegs(segs) {
  if (!segs || segs.length !== 1) return false;
  const s = segs[0];
  return (s.k === 'image' && s.status === 'ok' && !!s.file) || (s.k === 'video' && (s.status === 'ok' || s.status === 'thumb'));
}

function reactionsHtml(reactions) {
  if (!Array.isArray(reactions) || !reactions.length) return '';
  return `<div class="reaction-bar">${reactions.map((r) => {
    const info = reactionInfo(r);
    return `<span class="rx-pill ${r.self ? 'me' : ''}" title="${escAttr(info.title)}"><span class="rx-ico">${info.emoji}</span><span class="rx-cnt">${esc(r.count || 1)}</span></span>`;
  }).join('')}</div>`;
}

function messageHtml(msg, grpCls) {
  const segs = msg.segments || [];
  // Pure system / poke / gray-tip notice: render centered gray pill (no bubble/avatar)
  if (segs.length === 1 && segs[0].k === 'system' && !(msg.reactions && msg.reactions.length)) {
    const sub = segs[0].subtype || '';
    const ico = sub === 'poke' ? '👉 ' : sub === 'reaction' ? '✨ ' : sub === 'call' ? '📞 ' : '';
    let sysTxt = String(segs[0].text || '系统消息');
    // Belt-and-suspenders: resolve any leftover u_... UIDs from current group members/profile
    sysTxt = sysTxt.replace(/\bu_[A-Za-z0-9_-]{8,}\b/g, (u) => {
      const m = state.membersByUid && state.membersByUid[u];
      if (m) return m.card || m.name || u;
      if (state.profile && state.profile.uid === u) return state.profile.nickname || '你';
      return u;
    });
    return `<div class="msg-sys" data-mid="${escAttr(msg.id)}"><span class="sys-pill">${ico}${highlightEsc(sysTxt)}</span></div>`;
  }
  const si = senderInfo(msg);
  const isMe = !!msg.self;
  const body = segs.length ? segsHtml(segs, msg) : `<div class="placeholder-card">${msg.recalled ? '消息已撤回/已删除' : '空白消息'}</div>`;
  const mediaOnly = isMediaOnlySegs(segs);
  const colorIdx = hashColorIdx(si.uin || si.name);
  const hasReplyBox = segs.some((s) => s.k === 'reply') || !!msg.replySeq;
  const replyMeta = (msg.replySeq && !hasReplyBox) ? `<button class="msg-reply-link" data-reply-seq="${escAttr(msg.replySeq)}">回复 #${esc(msg.replySeq)}</button>` : '';
  const recalledMeta = msg.recalled ? '<span class="msg-recalled">已撤回</span>' : '';
  const inlineMeta = `<span class="msg-inline-meta"><span class="msg-time">${esc(fmtTime(msg.ts))}</span>${isMe ? '<span class="msg-status">✓✓</span>' : ''}</span>`;
  const rxHtml = reactionsHtml(msg.reactions);
  return `<div class="msg ${isMe ? 'me' : ''} ${grpCls}" data-mid="${escAttr(msg.id)}" data-color="${colorIdx}">
    <div class="msg-avatar-wrap">${avatarHtml(si.avatar, si.name, 'md', '', frameSrc(si))}</div>
    <div class="msg-main">
      ${isMe ? '' : `<div class="msg-name"><span class="sender-label">${esc(si.name)}</span>${roleTag(si.role)}</div>`}
      <div class="bubble ${mediaOnly ? 'media-only' : ''}">${body}${inlineMeta}</div>
      ${rxHtml}
      <div class="msg-tag"><span class="msg-out-time">${esc(fmtTime(msg.ts))}</span>${recalledMeta}${replyMeta}</div>
    </div></div>`;
}

function isSystemMsg(m) {
  const segs = (m && m.segments) || [];
  return segs.length === 1 && segs[0].k === 'system' && !(m.reactions && m.reactions.length);
}
function sameSender(a, b) {
  if (!a || !b) return false;
  if (isSystemMsg(a) || isSystemMsg(b)) return false;
  if (!!a.self !== !!b.self) return false;
  const sa = a.sender || {}, sb = b.sender || {};
  if (sa.uin && sb.uin) return String(sa.uin) === String(sb.uin);
  if (sa.uid && sb.uid) return sa.uid === sb.uid;
  return (sa.name || '') === (sb.name || '');
}

function renderChat(keepScroll) {
  const view = $('#view');
  const allMsgs = filteredChatMessages();
  if (!allMsgs.length) {
    view.innerHTML = `<div class="empty">${state.chatSenderFilter ? '该成员在这个群里没有发言记录' : '这个群还没有消息'}</div>`;
    return;
  }
  const start = Math.max(0, allMsgs.length - state.chatLimit);
  const msgs = allMsgs.slice(start);
  let html = '<div class="chat">';
  if (start > 0) {
    html += `<div class="load-more-wrap">
      <button class="load-more-btn" id="load-more-chunk">加载更早消息（还有 ${start} 条）</button>
      <button class="load-more-btn" id="load-more-all">全部加载</button>
    </div>`;
  }
  let lastDate = '';
  for (let i = 0; i < msgs.length; i++) {
    const msg = msgs[i];
    const prev = i > 0 ? msgs[i - 1] : null;
    const next = i + 1 < msgs.length ? msgs[i + 1] : null;
    const d = fmtDate(msg.ts);
    const newDay = d !== lastDate;
    if (newDay) { lastDate = d; html += `<div class="date-sep"><span>${esc(d)}</span></div>`; }
    const contPrev = !newDay && prev && sameSender(prev, msg) && Math.abs((msg.ts || 0) - (prev.ts || 0)) <= 180;
    const contNext = next && fmtDate(next.ts) === d && sameSender(msg, next) && Math.abs((next.ts || 0) - (msg.ts || 0)) <= 180;
    let grpCls = '';
    if (contPrev && contNext) grpCls = 'grouped group-mid';
    else if (contPrev) grpCls = 'grouped group-end';
    else if (contNext) grpCls = 'group-start';
    else grpCls = 'group-single';
    html += messageHtml(msg, grpCls);
  }
  html += '</div>';
  view.innerHTML = html;
  const lm = $('#load-more-chunk', view);
  if (lm) lm.addEventListener('click', () => {
    const oldH = view.scrollHeight;
    state.chatLimit = Math.min(allMsgs.length, state.chatLimit + 250);
    renderChat(true);
    view.scrollTop += (view.scrollHeight - oldH);
  });
  const lma = $('#load-more-all', view);
  if (lma) lma.addEventListener('click', () => {
    const oldH = view.scrollHeight;
    state.chatLimit = allMsgs.length;
    renderChat(true);
    view.scrollTop += (view.scrollHeight - oldH);
  });
  bindChatEvents(view);
  requestAnimationFrame(updateJumpBtn);
  if (!keepScroll && (!state._scrolledGid || state._scrolledGid !== state.gid)) {
    state._scrolledGid = state.gid;
    state._stickBottom = true;
    requestAnimationFrame(() => { view.scrollTop = view.scrollHeight; updateJumpBtn(); });
  }
}

function bindChatEvents(root) {
  $$('.seg-img-wrap', root).forEach((el) => {
    attachLongPress(el, () => openMediaMenu({ md5: el.dataset.img, file: el.dataset.file, quality: el.dataset.q || '', msgId: el.closest('.msg') ? el.closest('.msg').dataset.mid : '' }));
    el.addEventListener('click', (e) => {
      e.stopPropagation();
      if (lpSuppressed()) return;
      const file = el.dataset.file;
      const list = state.images.map((i) => ({ file: i.file, caption: i.caption, md5: i.md5, msgId: i.msgId, quality: i.quality }));
      let idx = list.findIndex((x) => x.file === file);
      if (idx < 0) { list.push({ file, caption: '', md5: el.dataset.img, quality: el.dataset.q || '', msgId: el.closest('.msg') ? el.closest('.msg').dataset.mid : '' }); idx = list.length - 1; }
      openLightbox(list, idx);
    });
  });
  $$('.fwd-card', root).forEach((el) => el.addEventListener('click', (e) => {
    e.stopPropagation();
    const fwd = el.closest('.msg');
    const msgId = fwd && fwd.dataset.mid;
    const msg = (state.group.messages || []).find((m) => String(m.id) === String(msgId));
    let seg = null;
    if (msg) for (const s of msg.segments || []) if (s.k === 'forward') { seg = s; break; }
    if (seg) openForward(seg, msg);
  }));
  $$('[data-reply-seq]', root).forEach((el) => el.addEventListener('click', (e) => {
    e.stopPropagation();
    jumpToReply(el.dataset.replySeq, el.dataset.replyTarget);
  }));
  $$('.msg .bubble', root).forEach((bub) => {
    if (bub.classList.contains('media-only')) return;
    const mid = bub.closest('.msg') ? bub.closest('.msg').dataset.mid : '';
    attachLongPress(bub, () => {
      const msg = (state.group.messages || []).find((m) => String(m.id) === String(mid));
      if (msg) openMessageMenu(msg);
    });
  });
}

/* ---------------- forward sheet ---------------- */
function openForward(seg, msg) {
  const items = seg.items || [];
  const topMsgId = msg && msg.id ? msg.id : '';
  const inferred = seg.inferred || [];
  const images = [];
  const walkImgs = (segs) => { for (const s of segs || []) { if (s.k === 'image' && s.file && s.status === 'ok') images.push({ file: s.file, caption: '', md5: s.md5, quality: s.quality || '', msgId: topMsgId }); if (s.k === 'forward') for (const it of s.items || []) walkImgs(it.segments); } };
  walkImgs([seg]);
  for (const inf of inferred) if (inf.file && inf.status === 'ok' && !images.some((x) => x.file === inf.file)) images.push({ file: inf.file, caption: inf.caption || '嵌套转发推断', md5: inf.md5, quality: 'inferred', msgId: topMsgId, inferred: true });
  const resolvedNote = seg.resolvedBy === 'resid' ? ' · 本地 resid 精确还原' : seg.resolvedBy === 'preview' ? ' · 本地历史转发唯一匹配' : seg.resolvedBy === 'inline' ? ' · 本地内嵌嵌套还原' : '';
  let html = `<div class="fwd-sheet">
    <div class="fwd-head"><div class="title">${esc(seg.title || '聊天记录')}</div><div class="sub">${esc(seg.source || '')}${seg.summary ? ' · ' + esc(seg.summary) : ''}${resolvedNote}</div></div>`;
  if (!items.length) {
    html += `<div class="fwd-preview" style="padding:0 6px">${(seg.preview || []).map((t) => `<div style="white-space:normal;padding:3px 0">${esc(t)}</div>`).join('') || '<div class="hint">这条转发在本地没有可还原的明细（旧版转发或未缓存）。</div>'}`;
    if (inferred.length) {
      html += `<div class="hint" style="white-space:normal;margin-top:8px;background:#ffd84d;color:#000;padding:7px 9px;border-radius:8px">以下 ${inferred.length} 张图片按 QQ 缓存时间推断为这条嵌套转发的内容，可能有误。</div><div class="gal-grid" style="margin-top:8px">`;
      inferred.forEach((inf) => {
        if (inf.status !== 'ok' || !inf.file) { html += `<div class="gal-cell" style="display:flex;align-items:center;justify-content:center;font-size:11px;color:var(--muted)">已删除</div>`; return; }
        html += `<button class="gal-cell nested-inf-cell" data-file="${escAttr(inf.file)}" data-md5="${escAttr(inf.md5 || '')}"><span class="inferred-tag cell-tag">推断</span><img loading="lazy" src="${escAttr(mediaUrl(inf.file))}" alt=""><span class="date-tag">${esc(fmtDate(inf.ts || 0).slice(5))}</span></button>`;
      });
      html += `</div>`;
    } /* 旧版按缓存时间推断提示已停用
    else if ((seg.preview || []).some((t) => String(t).includes('[图片]'))) {
      html += state.settings.inferNestedImages
        ? `<div class="hint" style="white-space:normal;margin-top:8px">已开启“补嵌套聊天记录图”（时间范围 ${inferRangeLabel(state.settings.inferNestedRangeHours || 0)}），但没有匹配到 QQ 缓存图片。</div>`
        : `<div class="hint" style="white-space:normal;margin-top:8px">未开启“补嵌套聊天记录图”，可在设置里开启（按时间匹配缓存图，可能错读）。</div>`;
    }
    */
    html += `<div class="hint" style="white-space:normal;margin-top:8px">QQ 本地数据库里这条转发只有摘要，没有子消息明细（需要联网才能拉取）。</div></div>`;
  } else {
    let lastDate = '';
    for (const it of items) {
      const m = state.members[String(it.sender && it.sender.uin)] || state.membersByUid[it.sender && it.sender.uid] || {};
      const name = m.card || m.name || (it.sender && it.sender.name) || (it.sender && it.sender.uin ? String(it.sender.uin) : '未知');
      const avatar = m.avatar || (it.sender && it.sender.uin ? `avatars/${it.sender.uin}.jpg` : '');
      const d = fmtDate(it.ts);
      if (d !== lastDate && it.ts) { lastDate = d; html += `<div class="date-sep"><span>${esc(d)}</span></div>`; }
      const body = segsHtml(it.segments || [], { ts: it.ts }) || `<div class="placeholder-card">空白消息</div>`;
      const fsrc = frameSrc({ uin: it.sender && it.sender.uin, frame: (m && m.frame) || (it.sender && it.sender.frame) });
      html += `<div class="fwd-item">
        ${avatarHtml(avatar, name, 'sm', '', fsrc)}
        <div class="msg-main"><div class="msg-name"><span class="sender-label">${esc(name)}</span> <span class="msg-out-time">${esc(fmtTime(it.ts))}</span></div>
        <div class="bubble">${body}</div></div></div>`;
    }
  }
  html += '</div>';
  openSheet('聊天记录', html, 'fwd-sheet');
  const body = $('#sheet-body');
  $$('.seg-img-wrap', body).forEach((el) => {
    attachLongPress(el, () => openMediaMenu({ md5: el.dataset.img, file: el.dataset.file, quality: el.dataset.q || '', msgId: topMsgId }));
    el.addEventListener('click', () => {
      if (lpSuppressed()) return;
      const file = el.dataset.file;
      let idx = images.findIndex((x) => x.file === file);
      if (idx < 0) { images.push({ file, caption: '', md5: el.dataset.img, quality: el.dataset.q || '', msgId: topMsgId }); idx = images.length - 1; }
      openLightbox(images, idx);
    });
  });
  $$('.nested-inf-cell', body).forEach((cell) => {
    attachLongPress(cell, () => openMediaMenu({ md5: cell.dataset.md5, file: cell.dataset.file, quality: 'inferred', msgId: topMsgId }));
    cell.addEventListener('click', () => {
      if (lpSuppressed()) return;
      const file = cell.dataset.file;
      let idx = images.findIndex((x) => x.file === file);
      if (idx < 0) { images.push({ file, caption: '嵌套转发推断', md5: cell.dataset.md5, quality: 'inferred', msgId: topMsgId, inferred: true }); idx = images.length - 1; }
      openLightbox(images, idx);
    });
  });
  $$('.fwd-card', body).forEach((el) => el.addEventListener('click', () => {
    let found = null;
    const itemEl = el.closest('.fwd-item');
    const itemEls = $$('.fwd-item', body);
    const ii = itemEl ? itemEls.indexOf(itemEl) : -1;
    const it = ii >= 0 ? items[ii] : null;
    if (it) {
      const cards = $$('.fwd-card', itemEl);
      const ci = cards.indexOf(el);
      const fwds = (it.segments || []).filter((s) => s.k === 'forward');
      found = fwds[ci] || null;
    }
    if (!found) {
      const resid = el.dataset.fwd;
      const findSeg = (segs) => { for (const s of segs || []) { if (s.k === 'forward' && resid && (s.resid || '') === resid) { found = s; return; } if (s.k === 'forward') for (const q of s.items || []) findSeg(q.segments); } };
      for (const q of items) findSeg(q.segments);
    }
    if (found) openForward(found, msg);
    else toast('嵌套转发暂无可还原明细');
  }));
}

/* ---------------- favorites (persisted in vault settings + localStorage) ---------------- */
function favKey(img) { return `${state.active}:${state.gid}:${img.md5 || img.file}`; }
function favSet() {
  const fromSt = Array.isArray(state.settings.favorites) ? state.settings.favorites : [];
  const fromLs = LS.get('favs', []);
  return new Set([...fromSt, ...fromLs]);
}
function isFav(img) { return favSet().has(favKey(img)); }
function toggleFav() {
  const img = state.lbList[state.lbIdx]; if (!img) return;
  const set = favSet(); const k = favKey(img);
  if (set.has(k)) set.delete(k); else set.add(k);
  const arr = Array.from(set);
  LS.set('favs', arr);
  saveSettings({ favorites: arr });
  updateLbFav();
  if (state.view === 'gallery') renderGallery();
}
function updateLbFav() {
  const img = state.lbList[state.lbIdx]; const b = $('#lb-fav');
  if (b) b.textContent = img && isFav(img) ? '★ 已收藏' : '☆ 收藏';
}

/* ---------------- gallery (images + videos + sort + density + search) ---------------- */
function groupTiles(list) {
  const map = new Map();
  list.forEach((item, i) => {
    const key = item.fwdKey ? item.fwdKey : (`single:${item.kind}:${i}`);
    if (!map.has(key)) map.set(key, []);
    map.get(key).push(item);
  });
  return Array.from(map.entries()).map(([key, items]) => {
    const cover = items.find((x) => x.kind === 'image') || items[0];
    const videoCount = items.filter((x) => x.kind === 'video').length;
    return {
      key,
      imgs: items,
      cover,
      fwd: !!items[0].fwdKey,
      kind: items.length === 1 ? items[0].kind : (videoCount === items.length ? 'video' : 'mixed'),
      videoCount,
      hasVideo: videoCount > 0,
    };
  });
}

function openVideoSheet(vid, backTile) {
  let html = '';
  const canExt = !!(vid.status === 'ok' && vid.file && window.QQVaultBridge && window.QQVaultBridge.openExternalVideo);
  if (vid.status === 'ok' && vid.file) {
    html = `<div style="text-align:center"><video id="sheet-vid" controls autoplay playsinline style="width:100%;max-height:64vh;border-radius:12px;background:#000" poster="${vid.thumb ? escAttr(mediaUrl(vid.thumb)) : ''}" src="${escAttr(mediaUrl(vid.file))}"></video></div>`;
  } else {
    html = `<div style="text-align:center">${vid.thumb ? `<img src="${escAttr(mediaUrl(vid.thumb))}" style="max-height:55vh;border-radius:12px">` : ''}<div class="hint" style="margin-top:10px">仅归档了视频封面。请先在 QQ 里点开播放完整视频后再同步。</div></div>`;
  }
  html += `<div class="hint" style="margin:10px 0">${esc(vid.sender)} · ${esc(fmtDateTime(vid.ts))}${vid.duration ? ' · ' + fmtDuration(vid.duration) : ''}</div>
    ${canExt ? '<button class="menu-btn" id="vid-ext">用外部播放器观看（兼容 HEVC）</button>' : ''}
    ${vid.msgId ? '<button class="menu-btn primary" id="vid-locate">定位到聊天消息</button>' : ''}
    ${backTile ? '<button class="menu-btn" id="vid-back-stack">返回合并转发</button>' : ''}`;
  openSheet('视频预览', html);
  const body = $('#sheet-body');
  const vEl = $('#sheet-vid', body);
  if (vEl && canExt) {
    vEl.addEventListener('loadedmetadata', () => {
      if (vEl.videoWidth === 0) toast('该视频可能为 H.265/HEVC 编码，内置播放无画面，请点「用外部播放器观看」', 3600);
    });
    vEl.addEventListener('error', () => toast('内置播放失败，请点「用外部播放器观看」', 3000));
  }
  const eb = $('#vid-ext', body);
  if (eb) eb.addEventListener('click', () => {
    if (vEl) try { vEl.pause(); } catch (e) {}
    window.QQVaultBridge.openExternalVideo(state.active, vid.file);
  });
  const b = $('#vid-locate', body);
  if (b) b.addEventListener('click', () => locateMessage(vid.msgId));
  const bs = $('#vid-back-stack', body);
  if (bs && backTile) bs.addEventListener('click', () => openStackPopup(backTile));
}

function renderGallery() {
  const view = $('#view');
  const cats = {};
  for (const item of state.mediaItems) { cats[item.sender] = (cats[item.sender] || 0) + 1; }
  const favs = favSet();
  const sq = state.searchOpen ? (state.searchQuery || '').toLowerCase() : '';
  let flat = state.mediaItems.filter((i) => {
    if (state.galleryKind === 'image' && i.kind !== 'image') return false;
    if (state.galleryKind === 'video' && i.kind !== 'video') return false;
    if (state.galleryKind === 'fwd' && !i.fwdKey) return false;
    if (state.gallerySender !== 'all' && i.sender !== state.gallerySender) return false;
    if (state.galleryFavOnly && !favs.has(favKey(i))) return false;
    if (sq && !String(i.sender || '').toLowerCase().includes(sq) && !String(i.fwdTitle || '').toLowerCase().includes(sq) && !String(i.name || '').toLowerCase().includes(sq)) return false;
    return true;
  });
  if (state.gallerySort === 'desc') flat = flat.slice().reverse();
  const tiles = groupTiles(flat);
  const kindChips = [
    `<button class="chip ${state.galleryKind === 'all' && !state.galleryFavOnly && state.gallerySender === 'all' ? 'active' : ''}" data-kind="all">全部 ${state.mediaItems.length}</button>`,
    `<button class="chip ${state.galleryKind === 'image' ? 'active' : ''}" data-kind="image">图片 ${state.images.length}</button>`,
    state.videos.length ? `<button class="chip ${state.galleryKind === 'video' ? 'active' : ''}" data-kind="video">视频 ${state.videos.length}</button>` : '',
    `<button class="chip ${state.galleryKind === 'fwd' ? 'active' : ''}" data-kind="fwd">转发堆叠</button>`,
    `<button class="chip ${state.galleryFavOnly ? 'active' : ''}" data-favonly="1">★ 收藏</button>`,
  ].filter(Boolean);
  const senderChips = Object.keys(cats).sort((a, b) => cats[b] - cats[a]).slice(0, 12).map((s) =>
    `<button class="chip ${state.gallerySender === s ? 'active' : ''}" data-sender="${escAttr(s)}">${esc(s || '其他')} ${cats[s]}</button>`
  );
  let html = `<div class="gallery">
    <div class="gal-toolbar">
      <span class="gal-title">共 ${tiles.length} 格 · ${flat.length} 项</span>
      <div class="gal-tools">
        <button class="gal-tool-btn" id="gal-sort-btn">${state.gallerySort === 'desc' ? '↓ 最新优先' : '↑ 最早优先'}</button>
        <button class="gal-tool-btn" id="gal-cols-btn">${state.galleryCols === 4 ? '4列' : '3列'}</button>
      </div>
    </div>
    <div class="gal-head">${kindChips.concat(senderChips).join('')}</div>`;
  if (!tiles.length) {
    html += `<div class="empty">当前筛选下没有可显示的媒体</div></div>`;
  } else {
    html += `<div class="gal-grid ${state.galleryCols === 4 ? 'cols-4' : ''}">`;
    tiles.forEach((t, i) => {
      const item = t.cover || t.imgs[0]; const count = t.imgs.length;
      const warn = t.imgs.some((x) => x.stackWarn);
      const topTag = warn ? '<span class="nested-warn">含嵌套转发</span>' : (t.fwd ? '<span class="fwd-stack-tag">转发</span>' : '');
      const hasFav = t.imgs.some((x) => favs.has(favKey(x)));
      if (item.kind === 'video') {
        const poster = item.thumb ? mediaUrl(item.thumb) : '';
        const rightBadge = count > 1
          ? `<span class="stack-badge">▶ ${count}</span>`
          : `<span class="vid-badge">${item.status === 'ok' ? (item.duration ? fmtDuration(item.duration) : 'MP4') : '封面'}</span>`;
        html += `<button class="gal-cell" data-idx="${i}" data-md5="${escAttr(item.md5 || '')}" data-msg="${escAttr(item.msgId || '')}">
          ${topTag}
          ${poster ? `<img loading="lazy" src="${escAttr(poster)}" alt="">` : '<span class="missing-txt">视频</span>'}
          <span class="vid-center">▶</span>
          ${hasFav ? '<span class="fav-mark">★</span>' : ''}
          <span class="date-tag">${esc(fmtDate(item.ts).slice(5))}</span>
          ${rightBadge}
        </button>`;
        return;
      }
      const stackLabel = t.hasVideo ? `${count} · ▶` : String(count);
      html += `<button class="gal-cell" data-idx="${i}" data-md5="${escAttr(item.md5 || '')}" data-file="${escAttr(item.file || '')}" data-msg="${escAttr(item.msgId || '')}">
        ${topTag}
        <img loading="lazy" src="${escAttr(mediaUrl(item.file))}" alt="" onerror="this.remove();this.parentElement.insertAdjacentHTML('beforeend','<span class=&quot;missing-txt&quot;>加载失败</span>')">
        ${hasFav ? '<span class="fav-mark">★</span>' : ''}
        <span class="date-tag">${esc(fmtDate(item.ts).slice(5))}</span>
        ${count > 1 ? `<span class="stack-badge">${stackLabel}</span>` : ''}
      </button>`;
    });
    html += '</div></div>';
  }
  view.innerHTML = html;
  $('#gal-sort-btn', view).addEventListener('click', () => {
    state.gallerySort = state.gallerySort === 'desc' ? 'asc' : 'desc';
    LS.set('gallerySort', state.gallerySort);
    renderGallery();
  });
  $('#gal-cols-btn', view).addEventListener('click', () => {
    state.galleryCols = state.galleryCols === 3 ? 4 : 3;
    LS.set('galleryCols', state.galleryCols);
    renderGallery();
  });
  $$('.chip', view).forEach((c) => c.addEventListener('click', () => {
    if (c.dataset.kind != null) {
      state.galleryKind = c.dataset.kind;
      if (c.dataset.kind === 'all') { state.gallerySender = 'all'; state.galleryFavOnly = false; }
    } else if (c.dataset.sender != null) {
      state.gallerySender = state.gallerySender === c.dataset.sender ? 'all' : c.dataset.sender;
      state.galleryFavOnly = false;
    } else if (c.dataset.favonly) {
      state.galleryFavOnly = !state.galleryFavOnly;
    }
    renderGallery();
  }));
  const flatImgs = flat.filter((x) => x.kind === 'image').map((x) => ({ file: x.file, md5: x.md5, msgId: x.msgId, quality: x.quality, caption: x.caption }));
  $$('.gal-cell', view).forEach((cell) => {
    const i = parseInt(cell.dataset.idx, 10); const tile = tiles[i];
    if (!tile) return;
    if (tile.imgs.length === 1 && tile.imgs[0].kind === 'video') {
      cell.addEventListener('click', () => openVideoSheet(tile.imgs[0]));
      return;
    }
    const lead = tile.cover || tile.imgs[0];
    if (lead && lead.kind === 'image') {
      attachLongPress(cell, () => openMediaMenu({ md5: lead.md5, file: lead.file, quality: lead.quality, msgId: lead.msgId }));
    }
    cell.addEventListener('click', () => {
      if (lpSuppressed()) return;
      if (tile.imgs.length > 1) { openStackPopup(tile); return; }
      const idx = flatImgs.findIndex((x) => x.file === tile.imgs[0].file && x.msgId === tile.imgs[0].msgId);
      openLightbox(flatImgs, idx < 0 ? 0 : idx);
    });
  });
  requestAnimationFrame(updateJumpBtn);
}

function openStackPopup(tile) {
  const imgs = tile.imgs;
  const inferredCount = imgs.filter((x) => x.inferred).length;
  const vidCount = imgs.filter((x) => x.kind === 'video').length;
  const imgCount = imgs.length - vidCount;
  const warn = imgs.some((x) => x.stackWarn);
  const unit = vidCount === imgs.length ? `${imgs.length} 个视频` : (vidCount > 0 ? `${imgs.length} 项（${imgCount} 图 · ${vidCount} 视频）` : `${imgs.length} 张`);
  const title = (imgs[0].fwdTitle || '聊天记录') + ` · ${unit}`;
  let html = '';
  if (warn) html += `<div class="hint" style="margin-bottom:8px;background:#ffd84d;color:#000;padding:7px 9px;border-radius:8px">含嵌套转发（可能有误）${inferredCount ? '：带“推断”标记的图片由 QQ 缓存时间推断' : ''}</div>`;
  else if (vidCount === imgs.length) html += `<div class="hint" style="margin-bottom:8px">同一条合并转发里的视频</div>`;
  else if (vidCount > 0) html += `<div class="hint" style="margin-bottom:8px">同一条合并转发里的图片与视频</div>`;
  else html += `<div class="hint" style="margin-bottom:8px">同一条合并转发里的图片</div>`;
  html += `<div class="gal-grid">`;
  imgs.forEach((it, i) => {
    if (it.kind === 'video') {
      const poster = it.thumb ? mediaUrl(it.thumb) : '';
      html += `<button class="gal-cell" data-idx="${i}" data-kind="video" data-md5="${escAttr(it.md5 || '')}" data-msg="${escAttr(it.msgId || '')}">
        ${poster ? `<img loading="lazy" src="${escAttr(poster)}" alt="">` : '<span class="missing-txt">视频</span>'}
        <span class="vid-center">▶</span>
        <span class="date-tag">${esc(fmtDate(it.ts).slice(5))}</span>
        <span class="vid-badge">${it.status === 'ok' ? (it.duration ? fmtDuration(it.duration) : 'MP4') : '封面'}</span>
      </button>`;
    } else {
      html += `<button class="gal-cell" data-idx="${i}" data-kind="image" data-md5="${escAttr(it.md5 || '')}" data-file="${escAttr(it.file || '')}" data-msg="${escAttr(it.msgId || '')}">${it.inferred ? '<span class="inferred-tag cell-tag">推断</span>' : ''}<img loading="lazy" src="${escAttr(mediaUrl(it.file))}" alt=""><span class="date-tag">${esc(fmtDate(it.ts).slice(5))}</span></button>`;
    }
  });
  html += '</div>';
  openSheet(title, html);
  const body = $('#sheet-body');
  const onlyImgs = imgs.filter((x) => x.kind === 'image').map((x) => ({ file: x.file, md5: x.md5, msgId: x.msgId, quality: x.quality, caption: x.caption }));
  const imgIndexMap = new Map();
  let ii = 0;
  imgs.forEach((x, idx) => { if (x.kind === 'image') imgIndexMap.set(idx, ii++); });
  $$('.gal-cell', body).forEach((cell) => {
    const i = parseInt(cell.dataset.idx, 10);
    const it = imgs[i];
    if (!it) return;
    if (it.kind === 'video') {
      cell.addEventListener('click', () => openVideoSheet(it, tile));
      return;
    }
    attachLongPress(cell, () => openMediaMenu({ md5: it.md5, file: it.file, quality: it.quality, msgId: it.msgId }));
    cell.addEventListener('click', () => {
      if (lpSuppressed()) return;
      const li = imgIndexMap.get(i);
      openLightbox(onlyImgs, li == null ? 0 : li);
    });
  });
}

/* ---------------- group members view ---------------- */
function renderMembers() {
  const view = $('#view');
  const g = state.group;
  if (!g) { view.innerHTML = `<div class="empty">没有可显示的群成员</div>`; return; }
  const msgs = g.messages || [];
  const msgCount = {}, imgCount = {};
  for (const m of msgs) {
    const k = String((m.sender && m.sender.uin) || (m.sender && m.sender.uid) || (m.sender && m.sender.name) || '');
    msgCount[k] = (msgCount[k] || 0) + 1;
    for (const s of m.segments || []) if (s.k === 'image' && s.status === 'ok') imgCount[k] = (imgCount[k] || 0) + 1;
  }
  const firstTs = msgs.length ? msgs[0].ts : 0;
  const lastTs = msgs.length ? msgs[msgs.length - 1].ts : 0;
  const q = (state.memberQuery || '').trim().toLowerCase();
  const roleRank = (r) => r === 'owner' ? 0 : r === 'admin' ? 1 : 2;
  const members = (g.members || []).slice().map((m) => {
    const k = String(m.uin || m.uid || m.name || '');
    return Object.assign({}, m, { _msgs: msgCount[k] || 0, _imgs: imgCount[k] || 0, _display: m.card || m.name || m.uin || '未知' });
  }).filter((m) => !q || m._display.toLowerCase().includes(q) || String(m.name || '').toLowerCase().includes(q) || String(m.uin || '').includes(q))
    .sort((a, b) => roleRank(a.role) - roleRank(b.role) || b._msgs - a._msgs);

  const isC2c = g.chatType === 'c2c';
  const puin = g.peerUin || (state.groups[state.gid] && state.groups[state.gid].peerUin) || '';
  const gav = (state.groups[state.gid] && state.groups[state.gid].avatar) || (isC2c ? (puin ? `avatars/${puin}.jpg` : '') : `avatars/group_${state.gid}.jpg`);
  let html = `<div class="members-page">
    <div class="group-hero">
      ${avatarHtml(gav, g.name || state.gid, 'lg')}
      <div class="group-hero-info">
        <h3>${esc(g.name || state.gid)}</h3>
        <div class="sub">${isC2c ? ('私聊 · QQ ' + esc(puin || state.gid)) : ('群号 ' + esc(state.gid))}${firstTs ? ` · ${fmtDate(firstTs)} 至 ${fmtDate(lastTs)}` : ''}</div>
      </div>
    </div>
    <div class="stat-grid">
      <div class="stat-box"><b>${(g.members || []).length}</b><span>成员</span></div>
      <div class="stat-box"><b>${msgs.length}</b><span>消息</span></div>
      <div class="stat-box"><b>${state.images.length}</b><span>图片</span></div>
      <div class="stat-box"><b>${state.videos.length}</b><span>视频</span></div>
    </div>
    <input id="member-search-inp" class="member-search" type="search" placeholder="搜索成员名片、昵称或 QQ 号…" value="${escAttr(state.memberQuery)}">
    <div class="member-list">`;
  if (!members.length) {
    html += `<div class="empty" style="padding:30px">没有匹配的群成员</div>`;
  } else {
    for (const m of members) {
      const subName = m.card && m.name && m.card !== m.name ? `昵称 ${m.name} · ` : '';
      html += `<button class="member-row" data-muin="${escAttr(m.uin || '')}" data-muid="${escAttr(m.uid || '')}" data-mname="${escAttr(m._display)}">
        ${avatarHtml(m.avatar || (m.uin ? `avatars/${m.uin}.jpg` : ''), m._display, 'md', '', frameSrc(m))}
        <span class="member-info">
          <span class="member-name-line"><b>${esc(m._display)}</b>${roleTag(m.role)}</span>
          <small>${esc(subName)}${esc(m.uin || '未知 QQ')}</small>
        </span>
        <span class="member-counts">${m._msgs} 条<br><small>${m._imgs} 图</small></span>
      </button>`;
    }
  }
  html += '</div></div>';
  view.innerHTML = html;
  const inp = $('#member-search-inp', view);
  if (inp) inp.addEventListener('input', (e) => {
    state.memberQuery = e.target.value;
    renderMembers();
    const ni = $('#member-search-inp', view);
    if (ni) { ni.focus(); ni.setSelectionRange(ni.value.length, ni.value.length); }
  });
  $$('.member-row', view).forEach((row) => row.addEventListener('click', () => {
    const info = { uin: row.dataset.muin, uid: row.dataset.muid, name: row.dataset.mname };
    const mHtml = `<div class="set-group">
      <div class="hint" style="margin-bottom:8px">${esc(info.name)}${info.uin ? ' · QQ ' + esc(info.uin) : ''}</div>
      <button class="menu-btn primary" id="mb-chat">查看 TA 的聊天记录</button>
      <button class="menu-btn" id="mb-gal">查看 TA 发过的媒体</button>
      ${info.uin ? '<button class="menu-btn" id="mb-copy-uin">复制 QQ 号</button>' : ''}
    </div>`;
    openMenuSheet(info.name, mHtml);
    $('#mb-chat').addEventListener('click', () => { closeMenu(); setChatSenderFilter(info); });
    $('#mb-gal').addEventListener('click', () => {
      closeMenu();
      state.gallerySender = info.name;
      state.galleryKind = 'all';
      state.galleryFavOnly = false;
      setView('gallery');
    });
    const cp = $('#mb-copy-uin');
    if (cp) cp.addEventListener('click', () => { copyString(info.uin); closeMenu(); });
  }));
}

/* ---------------- lightbox ---------------- */
let lbState = { scale: 1, tx: 0, ty: 0, mode: null, startX: 0, startY: 0, lastX: 0, lastY: 0, startT: 0, lastT: 0, vel: 0, moved: false, pinch0: 1, s0: 1, tx0: 0, ty0: 0, mid0: { x: 0, y: 0 }, lastTap: 0, lastTapX: 0, lastTapY: 0, animating: false, dragOffset: 0, axis: null, stageLeft: 0, stageTop: 0, stageW: 0 };
function lbStageEl() { return $('#lb-stage'); }
function lbSize() { const st = lbStageEl(); return { w: st.clientWidth, h: st.clientHeight }; }
function lbBase() {
  const img = $('#lb-cur-img'); const { w, h } = lbSize();
  const iw = img.offsetWidth || img.clientWidth || 1, ih = img.offsetHeight || img.clientHeight || 1;
  return { left: (w - iw) / 2, top: (h - ih) / 2, w: iw, h: ih, sw: w, sh: h };
}
function lbClamp(tx, ty, s) {
  if (s <= 1.001) return { tx: 0, ty: 0 };
  const b = lbBase();
  let nx = tx, ny = ty;
  const visW = b.w * s, visH = b.h * s;
  // With transform-origin: 0 0, image rect is [b.left + tx, b.left + tx + visW].
  // When smaller than viewport, center mathematically instead of clamping to 0 (which pushed tall/wide images off-center!).
  if (visW <= b.sw) nx = (b.sw - visW) / 2 - b.left;
  else { const minX = b.sw - (b.left + visW), maxX = -b.left; nx = Math.min(maxX, Math.max(minX, nx)); }
  if (visH <= b.sh) ny = (b.sh - visH) / 2 - b.top;
  else { const minY = b.sh - (b.top + visH), maxY = -b.top; ny = Math.min(maxY, Math.max(minY, ny)); }
  return { tx: nx, ty: ny };
}
function lbApplyZoom(animate) {
  const img = $('#lb-cur-img'); if (!img) return;
  img.style.transition = animate ? 'transform .18s ease' : 'none';
  img.style.transform = lbState.scale <= 1.001 ? '' : `translate(${lbState.tx}px, ${lbState.ty}px) scale(${lbState.scale})`;
}
function lbResetZoom() {
  lbState.scale = 1; lbState.tx = 0; lbState.ty = 0;
  const img = $('#lb-cur-img'); if (img) { img.style.transition = 'none'; img.style.transform = ''; }
}
function lbSetTrack(offset, animate) {
  const st = lbStageEl(); if (!st) return;
  const w = st.clientWidth || 1;
  const track = $('#lb-track');
  track.style.transition = animate ? 'transform .22s ease' : 'none';
  track.style.transform = `translateX(${-w + offset}px)`;
}
function openLightbox(list, idx) {
  state.lbList = list || []; state.lbIdx = idx || 0;
  const lb = $('#lightbox'); const wasHidden = lb.classList.contains('hidden');
  lb.classList.remove('hidden');
  showLb();
  if (wasHidden) overlayPush('lightbox');
  updateJumpBtn();
}
function showLb() {
  const n = state.lbList.length; const img = state.lbList[state.lbIdx]; if (!img) return;
  const set = (el, item) => { if (!el) return; if (item && item.file) { el.src = mediaUrl(item.file); el.style.visibility = 'visible'; } else { el.removeAttribute('src'); el.style.visibility = 'hidden'; } };
  set($('#lb-cur-img'), img);
  if (n > 1) { set($('#lb-prev-img'), state.lbList[(state.lbIdx - 1 + n) % n]); set($('#lb-next-img'), state.lbList[(state.lbIdx + 1) % n]); }
  else { set($('#lb-prev-img'), null); set($('#lb-next-img'), null); }
  lbResetZoom();
  lbState.mode = null; lbState.animating = false; lbState.dragOffset = 0; lbState.axis = null; lbState.lastTap = 0;
  lbSetTrack(0, false);
  $('#lb-counter').textContent = `${state.lbIdx + 1} / ${n}`;
  const qb = $('#lb-quality');
  if (img.quality) { qb.textContent = img.quality === 'inferred' ? '推断' : img.quality; qb.classList.remove('hidden'); }
  else qb.classList.add('hidden');
  $('#lb-caption').textContent = img.caption || '';
  $('#lb-locate').classList.toggle('hidden', !img.msgId);
  updateLbFav();
  $('#lb-prev').style.display = n > 1 ? '' : 'none';
  $('#lb-next').style.display = n > 1 ? '' : 'none';
}
function stepLightbox(d) {
  if ($('#lightbox').classList.contains('hidden') || !state.lbList.length) return;
  const n = state.lbList.length; if (n <= 1 || lbState.animating) return;
  if (lbState.scale > 1.05) lbResetZoom();
  lbState.animating = true;
  const w = lbSize().w || 1;
  lbSetTrack(d > 0 ? -w : w, true);
  setTimeout(() => { state.lbIdx = (state.lbIdx + d + n) % n; showLb(); }, 230);
}
function closeLightbox() { overlayClose('lightbox'); }

function lbToggleZoom(px, py) {
  const b = lbBase();
  if (b.w <= 1 || b.h <= 1) return;
  if (lbState.scale > 1.05) { lbResetZoom(); return; }
  // Adaptive double-tap zoom: wide images zoom past viewport height so vertical panning works;
  // tall images zoom past viewport width so horizontal panning works and long screenshots stay readable.
  const fitOther = b.w > b.h ? (b.sh / b.h) * 1.1 : (b.sw / b.w) * 1.1;
  const s = Math.min(5, Math.max(2.6, fitOther));
  const mx = (px - b.left - lbState.tx) / lbState.scale;
  const my = (py - b.top - lbState.ty) / lbState.scale;
  const c = lbClamp(px - b.left - mx * s, py - b.top - my * s, s);
  lbState.scale = s; lbState.tx = c.tx; lbState.ty = c.ty;
  lbApplyZoom(true);
  setTimeout(() => { const img = $('#lb-cur-img'); if (img) img.style.transition = 'none'; }, 210);
}

function initLightboxGestures() {
  const stage = lbStageEl(); if (!stage) return;
  stage.addEventListener('touchstart', (e) => {
    if (e.touches.length === 2) {
      lbState.mode = 'pinch';
      const t1 = e.touches[0], t2 = e.touches[1];
      lbState.pinch0 = Math.hypot(t1.clientX - t2.clientX, t1.clientY - t2.clientY) || 1;
      const st = stage.getBoundingClientRect();
      lbState.stageLeft = st.left; lbState.stageTop = st.top; lbState.stageW = st.width;
      lbState.mid0 = { x: (t1.clientX + t2.clientX) / 2 - st.left, y: (t1.clientY + t2.clientY) / 2 - st.top };
      lbState.s0 = lbState.scale; lbState.tx0 = lbState.tx; lbState.ty0 = lbState.ty;
      lbState.moved = true; lbState.lastTap = 0;
      return;
    }
    if (e.touches.length !== 1 || lbState.mode === 'pinch' || lbState.animating) return;
    const t = e.touches[0]; const st = stage.getBoundingClientRect();
    lbState.stageLeft = st.left; lbState.stageTop = st.top; lbState.stageW = st.width;
    lbState.startX = t.clientX; lbState.startY = t.clientY;
    lbState.lastX = t.clientX; lbState.lastY = t.clientY;
    lbState.startT = Date.now(); lbState.lastT = lbState.startT;
    lbState.vel = 0; lbState.moved = false; lbState.dragOffset = 0; lbState.axis = null;
    lbState.mode = lbState.scale > 1.05 ? 'pan' : 'drag';
    if (lbState.mode === 'pan') { lbState.tx0 = lbState.tx; lbState.ty0 = lbState.ty; }
    const track = $('#lb-track'); if (track) track.style.transition = 'none';
  }, { passive: true });

  stage.addEventListener('touchmove', (e) => {
    if (e.touches.length >= 2 && lbState.mode === 'pinch') {
      e.preventDefault();
      const t1 = e.touches[0], t2 = e.touches[1];
      const d = Math.hypot(t1.clientX - t2.clientX, t1.clientY - t2.clientY) || 1;
      const mid = { x: (t1.clientX + t2.clientX) / 2 - lbState.stageLeft, y: (t1.clientY + t2.clientY) / 2 - lbState.stageTop };
      const s1 = Math.min(5, Math.max(1, lbState.s0 * d / lbState.pinch0));
      const b = lbBase();
      const mx = (lbState.mid0.x - b.left - lbState.tx0) / lbState.s0;
      const my = (lbState.mid0.y - b.top - lbState.ty0) / lbState.s0;
      const c = lbClamp(mid.x - b.left - mx * s1, mid.y - b.top - my * s1, s1);
      lbState.scale = s1; lbState.tx = c.tx; lbState.ty = c.ty;
      lbApplyZoom(false); lbState.moved = true;
      return;
    }
    if (e.touches.length !== 1) return;
    if (lbState.mode === 'pan') {
      e.preventDefault();
      const t = e.touches[0];
      const dx = t.clientX - lbState.startX, dy = t.clientY - lbState.startY;
      if (Math.abs(dx) > 8 || Math.abs(dy) > 8) lbState.moved = true;
      const c = lbClamp(lbState.tx0 + dx, lbState.ty0 + dy, lbState.scale);
      lbState.tx = c.tx; lbState.ty = c.ty; lbApplyZoom(false);
      return;
    }
    if (lbState.mode !== 'drag') return;
    const t = e.touches[0];
    const dx = t.clientX - lbState.startX, dy = t.clientY - lbState.startY;
    if (!lbState.axis) {
      if (Math.abs(dx) < 8 && Math.abs(dy) < 8) return;
      lbState.axis = Math.abs(dx) >= Math.abs(dy) ? 'x' : 'y';
      lbState.moved = true;
    }
    if (lbState.axis === 'x') {
      e.preventDefault();
      lbState.dragOffset = dx;
      if (state.lbList.length > 1) lbSetTrack(dx, false);
    }
    const now = Date.now(); const dt = now - lbState.lastT;
    if (dt > 0) lbState.vel = (t.clientX - lbState.lastX) / dt;
    lbState.lastX = t.clientX; lbState.lastY = t.clientY; lbState.lastT = now;
  }, { passive: false });

  stage.addEventListener('touchend', (e) => {
    if (lbState.mode === 'pinch') {
      if (e.touches.length < 2) {
        if (lbState.scale < 1.05) lbResetZoom(); else { const c = lbClamp(lbState.tx, lbState.ty, lbState.scale); lbState.tx = c.tx; lbState.ty = c.ty; lbApplyZoom(false); }
        lbState.mode = e.touches.length ? 'ignore' : null;
        lbState.moved = true;
      }
      return;
    }
    if (e.touches.length > 0) return;
    const mode = lbState.mode; lbState.mode = null;
    if (mode === 'drag' || mode === 'pan') {
      const now = Date.now();
      if (!lbState.moved && now - lbState.startT < 320) {
        if (lbState.lastTap && now - lbState.lastTap < 340 && Math.abs(lbState.startX - lbState.lastTapX) < 36 && Math.abs(lbState.startY - lbState.lastTapY) < 36) {
          lbState.lastTap = 0;
          lbToggleZoom(lbState.startX - lbState.stageLeft, lbState.startY - lbState.stageTop);
          if (mode === 'drag') { lbState.dragOffset = 0; if (state.lbList.length > 1) lbSetTrack(0, true); }
          return;
        }
        lbState.lastTap = now; lbState.lastTapX = lbState.startX; lbState.lastTapY = lbState.startY;
      } else { lbState.lastTap = 0; }
      if (mode === 'drag') {
        const n = state.lbList.length; const w = lbSize().w || 1;
        const dx = lbState.dragOffset; const v = lbState.vel;
        if (n > 1 && (Math.abs(dx) > w * 0.5 || Math.abs(v) > 0.5)) {
          const dir = Math.abs(dx) > 8 ? (dx < 0 ? 1 : -1) : (v < 0 ? 1 : -1);
          lbState.animating = true;
          lbSetTrack(dir > 0 ? -w : w, true);
          setTimeout(() => { state.lbIdx = (state.lbIdx + dir + n) % n; showLb(); }, 230);
        } else {
          lbState.dragOffset = 0;
          if (n > 1) lbSetTrack(0, true);
        }
      }
    }
  }, { passive: true });

  stage.addEventListener('touchcancel', () => {
    if (lbState.mode === 'drag') { lbState.dragOffset = 0; if (state.lbList.length > 1) lbSetTrack(0, true); }
    lbState.mode = null; lbState.moved = false;
  }, { passive: true });
  window.addEventListener('resize', () => { if (!$('#lightbox').classList.contains('hidden')) { lbResetZoom(); lbSetTrack(0, false); } });
}

/* ---------------- sheets ---------------- */
function openSheet(title, html, cls, kind) {
  state.sheetKind = kind || '';
  $('#sheet-title').textContent = title;
  $('#sheet-body').innerHTML = html;
  $('#sheet-body').className = 'sheet-body' + (cls ? ' ' + cls : '');
  const wasHidden = $('#sheet').classList.contains('hidden');
  $('#sheet').classList.toggle('over-lightbox', !$('#lightbox').classList.contains('hidden'));
  $('#sheet').classList.remove('hidden');
  if (wasHidden) overlayPush('sheet');
  updateJumpBtn();
}
function closeSheet() { overlayClose('sheet'); }
function openMenuSheet(title, html) {
  $('#menu-title').textContent = title;
  $('#menu-body').innerHTML = html;
  const wasHidden = $('#menu').classList.contains('hidden');
  $('#menu').classList.remove('hidden');
  if (wasHidden) overlayPush('menu');
}
function closeMenu() { overlayClose('menu'); }

/* ---------------- settings & ignored media manager ---------------- */
async function saveSettings(patch) {
  Object.assign(state.settings, patch || {});
  try { await apiPost('/api/settings', patch || {}); } catch (e) {}
}

async function openIgnoredManager() {
  let items = [];
  try { const r = await apiGet('/api/ignored-media'); items = (r && r.items) || []; } catch (e) {}
  let html = `<div class="hint" style="margin-bottom:10px">这些图片此前被设为“永久删除”，同步时会自动跳过。移除后下次同步即可重新恢复（前提是 QQ 本地缓存仍在）。</div>`;
  if (!items.length) {
    html += `<div class="empty" style="padding:28px">当前没有被永久忽略的图片</div>`;
  } else {
    html += `<div class="set-card">`;
    for (const md5 of items) {
      html += `<div class="set-row"><span style="font-family:monospace;font-size:12px;word-break:break-all">${esc(md5)}</span><button class="btn secondary ig-restore" data-md5="${escAttr(md5)}">恢复</button></div>`;
    }
    html += `</div><button class="btn danger" id="ig-clear-all" style="width:100%;margin-top:12px">清空全部忽略项（共 ${items.length} 条）</button>`;
  }
  html += `<button class="menu-btn" id="ig-back" style="margin-top:10px">返回空间整理</button>`;
  openSheet('永久删除管理', html, '', 'ignored');
  const body = $('#sheet-body');
  $$('.ig-restore', body).forEach((b) => b.addEventListener('click', async () => {
    const r = await apiPost('/api/ignored-media', { action: 'remove', md5: b.dataset.md5 });
    if (r && r.ok) { state.settings.ignoredMedia = r.items || []; toast('已恢复，下次同步可重新拉取'); openIgnoredManager(); }
  }));
  const clr = $('#ig-clear-all', body);
  if (clr) clr.addEventListener('click', async () => {
    const r = await apiPost('/api/ignored-media', { action: 'clear' });
    if (r && r.ok) { state.settings.ignoredMedia = []; toast('已清空忽略列表'); openIgnoredManager(); }
  });
  $('#ig-back', body).addEventListener('click', openStorageSettings);
}

async function openSettings() {
  const s = state.settings;
  const curTheme = s.theme || 'qq';
  const sync = state.syncing ? '同步中…' : (s.lastSyncAt ? `上次同步 ${new Date(s.lastSyncAt * 1000).toLocaleString()}` : '尚未同步');
  const autoDesc = s.autoSync
    ? `自动同步开（每 ${Number(s.autoSyncIntervalMin || 30) >= 60 ? (Number(s.autoSyncIntervalMin || 30) / 60) + ' 小时' : (s.autoSyncIntervalMin || 30) + ' 分钟'}）`
    : '自动同步关';
  const igCount = Array.isArray(s.ignoredMedia) ? s.ignoredMedia.length : 0;
  const ver = (state.appInfo && state.appInfo.version) || '1.3.4';
  let html = `
  <div class="set-group"><h4>外观与主题</h4>
    <div class="theme-cards">
      ${state.themes.map((t) => {
        const m = THEME_META[t.id] || { name: t.name || t.id, desc: '', preview: { bg: '#eee', bar: '#0099ff', b1: '#fff', b2: '#0099ff' } };
        return `<button class="theme-card ${curTheme === t.id ? 'active' : ''}" data-theme="${escAttr(t.id)}">
          <div class="theme-preview" style="background:${m.preview.bg}">
            <div class="tp-bar" style="background:${m.preview.bar}"></div>
            <div class="tp-b1" style="background:${m.preview.b1}"></div>
            <div class="tp-b2" style="background:${m.preview.b2}"></div>
          </div>
          <b>${esc(m.name)}</b>
          <small>${esc(m.desc)}</small>
        </button>`;
      }).join('')}
    </div>
    <div class="set-card" style="margin-top:10px">
      <div class="set-row"><div><div>深色外观</div><div class="desc">适配三套主题的夜间配色与系统状态栏</div></div><div class="switch ${state.darkMode ? 'on' : ''}" id="set-dark-toggle"></div></div>
    </div>
  </div>

  <div class="set-group"><h4>同步</h4>
    <div class="set-card">
      <div class="set-row"><div><div>立即同步</div><div class="desc" id="sync-status">${esc(sync)}</div></div><button class="btn" id="sync-btn" ${state.syncing ? 'disabled' : ''}>同步</button></div>
      <div class="set-row"><div><div>选择要读取的会话</div><div class="desc">自由勾选需要归档的群聊与私聊</div></div><button class="btn secondary" id="pick-groups">选群</button></div>
      <div class="set-row"><div><div>同步策略与自动同步</div><div class="desc">${esc(autoDesc)} · 撤回与跨账号同群补齐</div></div><button class="btn secondary" id="open-sync-sub">设置</button></div>
    </div>
    <div class="log hidden" id="sync-log"></div>
  </div>

  <div class="set-group"><h4>数据与工具</h4>
    <div class="set-card">
      <div class="set-row"><div><div>备份与导出</div><div class="desc">归档包 (.zip) 导入/导出、独立离线 HTML 阅读包</div></div><button class="btn secondary" id="open-export-sub">进入</button></div>
      <div class="set-row"><div><div>空间整理与忽略管理</div><div class="desc" id="vault-stats-desc">正在统计归档占用…${igCount ? ` · 忽略 ${igCount} 图` : ''}</div></div><button class="btn secondary" id="open-storage-sub">管理</button></div>
      <div class="set-row"><div><div>QQ 缓存工具</div><div class="desc">缺失图片补回 QQ 缓存、精准清理重复反补副本</div></div><button class="btn secondary" id="open-qqcache-sub">进入</button></div>
      <div class="set-row"><div><div>调试与诊断</div><div class="desc">调试日志${s.debugLog === true ? '（已开启）' : '（已关闭）'}、导出诊断包与清空历史</div></div><button class="btn secondary" id="open-debug-sub">进入</button></div>
      <div class="set-row"><div><div>关于群藏</div><div class="desc">项目简介、检查新版本与开源仓库 · v${esc(ver)}</div></div><button class="btn secondary" id="about-btn">查看</button></div>
    </div>
    <div class="hint" style="margin-top:8px">账号 ${esc(state.active || '—')} · 会话 ${esc(state.gid || '—')} · 消息 ${(state.group && state.group.messages || []).length} 条 · 媒体 ${state.mediaItems.length} 项<br>所有媒体均保存在 App 私有共享目录，系统相册不可见。</div>
  </div>`;
  openSheet('设置', html, '', 'settings');
  const body = $('#sheet-body');
  apiGet('/api/stats').then((st) => {
    if (!st || !st.ok) return;
    const d = $('#vault-stats-desc', body);
    if (d) d.textContent = `已用 ${fmtBytes(st.totalBytes || 0)}（${st.totalMedia || 0} 媒体）${igCount ? ` · 忽略 ${igCount} 图` : ''}`;
  }).catch(() => {});

  $('#set-dark-toggle', body).addEventListener('click', (e) => {
    e.currentTarget.classList.toggle('on');
    applyDarkMode(e.currentTarget.classList.contains('on'));
  });
  $('#sync-btn', body).addEventListener('click', () => startSyncFlow());
  $('#pick-groups', body).addEventListener('click', () => startSyncFlow(true));
  $$('[data-theme]', body).forEach((el) => el.addEventListener('click', () => { applyTheme(el.dataset.theme); openSettings(); toast('已切换主题'); }));
  $('#open-sync-sub', body).addEventListener('click', openSyncSettings);
  $('#open-export-sub', body).addEventListener('click', openExportSettings);
  $('#open-storage-sub', body).addEventListener('click', openStorageSettings);
  $('#open-qqcache-sub', body).addEventListener('click', openQqCacheSettings);
  $('#open-debug-sub', body).addEventListener('click', openDebugSettings);
  $('#about-btn', body).addEventListener('click', openAboutSheet);
}

function openSyncSettings() {
  const s = state.settings;
  const html = `
  <div class="set-group"><h4>后台定时同步</h4>
    <div class="set-card">
      <div class="set-row"><div><div>自动同步</div><div class="desc">按间隔后台检测 QQ 数据库指纹，有变化时自动增量更新</div></div><div class="switch ${s.autoSync ? 'on' : ''}" data-toggle="autoSync" id="sw-autosync"></div></div>
      <div class="set-row"><div><div>自动同步间隔</div><div class="desc">开启自动同步后生效</div></div><select id="sync-interval" ${s.autoSync ? '' : 'disabled'}>
        ${[15, 30, 60, 180, 360].map((n) => `<option value="${n}" ${Number(s.autoSyncIntervalMin || 30) === n ? 'selected' : ''}>${n >= 60 ? (n / 60) + ' 小时' : n + ' 分钟'}</option>`).join('')}
      </select></div>
    </div>
  </div>
  <div class="set-group"><h4>内容合并策略</h4>
    <div class="set-card">
      <div class="set-row"><div><div>同步撤回</div><div class="desc">源库消失的消息标记为“已撤回”；关闭则保持原样</div></div><div class="switch ${s.syncRetractions ? 'on' : ''}" data-toggle="syncRetractions"></div></div>
      <div class="set-row"><div><div>跨账号同群补齐</div><div class="desc">同群号不同账号自动合并缺失消息并升级共享媒体画质</div></div><div class="switch ${s.experimentalCrossSync !== false ? 'on' : ''}" data-toggle="experimentalCrossSync"></div></div>
    </div>
  </div>
  <button class="menu-btn" id="sub-back">返回设置</button>`;
  openSheet('同步策略与自动同步', html, '', 'settings-sub');
  const body = $('#sheet-body');
  $$('[data-toggle]', body).forEach((el) => el.addEventListener('click', async () => {
    const key = el.dataset.toggle; el.classList.toggle('on');
    const val = el.classList.contains('on');
    await saveSettings({ [key]: val });
    if (key === 'autoSync') {
      const sel = $('#sync-interval', body);
      if (sel) sel.disabled = !val;
    }
  }));
  $('#sync-interval', body).addEventListener('change', (e) => saveSettings({ autoSyncIntervalMin: parseInt(e.target.value, 10) }));
  $('#sub-back', body).addEventListener('click', openSettings);
}

function openExportSettings() {
  const html = `
  <div class="set-group"><h4>导出当前会话</h4>
    <div class="set-card">
      <div class="set-row"><div><div>导出归档包 (.zip)</div><div class="desc">打包消息、媒体与画质索引，可用于跨设备或跨账号合并导入</div></div><button class="btn secondary" id="export-btn" ${state.gid ? '' : 'disabled'}>导出</button></div>
      <div class="set-row"><div><div>导出独立 HTML 阅读包</div><div class="desc">生成单文件离线 .html（内嵌图片、搜索与深色模式），浏览器直接打开</div></div><button class="btn secondary" id="export-html-btn" ${state.gid ? '' : 'disabled'}>导出</button></div>
    </div>
  </div>
  <div class="set-group"><h4>导入与跨设备合并</h4>
    <div class="set-card">
      <div class="set-row"><div><div>导入归档包 (.zip)</div><div class="desc">自动识别本机同群并直接合并，共享媒体池不产生重复副本，且不降级原图</div></div><button class="btn secondary" id="import-btn">导入</button></div>
    </div>
  </div>
  <button class="menu-btn" id="sub-back">返回设置</button>`;
  openSheet('备份与导出', html, '', 'settings-sub');
  const body = $('#sheet-body');
  $('#export-btn', body).addEventListener('click', () => {
    if (window.QQVaultBridge && window.QQVaultBridge.exportGroup) window.QQVaultBridge.exportGroup(state.active, state.gid);
    else toast('导出功能在 App 内可用');
  });
  $('#export-html-btn', body).addEventListener('click', () => {
    if (window.QQVaultBridge && window.QQVaultBridge.exportHtml) window.QQVaultBridge.exportHtml(state.active, state.gid);
    else toast('独立 HTML 导出在 App 内可用');
  });
  $('#import-btn', body).addEventListener('click', () => {
    if (window.QQVaultBridge && window.QQVaultBridge.importArchive) window.QQVaultBridge.importArchive();
    else toast('导入功能在 App 内可用');
  });
  $('#sub-back', body).addEventListener('click', openSettings);
}

function openStorageSettings() {
  const igCount = Array.isArray(state.settings.ignoredMedia) ? state.settings.ignoredMedia.length : 0;
  const html = `
  <div class="set-group"><h4>存储统计</h4>
    <div class="set-card">
      <div class="set-row"><div><div>私有归档总占用</div><div class="desc" id="st-desc">正在统计…</div></div><span class="hint" id="st-size">—</span></div>
      <div class="set-row"><div><div>共享媒体池</div><div class="desc" id="st-shared-desc">所有账号与同群共用单份媒体</div></div><span class="hint" id="st-shared-size">—</span></div>
    </div>
  </div>
  <div class="set-group"><h4>整理与删除管理</h4>
    <div class="set-card">
      <div class="set-row"><div><div>清理重复归档、旧推断图与孤儿文件</div><div class="desc">合并共享媒体库并去重、优先移除非本机账号重复群档、清除旧推断图与孤儿文件</div></div><button class="btn secondary" id="clean-infer-btn">清理</button></div>
      <div class="set-row"><div><div>永久删除管理</div><div class="desc">当前忽略 ${igCount} 张图片，可随时移出忽略列表</div></div><button class="btn secondary" id="ignored-btn">管理</button></div>
    </div>
  </div>
  <button class="menu-btn" id="sub-back">返回设置</button>`;
  openSheet('空间整理与忽略管理', html, '', 'settings-sub');
  const body = $('#sheet-body');
  apiGet('/api/stats').then((st) => {
    if (!st || !st.ok) return;
    const d = $('#st-desc', body), sz = $('#st-size', body);
    const sd = $('#st-shared-desc', body), ssz = $('#st-shared-size', body);
    if (d) d.textContent = `${(st.profiles || []).length} 个账号 · 共 ${st.totalMedia || 0} 个媒体文件`;
    if (sz) sz.textContent = fmtBytes(st.totalBytes || 0);
    if (sd) sd.textContent = `${st.sharedMediaCount || 0} 个共享媒体文件`;
    if (ssz) ssz.textContent = fmtBytes(st.sharedMediaBytes || 0);
  }).catch(() => {});
  $('#ignored-btn', body).addEventListener('click', openIgnoredManager);
  $('#clean-infer-btn', body).addEventListener('click', () => {
    const warn = `<div class="set-group"><div class="hint" style="white-space:normal;line-height:1.7">执行以下整理与去重操作：<br>1. 将各账号媒体合并到共享媒体库，自动保留最高画质并删除重复副本；<br>2. 合并不同账号的相同群聊记录，优先保留本机 QQ 账号、移除非本机导入的重复群档；<br>3. 清理历史残留的旧推断图与孤儿文件。</div>
      <button class="menu-btn danger" id="clean-infer-yes">开始清理</button>
      <button class="menu-btn" id="clean-infer-no">取消</button></div>`;
    $('#sheet-title').textContent = '清理重复归档与残留文件';
    $('#sheet-body').innerHTML = warn;
    $('#clean-infer-no').addEventListener('click', openStorageSettings);
    $('#clean-infer-yes').addEventListener('click', async () => {
      const b = $('#clean-infer-yes'); if (b) { b.disabled = true; b.textContent = '启动中…'; }
      try {
        const r = await apiPost('/api/cleanup-inferred', {});
        if (!r || !r.ok) { toast('清理失败: ' + ((r && r.error) || '未知错误'), 3200); openStorageSettings(); return; }
        openStorageSettings();
        if (window.qqvaultWatchTask) window.qqvaultWatchTask();
      } catch (e) { toast('清理失败: ' + (e.message || e)); openStorageSettings(); }
    });
  });
  $('#sub-back', body).addEventListener('click', openSettings);
}

function openQqCacheSettings() {
  const html = `
  <div class="set-group"><h4>QQ 本地缓存互操作（实验性）</h4>
    <div class="set-card">
      <div class="set-row"><div><div>补回 QQ 缓存</div><div class="desc">仅把归档中有而 QQ 缺失的图片写回 chatpic，自动跳过大小写与高画质已有缓存，不删改原图</div></div><button class="btn secondary" id="reverse-btn">补缓存</button></div>
      <div class="set-row"><div><div>清理 QQ 重复反补缓存</div><div class="desc">按归档指纹精准删除旧版反补产生的重复副本（保留 QQ 原生缓存与唯一缺失补回图）</div></div><button class="btn secondary" id="dedup-qq-btn">精准清理</button></div>
    </div>
    <div class="hint" style="margin-top:8px">说明：上述操作仅作用于 QQ 的图片缓存目录，不改动 QQ 聊天记录数据库。</div>
  </div>
  <button class="menu-btn" id="sub-back">返回设置</button>`;
  openSheet('QQ 缓存工具', html, '', 'settings-sub');
  const body = $('#sheet-body');
  $('#reverse-btn', body).addEventListener('click', async () => {
    const b = $('#reverse-btn', body);
    if (b) { b.disabled = true; b.textContent = '启动中…'; }
    try {
      const r = await apiPost('/api/reverse-cache', {});
      if (!r || !r.ok) { toast('补缓存失败: ' + ((r && r.error) || '未知错误'), 3200); }
      else if (window.qqvaultWatchTask) { window.qqvaultWatchTask(); }
    } catch (e) { toast('补缓存失败: ' + (e.message || e), 3000); }
    if (b) { b.disabled = false; b.textContent = '补缓存'; }
  });
  $('#dedup-qq-btn', body).addEventListener('click', () => {
    const warn = `<div class="set-group"><div class="hint" style="white-space:normal;line-height:1.7">根据归档图片指纹核对 QQ 缓存目录（chatpic）：<br>• 仅删除旧版反补产生的重复副本（如与 QQ 原有缓存大小写并存或低画质重复项）；<br>• 绝不删除 QQ 原生缓存，也绝不删除唯一存在的缺失补回图。</div>
      <button class="menu-btn primary" id="dedup-qq-yes">开始精准清理</button>
      <button class="menu-btn" id="dedup-qq-no">取消</button></div>`;
    $('#sheet-title').textContent = '清理 QQ 重复反补缓存';
    $('#sheet-body').innerHTML = warn;
    $('#dedup-qq-no').addEventListener('click', openQqCacheSettings);
    $('#dedup-qq-yes').addEventListener('click', async () => {
      const b = $('#dedup-qq-yes'); if (b) { b.disabled = true; b.textContent = '启动中…'; }
      try {
        const r = await apiPost('/api/dedup-qq-cache', {});
        if (!r || !r.ok) { toast('清理失败: ' + ((r && r.error) || '未知错误'), 3200); openQqCacheSettings(); return; }
        openQqCacheSettings();
        if (window.qqvaultWatchTask) window.qqvaultWatchTask();
      } catch (e) { toast('清理失败: ' + (e.message || e)); openQqCacheSettings(); }
    });
  });
  $('#sub-back', body).addEventListener('click', openSettings);
}

function openDebugSettings() {
  const on = state.settings.debugLog === true;
  const html = `
  <div class="set-group"><h4>日志采集</h4>
    <div class="set-card">
      <div class="set-row"><div><div>调试日志开关</div><div class="desc">开启后记录同步历史、导入导出耗时、前端错误与崩溃栈；关闭后立即停写</div></div><div class="switch ${on ? 'on' : ''}" id="dbg-sw"></div></div>
    </div>
    <div class="hint" style="margin-top:8px">隐私与体积说明：每个日志文件固定 300 KB 滚动上限，不会长期膨胀；导出时不含聊天正文与数据库密钥，且自动对 UID 脱敏。</div>
  </div>
  <div class="set-group"><h4>日志操作</h4>
    <div class="set-card">
      <div class="set-row"><div><div>导出调试日志 (.zip)</div><div class="desc">打包设备环境、归档概要与诊断日志</div></div><button class="btn secondary" id="debug-export-btn">导出</button></div>
      <div class="set-row"><div><div>清空历史调试日志</div><div class="desc">删除已累积的历史日志与崩溃记录</div></div><button class="btn danger" id="debug-clear-btn">清空</button></div>
    </div>
  </div>
  <button class="menu-btn" id="sub-back">返回设置</button>`;
  openSheet('调试与诊断', html, '', 'settings-sub');
  const body = $('#sheet-body');
  $('#dbg-sw', body).addEventListener('click', async (e) => {
    e.currentTarget.classList.toggle('on');
    const next = e.currentTarget.classList.contains('on');
    await saveSettings({ debugLog: next });
    toast(next ? '已开启调试日志' : '已关闭调试日志');
  });
  $('#debug-export-btn', body).addEventListener('click', () => {
    if (window.QQVaultBridge && window.QQVaultBridge.exportDebugLog) window.QQVaultBridge.exportDebugLog();
    else toast('导出调试日志在 App 内可用');
  });
  $('#debug-clear-btn', body).addEventListener('click', async () => {
    try {
      const r = await apiPost('/api/debug-clear', {});
      toast(r && r.ok ? '历史调试日志已清空' : '清空失败');
    } catch (e) { toast('清空失败'); }
  });
  $('#sub-back', body).addEventListener('click', openSettings);
}

function openExternalUrl(url) {
  if (!url) return;
  if (window.QQVaultBridge && window.QQVaultBridge.openExternal) window.QQVaultBridge.openExternal(url);
  else window.open(url, '_blank', 'noopener');
}

function openAboutSheet() {
  const info = state.appInfo || {};
  const ver = info.version || '1.3.4';
  const u = state.updateInfo;
  const dl = state.updateDlStatus;
  let updHtml = '';
  if (state.checkingUpdate) {
    updHtml = `<div class="desc" style="margin-top:8px">正在检查 GitHub 最新版本…</div>`;
  } else if (u) {
    if (!u.ok) {
      updHtml = `<div class="desc" style="margin-top:8px">检查失败：${esc(u.error || '网络异常')}</div>`;
    } else if (!u.hasUpdate) {
      updHtml = `<div class="desc" style="margin-top:8px;color:var(--text)">当前已是最新版本（v${esc(u.latestVersion || ver)}）</div>`;
    } else {
      const sz = u.assetSize ? ` · ${fmtBytes(u.assetSize)}` : '';
      let dlPart = '';
      if (state.downloadingUpdate && dl) {
        const pct = dl.total > 0 ? Math.min(100, Math.round((dl.done / dl.total) * 100)) : 0;
        const indet = !dl.total;
        dlPart = `<div class="upd-prog-bar ${indet ? 'indet' : ''}"><div class="upd-prog-fill" style="${indet ? '' : 'width:' + pct + '%'}"></div></div>
          <div class="upd-prog-meta"><span>${esc(dl.phase || '下载中…')}</span><span>${dl.total ? `${fmtBytes(dl.done)} / ${fmtBytes(dl.total)} (${pct}%)` : fmtBytes(dl.done || 0)}</span></div>`;
      } else if (dl && dl.error) {
        dlPart = `<div class="desc" style="color:#ff3b30;margin-top:6px">下载失败：${esc(dl.error)}</div>`;
      }
      const canDl = !!(u.downloadUrl && window.QQVaultBridge && window.QQVaultBridge.installUpdateApk);
      const ready = !!(dl && dl.ready && !state.downloadingUpdate);
      updHtml = `<div style="margin-top:10px;padding-top:10px;border-top:1px solid var(--line)">
        <div style="font-size:13px;font-weight:600">发现新版本 v${esc(u.latestVersion)}${esc(sz)}</div>
        ${u.notes ? `<div class="about-upd-notes">${esc(u.notes)}</div>` : ''}
        ${dlPart}
        <div style="display:flex;gap:8px;flex-wrap:wrap;margin-top:8px">
          ${canDl ? `<button class="btn" id="about-dl-btn" ${state.downloadingUpdate ? 'disabled' : ''}>${state.downloadingUpdate ? '下载中…' : (ready ? '立即安装' : '下载并安装')}</button>` : ''}
          <button class="btn secondary" id="about-rel-btn">浏览器打开</button>
        </div>
      </div>`;
    }
  }
  const html = `
    <p class="about-desc"><b>群藏 (QQVault)</b> —— 把珍贵 Q 群与私聊回忆只读镜像到本地私密归档的个人工具。支持多套主题、媒体图墙、合并转发递归还原、跨账号同群补齐与独立离线 HTML 导出，内容不进系统相册，也不改动 QQ 原始数据。</p>
    <div class="set-group"><h4>版本与更新</h4>
      <div class="set-card">
        <div class="set-row" style="display:block">
          <div style="display:flex;align-items:center;justify-content:space-between;gap:10px">
            <div><div>当前版本 v${esc(ver)}</div><div class="desc">检查 GitHub Releases 最新安装包</div></div>
            <button class="btn secondary" id="about-check-btn" ${state.checkingUpdate || state.downloadingUpdate ? 'disabled' : ''}>${state.checkingUpdate ? '检查中…' : '检查新版本'}</button>
          </div>
          ${updHtml}
        </div>
      </div>
    </div>
    <div class="set-group"><h4>项目信息</h4>
      <div class="set-card">
        <div class="set-row"><div><div>作者</div><div class="desc">${esc(info.author || 'DoomZjw')}</div></div><button class="btn secondary" id="about-author-btn">主页 ↗</button></div>
        <div class="set-row"><div><div>开源仓库</div><div class="desc">${esc(info.repo || 'DoomZjw/QQ-Vault')}</div></div><button class="btn secondary" id="about-repo-btn">直达 ↗</button></div>
      </div>
    </div>
    <button class="menu-btn" id="about-back">返回设置</button>`;
  openSheet('关于群藏', html, '', 'settings-sub');
  const body = $('#sheet-body');
  $('#about-back', body).addEventListener('click', openSettings);
  $('#about-check-btn', body).addEventListener('click', checkVaultUpdate);
  const dlBtn = $('#about-dl-btn', body);
  if (dlBtn) dlBtn.addEventListener('click', downloadVaultUpdate);
  const relBtn = $('#about-rel-btn', body);
  if (relBtn) relBtn.addEventListener('click', () => openExternalUrl((u && (u.htmlUrl || u.downloadUrl)) || (info.repoUrl + '/releases')));
  $('#about-author-btn', body).addEventListener('click', () => openExternalUrl(info.authorUrl || 'https://github.com/DoomZjw'));
  $('#about-repo-btn', body).addEventListener('click', () => openExternalUrl(info.repoUrl || 'https://github.com/DoomZjw/QQ-Vault'));
}

async function checkVaultUpdate() {
  if (state.checkingUpdate) return;
  state.checkingUpdate = true; state.updateDlStatus = null;
  if ($('#sheet-title').textContent === '关于群藏') openAboutSheet();
  try {
    state.updateInfo = await apiGet('/api/check-update');
  } catch (e) {
    state.updateInfo = { ok: false, error: e.message || String(e) };
  } finally {
    state.checkingUpdate = false;
    if ($('#sheet-title').textContent === '关于群藏') openAboutSheet();
  }
}

async function downloadVaultUpdate() {
  const u = state.updateInfo;
  if (!u || !u.downloadUrl || state.downloadingUpdate) return;
  if (state.updateDlStatus && state.updateDlStatus.ready) {
    if (window.QQVaultBridge && window.QQVaultBridge.installUpdateApk) window.QQVaultBridge.installUpdateApk();
    return;
  }
  state.downloadingUpdate = true;
  state.updateDlStatus = { running: true, done: 0, total: u.assetSize || 0, phase: '正在启动下载…' };
  if ($('#sheet-title').textContent === '关于群藏') openAboutSheet();
  try {
    const r = await apiPost('/api/download-update', { url: u.downloadUrl });
    if (!r || !r.ok) throw new Error((r && r.error) || '无法开始下载');
    for (let i = 0; i < 1800; i++) {
      await new Promise((res) => setTimeout(res, 250));
      const st = await apiGet('/api/update-status').catch(() => null);
      if (!st) continue;
      state.updateDlStatus = st;
      if ($('#sheet-title').textContent === '关于群藏') openAboutSheet();
      if (!st.running) {
        state.downloadingUpdate = false;
        if ($('#sheet-title').textContent === '关于群藏') openAboutSheet();
        if (st.error) { toast('下载失败：' + st.error, 3400); return; }
        if (st.ready) {
          toast('下载完成，正在拉起系统安装器…', 2600);
          if (window.QQVaultBridge && window.QQVaultBridge.installUpdateApk) window.QQVaultBridge.installUpdateApk();
        }
        return;
      }
    }
  } catch (e) {
    state.downloadingUpdate = false;
    state.updateDlStatus = { error: e.message || String(e) };
    if ($('#sheet-title').textContent === '关于群藏') openAboutSheet();
    toast('下载失败：' + (e.message || e), 3200);
  }
}

async function doSync() {
  if (state.syncing) return;
  state.syncing = true; state.syncLog = '';
  const btn = $('#sync-btn'), st = $('#sync-status'), lg = $('#sync-log');
  if (btn) btn.disabled = true;
  if (st) st.textContent = '同步中…';
  if (lg) lg.classList.remove('hidden');
  showSyncIndicator('正在读取 QQ 数据库（root 只读）', '');
  try {
    const r = await apiPost('/api/sync', {});
    if (!r || r.started === false) {
      state.syncing = false; hideSyncIndicator();
      if (st) st.textContent = (r && r.error) || '无法同步';
      if (lg) lg.textContent = (r && r.error) || '';
      if (btn) btn.disabled = false;
      return;
    }
    await pollSync();
  } catch (e) {
    state.syncing = false; hideSyncIndicator(); if (st) st.textContent = '同步失败：' + (e.message || e); if (btn) btn.disabled = false;
  }
}
async function pollSync() {
  if (state._polling) return;
  state._polling = true;
  const st = $('#sync-status'), lg = $('#sync-log');
  try {
    for (let i = 0; i < 3600; i++) {
      const s = await apiGet('/api/status').catch(() => null);
      if (!s) break;
      if (lg && s.log) lg.textContent = Array.isArray(s.log) ? s.log.join('\n') : s.log;
      if (st) st.textContent = s.syncing ? (s.phase || '同步中…') : (s.error ? '同步失败：' + s.error : '同步完成');
      if (s.syncing) {
        const last = Array.isArray(s.log) && s.log.length ? String(s.log[s.log.length - 1]).replace(/^\[\d+ms\]\s*/, '') : '';
        showSyncIndicator(s.phase || '同步中…', last);
      }
      if (!s.syncing) {
        hideSyncIndicator(); state.syncing = false;
        if (s.error) toast('同步失败：' + s.error, 3000); else toast('同步完成');
        await reloadData(); if (!$('#sheet').classList.contains('hidden')) openSettings(); return;
      }
      await new Promise((r) => setTimeout(r, 700));
    }
    hideSyncIndicator(); state.syncing = false;
  } finally { state._polling = false; }
}

async function watchRunningSync() {
  if (!state._watchingTask) {
    apiGet('/api/task-status').then((ts) => {
      if (ts && ts.running && window.qqvaultWatchTask) window.qqvaultWatchTask();
    }).catch(() => {});
  }
  if (state._polling || state.syncing || state._discovering) return;
  try {
    const ds = await apiGet('/api/discover-status').catch(() => null);
    if (ds && ds.running) {
      startSyncFlow(true);
      return;
    }
    const s = await apiGet('/api/status');
    if (s && s.syncing) {
      state.syncing = true;
      const last = Array.isArray(s.log) && s.log.length ? String(s.log[s.log.length - 1]).replace(/^\[\d+ms\]\s*/, '') : '';
      showSyncIndicator(s.phase || '同步中…', last);
      await pollSync();
    }
  } catch (e) {}
}

function updateTaskModal(st) {
  const modal = $('#task-modal'); if (!modal) return;
  const titleEl = $('#task-title'), phaseEl = $('#task-phase'), barEl = $('#task-bar'), fillEl = $('#task-fill'), cntEl = $('#task-count'), bytesEl = $('#task-bytes');
  if (titleEl) titleEl.textContent = st.title || '正在处理…';
  if (phaseEl) phaseEl.textContent = st.phase || '准备中…';
  const total = Number(st.total || 0), done = Number(st.done || 0), bytes = Number(st.bytes || 0);
  if (total > 0) {
    const pct = Math.max(0, Math.min(100, Math.round((done / total) * 100)));
    if (barEl) barEl.classList.remove('indet');
    if (fillEl) fillEl.style.width = pct + '%';
    if (cntEl) cntEl.textContent = `${done} / ${total} (${pct}%)`;
  } else {
    if (barEl) barEl.classList.add('indet');
    if (fillEl) fillEl.style.width = '';
    if (cntEl) cntEl.textContent = done > 0 ? `已处理 ${done} 项` : '处理中…';
  }
  if (bytesEl) bytesEl.textContent = bytes > 0 ? fmtBytes(bytes) : '';
  modal.classList.remove('hidden');
}

function hideTaskModal() {
  const modal = $('#task-modal');
  if (modal) modal.classList.add('hidden');
}

window.qqvaultWatchTask = async function () {
  if (state._watchingTask) return;
  state._watchingTask = true;
  try {
    for (let i = 0; i < 7200; i++) {
      const st = await apiGet('/api/task-status').catch(() => null);
      if (!st) break;
      if (st.running) {
        updateTaskModal(st);
        await new Promise((r) => setTimeout(r, 200));
        continue;
      }
      if (st.total > 0 && !st.error) {
        updateTaskModal(Object.assign({}, st, { done: st.total, phase: st.summary || '完成' }));
        await new Promise((r) => setTimeout(r, 220));
      }
      hideTaskModal();
      if (st.error) toast(st.error, 4000);
      else if (st.summary) toast(st.summary, 3600);
      if (!st.error && (st.kind === 'cleanup' || st.kind === 'import')) {
        if (window.qqvaultReload) await window.qqvaultReload();
      }
      return;
    }
    hideTaskModal();
  } finally {
    state._watchingTask = false;
  }
};

async function reloadData() {
  try {
    const profs = await apiGet('/vault/profiles.json');
    state.profiles = profs.profiles || [];
    try { state.settings = await apiGet('/api/settings'); } catch (e) {}
    if (state.settings.theme) applyTheme(state.settings.theme, true);
    if (state.settings.darkMode != null) applyDarkMode(state.settings.darkMode, true);
    updateSyncUiState(false);
    const has = state.profiles.some((p) => String(p.uin) === String(state.active));
    const active = has ? state.active : (profs.active || (state.profiles[0] && state.profiles[0].uin));
    if (active) {
      await loadProfile(active);
      state._scrolledGid = null;
      render();
    } else {
      state.group = null; state.gid = null; state.images = []; state.videos = []; state.mediaItems = [];
      showEmptyState();
    }
  } catch (e) { toast('刷新失败: ' + (e.message || e)); }
}

function render() {
  if (!state.group) { $('#view').innerHTML = `<div class="empty">没有可显示的群聊</div>`; return; }
  updateFilterBanner();
  if (state.view === 'gallery') renderGallery();
  else if (state.view === 'members') renderMembers();
  else renderChat();
}

window.addEventListener('DOMContentLoaded', boot);

window.qqvaultMediaChanged = async function (action, md5) {
  try {
    if (state.active && state.gid) {
      const g = await apiGet(`/vault/profiles/${encodeURIComponent(state.active)}/groups/${encodeURIComponent(state.gid)}.json`);
      state.group = g;
      collectMedia();
      updateNavBadges();
    }
  } catch (e) {}
  const label = action === 'purge' ? '已永久删除（不再同步）' : '已删除（下次同步可能恢复）';
  $$('.seg-img-wrap').forEach((el) => {
    if ((el.dataset.img || '') === md5) {
      const d = document.createElement('div'); d.className = 'img-missing'; d.textContent = label;
      el.replaceWith(d);
    }
  });
  $$('.nested-inf-cell').forEach((cell) => {
    if ((cell.dataset.md5 || '') === md5) {
      const d = document.createElement('div'); d.className = 'gal-cell';
      d.style.cssText = 'display:flex;align-items:center;justify-content:center;font-size:11px;color:var(--muted)';
      d.textContent = '已删除';
      cell.replaceWith(d);
    }
  });
  if ($('#sheet').classList.contains('hidden') && $('#lightbox').classList.contains('hidden') && state.view === 'gallery') {
    const top = $('#view').scrollTop;
    renderGallery();
    $('#view').scrollTop = top;
    requestAnimationFrame(updateJumpBtn);
  }
};

window.qqvaultReload = async function () {
  try {
    await reloadData();
    if (!$('#sheet').classList.contains('hidden')) {
      const title = $('#sheet-title').textContent;
      if (title === '空间整理与忽略管理') openStorageSettings();
      else if (title === '设置') openSettings();
    }
  } catch (e) { toast('刷新失败: ' + (e.message || e)); }
};

window.addEventListener('error', function (e) {
  if (!state.settings || !state.settings.debugLog) return;
  try { fetch('/api/client-log', { method: 'POST', body: '[js error] ' + (e.message || '') + ' @ ' + (e.filename || '') + ':' + (e.lineno || 0) + ':' + (e.colno || 0) }).catch(function () {}); } catch (x) {}
});
window.addEventListener('unhandledrejection', function (e) {
  if (!state.settings || !state.settings.debugLog) return;
  try { const r = e.reason; fetch('/api/client-log', { method: 'POST', body: '[js rejection] ' + ((r && (r.stack || r.message)) || String(r)) }).catch(function () {}); } catch (x) {}
});
