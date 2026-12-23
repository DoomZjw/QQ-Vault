'use strict';
/* 群藏 Web UI — 被 App 的本地 HTTP 服务承载，也可由 scripts/dev_server.py 预览。
   数据来自 /vault/...（私密归档），设置/同步/导入导出走 /api/... 和 Android bridge。 */

const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => Array.from(r.querySelectorAll(s));
const state = {
  profiles: [], active: null, profile: null, index: null, group: null, gid: null,
  settings: {}, groups: {}, members: {}, membersByUid: {}, themes: [],
  view: 'chat', images: [], lbList: [], lbIdx: 0,
  gallerySender: 'all', galleryFavOnly: false, syncing: false, syncLog: '',
  lastGid: {},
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
const avatarUrl = (p) => p ? mediaUrl(p) : '';
const fmtTime = (ts) => { if (!ts) return ''; const d = new Date(ts * 1000); return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`; };
const fmtDate = (ts) => { if (!ts) return '未知日期'; const d = new Date(ts * 1000); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`; };
const fmtDateTime = (ts) => ts ? `${fmtDate(ts)} ${fmtTime(ts)}` : '未知时间';

function toast(msg, ms = 1800) {
  const t = $('#toast'); t.textContent = msg; t.classList.add('show');
  clearTimeout(toast._t); toast._t = setTimeout(() => t.classList.remove('show'), ms);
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

/* ---------------- overlay history: Android back gesture closes overlays ---------------- */
state.pushedDepth = state.pushedDepth || 0;
function overlayPush() { try { history.pushState({ qov: 1 }, ''); state.pushedDepth = (state.pushedDepth || 0) + 1; } catch (e) {} }
window.addEventListener('popstate', () => {
  if (state.pushedDepth > 0) state.pushedDepth--;
  if (!$('#lightbox').classList.contains('hidden')) { hideLightboxDirect(); return; }
  if (!$('#sheet').classList.contains('hidden')) hideSheetDirect();
});
function hideLightboxDirect() { $('#lightbox').classList.add('hidden'); $('#lb-img').src = ''; state.lbList = []; state.lbIdx = 0; }
function hideSheetDirect() { $('#sheet').classList.add('hidden'); }
function overlayClose() {
  const open = !$('#lightbox').classList.contains('hidden') || !$('#sheet').classList.contains('hidden');
  if (open && state.pushedDepth > 0) { try { history.back(); return; } catch (e) {} }
  hideLightboxDirect(); hideSheetDirect();
}

/* ---------------- jump to bottom ---------------- */
function updateJumpBtn() {
  const v = $('#view'), btn = $('#jump-bottom'); if (!v || !btn) return;
  const can = v.scrollHeight > v.clientHeight + 40;
  const atBottom = v.scrollTop + v.clientHeight >= v.scrollHeight - 80;
  btn.classList.toggle('hidden', !can || atBottom || !$('#lightbox').classList.contains('hidden') || !$('#sheet').classList.contains('hidden'));
}

/* ---------------- long press & media menu ---------------- */
let lpTimer = null, lpStart = null, lpFiredAt = 0;
function lpSuppressed() { return Date.now() - lpFiredAt < 700; }
function attachLongPress(el, infoProvider) {
  if (!el) return;
  const start = (x, y) => { lpStart = { x, y }; clearTimeout(lpTimer); lpTimer = setTimeout(() => { const info = typeof infoProvider === 'function' ? infoProvider() : infoProvider; if (info && info.md5) { lpFiredAt = Date.now(); openMediaMenu(info); } }, 520); };
  const move = (x, y) => { if (lpStart && (Math.abs(x - lpStart.x) > 12 || Math.abs(y - lpStart.y) > 12)) { clearTimeout(lpTimer); lpStart = null; } };
  const end = () => { clearTimeout(lpTimer); lpStart = null; };
  el.addEventListener('touchstart', (e) => { const t = e.touches[0]; start(t.clientX, t.clientY); }, { passive: true });
  el.addEventListener('touchmove', (e) => { const t = e.touches[0]; move(t.clientX, t.clientY); }, { passive: true });
  el.addEventListener('touchend', end, { passive: true });
  el.addEventListener('touchcancel', end, { passive: true });
  el.addEventListener('mousedown', (e) => { if (e.button === 0) start(e.clientX, e.clientY); });
  el.addEventListener('mousemove', (e) => move(e.clientX, e.clientY));
  el.addEventListener('mouseup', end);
  el.addEventListener('mouseleave', end);
  el.addEventListener('contextmenu', (e) => { e.preventDefault(); const info = typeof infoProvider === 'function' ? infoProvider() : infoProvider; if (info && info.md5) { lpFiredAt = Date.now(); openMediaMenu(info); } });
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
  const html = `<div class="set-group"><div class="hint" style="margin-bottom:6px">${esc(info.file ? info.file.split('/').pop() : info.md5)}</div>
    <button class="menu-btn primary" id="m-save">保存到相册</button>
    <button class="menu-btn" id="m-del">删除</button>
    <button class="menu-btn danger" id="m-purge">永久删除</button>
    <div class="hint">删除：从本机归档移除，之后同步可能恢复。永久删除：以后同步不再同步这张图（不影响 QQ 缓存）。</div></div>`;
  openSheet('图片操作', html);
  $('#m-save').addEventListener('click', () => { saveImageFile(info.file, info.md5); closeSheet(); });
  $('#m-del').addEventListener('click', () => {
    if (!mediaActionAvailable()) { toast('App 内可用'); return; }
    window.QQVaultBridge.mediaAction(uin, gid, info.md5, info.file || '', 'delete');
    toast('已从本机归档删除');
    closeSheet();
  });
  $('#m-purge').addEventListener('click', () => {
    const warn = `<div class="set-group"><div class="hint" style="color:#ff3b30;font-size:13px;line-height:1.7">永久删除这张图？<br>本机归档会移除它，并且之后每次同步都不会再同步这张图。QQ 自己的缓存不受影响。</div>
      <button class="menu-btn danger" id="m-purge-yes">永久删除</button>
      <button class="menu-btn" id="m-purge-no">取消</button></div>`;
    $('#sheet-title').textContent = '永久删除';
    $('#sheet-body').innerHTML = warn;
    $('#m-purge-no').addEventListener('click', closeSheet);
    $('#m-purge-yes').addEventListener('click', () => {
      if (!mediaActionAvailable()) { toast('App 内可用'); return; }
      window.QQVaultBridge.mediaAction(uin, gid, info.md5, info.file || '', 'purge');
      toast('已永久删除，之后不再同步这张图');
      closeSheet();
    });
  });
}

/* ---------------- group selection before first sync ---------------- */
async function startSyncFlow(forcePick) {
  if (state.syncing) return;
  let disc = null;
  try { disc = await apiPost('/api/discover-groups', {}); } catch (e) { disc = null; }
  if (!disc || !disc.ok) {
    if (disc && disc.error) toast('读取群列表失败: ' + disc.error, 3000);
    else toast('读取群列表失败（网页预览模式不支持）', 3000);
    return;
  }
  const uin = disc.uin; const groups = disc.groups || [];
  let sel = disc.selected;
  if (!sel && state.settings.selectedGroups && state.settings.selectedGroups[uin]) sel = state.settings.selectedGroups[uin];
  if (!forcePick && sel && sel.length) { doSync(); return; }
  showGroupChooser(uin, groups, sel || []);
}
function showGroupChooser(uin, groups, preselected) {
  const pre = new Set((preselected || []).map(String));
  const all = preselected && preselected.length ? pre : new Set((groups || []).map((g) => String(g.id)));
  let html = `<div class="hint" style="margin-bottom:8px">选择要读取/镜像的群（可多选），不需要的群不会被归档。以后可在设置里重新选择。</div><div class="set-group">`;
  for (const g of groups || []) {
    html += `<label class="list-item"><input type="checkbox" class="grp-cb" value="${escAttr(g.id)}" ${all.has(String(g.id)) ? 'checked' : ''} style="width:18px;height:18px"><span class="t"><b>${esc(g.name || g.id)}</b><small>${esc(g.id)} · ${g.messageCount || 0} 条 · ${g.memberCount || 0} 人</small></span></label>`;
  }
  html += `</div><div style="display:flex;gap:10px;margin-top:10px"><button class="btn secondary" id="grp-all" style="flex:1">全选</button><button class="btn" id="grp-ok" style="flex:1">确定并同步</button></div>`;
  openSheet('选择要读取的群', html);
  $('#grp-all').addEventListener('click', () => $$('.grp-cb', $('#sheet-body')).forEach((c) => { c.checked = true; }));
  $('#grp-ok').addEventListener('click', async () => {
    const gids = $$('.grp-cb', $('#sheet-body')).filter((c) => c.checked).map((c) => c.value);
    if (!gids.length) { toast('至少选择一个群'); return; }
    const r = await apiPost('/api/select-groups', { uin, gids });
    if (!r || !r.ok) { toast('保存选择失败: ' + ((r && r.error) || '')); return; }
    state.settings.selectedGroups = Object.assign({}, state.settings.selectedGroups || {}, { [uin]: gids });
    closeSheet();
    doSync();
  });
}

function frameSrc(si) {
  if (!si) return '';
  if (si.frame) return avatarUrl(si.frame);
  if (si.uin) return avatarUrl(`avatars/frame_${si.uin}.png`);
  return '';
}

function avatarHtml(path, name, size = 'sm', extra = '') {
  const url = path ? avatarUrl(path) : '';
  return `<span class="avatar-wrap ${size}" ${extra}><span class="avatar-init">${esc(initial(name))}</span>${url ? `<img class="avatar" src="${escAttr(url)}" alt="" onerror="this.remove()">` : ''}</span>`;
}

/* ---------------- boot ---------------- */
async function boot() {
  try {
    const profs = await apiGet('/vault/profiles.json');
    state.profiles = profs.profiles || [];
    try { state.settings = await apiGet('/api/settings'); } catch (e) { state.settings = await apiGet('/vault/settings.json').catch(() => ({})); }
    try { const th = await apiGet('/themes/index.json'); state.themes = th.themes || th || []; } catch (e) { state.themes = [{ id: 'qq', name: 'QQ 风格', file: 'qq.css' }]; }
    const saved = LS.get('ui', {});
    state.view = saved.view || state.settings.view || 'chat';
    state.lastGid = saved.groups || {};
    if (state.settings.theme) applyTheme(state.settings.theme, true);
    bindGlobal();
    document.body.dataset.view = state.view;
    updateViewToggle();
    const want = profs.active || (state.profiles[0] && state.profiles[0].uin);
    if (want) { await loadProfile(want); render(); }
    else showEmptyState();
  } catch (e) {
    $('#view').innerHTML = `<div class="empty">加载失败：${esc(e.message || e)}<br><br>${esc(location.href)}</div>`;
  }
}

function showEmptyState() {
  $('#profile-name').textContent = '还没有归档';
  $('#profile-uin').textContent = '';
  $('#group-name').textContent = '—';
  $('#group-meta').textContent = '';
  const paw = $('#profile-avatar-wrap'); if (paw) paw.outerHTML = avatarHtml('', '?', 'sm').replace('class="avatar-wrap sm"', 'class="avatar-wrap sm" id="profile-avatar-wrap"');
  const gaw = $('#group-avatar-wrap'); if (gaw) gaw.outerHTML = avatarHtml('', '群', 'sm').replace('class="avatar-wrap sm"', 'class="avatar-wrap sm" id="group-avatar-wrap"');
  const v = $('#view');
  v.innerHTML = `<div class="empty">还没有同步过 QQ 群聊<br><br><button class="btn" id="empty-sync">选择群并同步</button><div class="hint" style="margin-top:14px">首次同步会先列出群让你选择，然后请求 root 权限（SukiSU 弹窗里允许并记住）</div></div>`;
  const b = $('#empty-sync'); if (b) b.addEventListener('click', () => startSyncFlow());
}

function bindGlobal() {
  $('#view-toggle').addEventListener('click', () => setView(state.view === 'chat' ? 'gallery' : 'chat'));
  $('#settings-btn').addEventListener('click', openSettings);
  $('#profile-btn').addEventListener('click', openProfileSheet);
  $('#group-btn').addEventListener('click', openGroupSheet);
  $('#sheet').addEventListener('click', (e) => { if (e.target.id === 'sheet') closeSheet(); });
  $('.sheet-close').addEventListener('click', closeSheet);
  $('#lb-close').addEventListener('click', closeLightbox);
  $('#lb-prev').addEventListener('click', () => stepLightbox(-1));
  $('#lb-next').addEventListener('click', () => stepLightbox(1));
  $('#lb-fav').addEventListener('click', toggleFav);
  $('#lb-save').addEventListener('click', () => { const img = state.lbList[state.lbIdx]; if (img) saveImageFile(img.file, img.md5); });
  const view = $('#view');
  view.addEventListener('scroll', () => {
    const atBottom = view.scrollTop + view.clientHeight >= view.scrollHeight - 80;
    if (!state._programmaticScroll) state._stickBottom = atBottom;
    updateJumpBtn();
  });
  view.addEventListener('load', () => { if (state._stickBottom) view.scrollTop = view.scrollHeight; updateJumpBtn(); }, true);
  $('#jump-bottom').addEventListener('click', () => { state._stickBottom = true; view.scrollTo({ top: view.scrollHeight, behavior: 'smooth' }); updateJumpBtn(); });
  view.addEventListener('click', (e) => {
    const a = e.target.closest ? e.target.closest('a.ext-link') : null;
    if (!a) return;
    e.preventDefault();
    const u = a.getAttribute('href');
    if (window.QQVaultBridge && window.QQVaultBridge.openExternal) window.QQVaultBridge.openExternal(u);
    else { try { window.open(u, '_blank', 'noopener'); } catch (err) {} }
  });
  let lbTX = 0, lbTY = 0, lbMoved = false;
  const lb = $('#lightbox');
  lb.addEventListener('touchstart', (e) => { const t = e.changedTouches[0]; lbTX = t.clientX; lbTY = t.clientY; lbMoved = false; }, { passive: true });
  lb.addEventListener('touchmove', (e) => { const t = e.changedTouches[0]; if (Math.abs(t.clientX - lbTX) > 12 || Math.abs(t.clientY - lbTY) > 12) lbMoved = true; }, { passive: true });
  lb.addEventListener('touchend', (e) => { if (!lbMoved) return; const t = e.changedTouches[0]; const dx = t.clientX - lbTX, dy = t.clientY - lbTY; if (Math.abs(dx) > 45 && Math.abs(dx) > Math.abs(dy) * 1.2) stepLightbox(dx < 0 ? 1 : -1); }, { passive: true });
  attachLongPress($('#lb-img'), () => { const im = state.lbList[state.lbIdx]; return im ? { md5: im.md5, file: im.file } : null; });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') { if (!$('#lightbox').classList.contains('hidden')) closeLightbox(); else closeSheet(); }
    if (e.key === 'ArrowLeft') stepLightbox(-1);
    if (e.key === 'ArrowRight') stepLightbox(1);
  });
}

function updateViewToggle() {
  $('#view-toggle').textContent = state.view === 'chat' ? '图墙' : '聊天';
  document.body.dataset.view = state.view;
}
function setView(v) {
  state.view = v; state._stickBottom = false; updateViewToggle();
  LS.set('ui', { view: v, groups: state.lastGid });
  saveSettings({ view: v });
  $('#view').scrollTop = 0;
  render();
  requestAnimationFrame(updateJumpBtn);
}

/* ---------------- data ---------------- */
async function loadProfile(uin) {
  state.active = String(uin); state.profile = null; state.index = null; state.groups = {};
  state.index = await apiGet(`/vault/profiles/${encodeURIComponent(uin)}/index.json`);
  state.profile = state.profiles.find((p) => String(p.uin) === String(uin)) || { uin: state.index.uin, nickname: state.index.nickname };
  $('#profile-name').textContent = state.profile.nickname || state.index.nickname || state.profile.uin;
  $('#profile-uin').textContent = state.profile.uin || state.index.uin || '';
  const pav = state.profile.avatar || state.index.avatar || `avatars/${state.active}.jpg`;
  const pw = $('#profile-avatar-wrap'); pw.outerHTML = avatarHtml(pav, state.profile.nickname || state.profile.uin, 'sm').replace('class="avatar-wrap sm"', 'class="avatar-wrap sm" id="profile-avatar-wrap"');
  state.groups = {};
  (state.index.groups || []).forEach((g) => { state.groups[String(g.id)] = g; });
  const groups = state.index.groups || [];
  const want = state.lastGid[state.active] || (groups[0] && String(groups[0].id));
  if (want && state.groups[want]) await loadGroup(want);
  else { state.group = null; state.gid = null; state.members = {}; state.images = []; }
  LS.set('ui', { view: state.view, groups: Object.assign({}, state.lastGid, state.active ? { [state.active]: state.gid } : {}) });
}

async function loadGroup(gid) {
  state.gid = String(gid);
  state.group = await apiGet(`/vault/profiles/${encodeURIComponent(state.active)}/groups/${encodeURIComponent(gid)}.json`);
  state.members = {}; state.membersByUid = {}; state.membersByName = {};
  for (const m of state.group.members || []) {
    state.members[String(m.uin)] = m;
    if (m.uid) state.membersByUid[m.uid] = m;
    if (m.name) state.membersByName[m.name] = m;
  }
  state.images = collectImages();
  const g = state.groups[state.gid] || state.group;
  $('#group-name').textContent = g.name || state.group.name || state.gid;
  $('#group-meta').textContent = `${(state.group.members || []).length} 人 · ${(state.group.messages || []).length} 条`;
  const gav = g.avatar || (state.group.name ? `avatars/group_${state.gid}.jpg` : '');
  const gw = $('#group-avatar-wrap'); gw.outerHTML = avatarHtml(gav, g.name || state.gid, 'sm').replace('class="avatar-wrap sm"', 'class="avatar-wrap sm" id="group-avatar-wrap"');
  state.lastGid[state.active] = state.gid;
  LS.set('ui', { view: state.view, groups: state.lastGid });
}

function senderInfo(msg) {
  const m = state.members[String(msg.sender.uin)] || state.membersByUid[msg.sender.uid] || {};
  return {
    uin: msg.sender.uin, uid: msg.sender.uid,
    name: m.card || m.name || msg.sender.name || (msg.sender.uin ? String(msg.sender.uin) : '未知'),
    role: m.role || '', avatar: m.avatar || (msg.sender.uin ? `avatars/${msg.sender.uin}.jpg` : ''), frame: m.frame || msg.sender.frame || '',
  };
}

function collectImages() {
  const out = [];
  const walk = (segs, senderName, ts, msgId) => {
    for (const s of segs || []) {
      if (s.k === 'image') out.push({ md5: s.md5, file: s.file, name: s.name, status: s.status, sender: senderName, ts, msgId, caption: `${senderName} · ${fmtDateTime(ts)}` });
      if (s.k === 'forward') for (const it of s.items || []) walk(it.segments, it.sender && it.sender.name ? it.sender.name : (state.members[String(it.sender && it.sender.uin)] || {}).name || 'QQ用户', it.ts, it.id);
    }
  };
  for (const msg of state.group.messages || []) walk(msg.segments, senderInfo(msg).name, msg.ts, msg.id);
  return out.filter((x) => x.status === 'ok' && x.file);
}

/* ---------------- chat render ---------------- */
function linkify(text) {
  return esc(text).replace(/(https?:\/\/[^\s<]+)/g, (u) => `<a class="ext-link" href="${u}">${u}</a>`).replace(/\n/g, '<br>');
}

function segHtml(s, msg) {
  switch (s.k) {
    case 'text': return `<div class="seg text">${linkify(s.text || '')}</div>`;
    case 'image': {
      if (s.status === 'deleted') return `<div class="img-missing">${s.permanent ? '已永久删除（不再同步）' : '已删除（下次同步可能恢复）'}</div>`;
      if (s.status === 'ok' && s.file) {
        return `<span class="seg-img-wrap" data-img="${escAttr(s.md5 || '')}" data-file="${escAttr(s.file)}" data-ts="${msg && msg.ts || 0}">
          <img class="seg-img" loading="lazy" src="${escAttr(mediaUrl(s.file))}" alt="图片" onerror="this.parentElement.classList.add('broken');this.remove()">
          ${['raw','img','thumb'].includes(s.quality) ? `<span class="q">${esc(s.quality)}</span>` : ''}</span>`;
      }
      return `<div class="img-missing">图片未缓存<small>先在 QQ 里点开加载一次再同步；也可能已过期</small></div>`;
    }
    case 'forward': {
      const preview = (s.preview || []).slice(0, 4).map((t) => `<div>${esc(t)}</div>`).join('') || `<div>${esc(s.summary || '查看聊天记录')}</div>`;
      return `<button class="fwd-card" data-fwd="${escAttr(s.resid || '')}" data-ts="${msg && msg.ts || 0}">
        <div class="fwd-title">${esc(s.title || '[聊天记录]')}</div>
        <div class="fwd-preview">${preview}</div>
        <div class="fwd-summary">${esc(s.summary || (s.items && s.items.length ? `查看${s.items.length}条转发消息` : '查看'))} ›</div></button>`;
    }
    case 'reply':
      return `<div class="reply-quote">${esc(s.summary || (s.seq ? `回复 #${s.seq}` : '回复'))}</div>`;
    case 'video': {
      if (s.file && s.status === 'ok') return `<div class="seg"><video class="seg-img" controls preload="metadata" src="${escAttr(mediaUrl(s.file))}"></video></div>`;
      return `<div class="placeholder-card">视频${s.duration ? ` · ${Math.round(s.duration / 1000)}s` : ''}${s.name ? ` · ${esc(s.name)}` : ''}（已预留，暂未归档）</div>`;
    }
    case 'file': return `<div class="placeholder-card">文件 · ${esc(s.name || '未命名')}${s.size ? ` · ${(s.size / 1024).toFixed(0)} KB` : ''}（已预留）</div>`;
    case 'face': return `<div class="seg">[表情${s.text ? ' ' + esc(s.text) : ''}${s.id ? ' #' + esc(s.id) : ''}]</div>`;
    case 'system': return `<div class="placeholder-card">${esc(s.text || '系统消息')}</div>`;
    case 'voice': return `<div class="placeholder-card">语音（已预留）</div>`;
    case 'sticker': return `<div class="placeholder-card">表情包（已预留）</div>`;
    case 'redpacket': return `<div class="placeholder-card">红包/钱包消息（已预留）</div>`;
    default: return `<div class="placeholder-card">其他消息类型${s.rawType != null ? ' #' + esc(s.rawType) : ''}（已预留）</div>`;
  }
}

function segsHtml(segs, msg) {
  return (segs || []).map((s) => segHtml(s, msg)).join('');
}

function roleTag(role) {
  return role === 'owner' ? '<span class="role-tag">群主</span>' : role === 'admin' ? '<span class="role-tag">管理员</span>' : '';
}

function messageHtml(msg) {
  const si = senderInfo(msg);
  const isMe = !!msg.self;
  const segs = msg.segments || [];
  const hasText = segs.length > 0;
  const body = hasText ? segsHtml(segs, msg) : `<div class="placeholder-card">${msg.recalled ? '消息已撤回/已删除' : '空白消息'}</div>`;
  const fwdBtn = '';
  return `<div class="msg ${isMe ? 'me' : ''}" data-mid="${escAttr(msg.id)}">
    <div class="msg-avatar-wrap">${avatarHtml(si.avatar, si.name, 'md')}${frameSrc(si) ? `<img class="avatar-frame" src="${escAttr(frameSrc(si))}" alt="" onerror="this.remove()">` : ''}</div>
    <div class="msg-main">
      ${isMe ? '' : `<div class="msg-name">${esc(si.name)} ${roleTag(si.role)}</div>`}
      <div class="bubble">${body}</div>
      <div class="msg-tag">${fmtTime(msg.ts)}${msg.recalled ? ' · 已撤回' : ''}${msg.replySeq ? ` · 回复 #${esc(msg.replySeq)}` : ''}</div>
    </div></div>`;
}

function renderChat() {
  const view = $('#view');
  const msgs = (state.group && state.group.messages) || [];
  if (!msgs.length) { view.innerHTML = `<div class="empty">这个群还没有消息</div>`; return; }
  let html = '<div class="chat">';
  let lastDate = '';
  for (const msg of msgs) {
    const d = fmtDate(msg.ts);
    if (d !== lastDate) { lastDate = d; html += `<div class="date-sep"><span>${esc(d)}</span></div>`; }
    html += messageHtml(msg);
  }
  html += '</div>';
  view.innerHTML = html;
  bindChatEvents(view);
  requestAnimationFrame(updateJumpBtn);
  // scroll to bottom on first load
  if (!state._scrolledGid || state._scrolledGid !== state.gid) { state._scrolledGid = state.gid; state._stickBottom = true; requestAnimationFrame(() => { view.scrollTop = view.scrollHeight; updateJumpBtn(); }); }
}

function bindChatEvents(root) {
  $$('.seg-img-wrap', root).forEach((el) => {
    attachLongPress(el, () => ({ md5: el.dataset.img, file: el.dataset.file }));
    el.addEventListener('click', () => {
      if (lpSuppressed()) return;
      const file = el.dataset.file;
      const fwd = el.closest('.fwd-body');
      const list = fwd ? imagesFromNode(fwd) : state.images.map((i) => ({ file: i.file, caption: i.caption, md5: i.md5 }));
      let idx = list.findIndex((x) => x.file === file);
      if (idx < 0) { list.push({ file, caption: '', md5: el.dataset.img }); idx = list.length - 1; }
      openLightbox(list, idx);
    });
  });
  $$('.fwd-card', root).forEach((el) => el.addEventListener('click', () => {
    const fwd = el.closest('.msg');
    const msgId = fwd && fwd.dataset.mid;
    const msg = (state.group.messages || []).find((m) => String(m.id) === String(msgId));
    let seg = null;
    if (msg) for (const s of msg.segments || []) if (s.k === 'forward') { seg = s; break; }
    if (seg) openForward(seg, msg);
  }));
}

function imagesFromNode(node) {
  return $$('.seg-img-wrap', node).map((el) => ({ file: el.dataset.file, caption: '' }));
}

/* ---------------- forward sheet ---------------- */
function openForward(seg, msg) {
  const items = seg.items || [];
  const images = [];
  const walkImgs = (segs) => { for (const s of segs || []) { if (s.k === 'image' && s.file && s.status === 'ok') images.push({ file: s.file, caption: '', md5: s.md5 }); if (s.k === 'forward') for (const it of s.items || []) walkImgs(it.segments); } };
  walkImgs([seg]);
  let html = `<div class="fwd-sheet">
    <div class="fwd-head"><div class="title">${esc(seg.title || '聊天记录')}</div><div class="sub">${esc(seg.source || '')}${seg.summary ? ' · ' + esc(seg.summary) : ''}</div></div>`;
  if (!items.length) {
    html += `<div class="fwd-preview" style="padding:0 8px">${(seg.preview || []).map((t) => `<div style="white-space:normal;padding:3px 0">${esc(t)}</div>`).join('') || '<div class="hint">这条转发在本地没有可还原的明细（旧版转发或未缓存）。</div>'}</div>`;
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
        ${avatarHtml(avatar, name, 'sm')}${fsrc ? `<img class="avatar-frame" src="${escAttr(fsrc)}" alt="" onerror="this.remove()">` : ''}
        <div class="msg-main"><div class="msg-name">${esc(name)} <span class="msg-tag">${esc(fmtTime(it.ts))}</span></div>
        <div class="bubble">${body}</div></div></div>`;
    }
  }
  html += '</div>';
  openSheet('聊天记录', html, 'fwd-sheet');
  const body = $('#sheet-body');
  $$('.seg-img-wrap', body).forEach((el) => {
    attachLongPress(el, () => ({ md5: el.dataset.img, file: el.dataset.file }));
    el.addEventListener('click', () => {
      if (lpSuppressed()) return;
      const file = el.dataset.file;
      let idx = images.findIndex((x) => x.file === file);
      if (idx < 0) { images.push({ file, caption: '', md5: el.dataset.img }); idx = images.length - 1; }
      openLightbox(images, idx);
    });
  });
  $$('.fwd-card', body).forEach((el) => el.addEventListener('click', () => {
    // nested forward: find segment with matching resid
    const resid = el.dataset.fwd;
    let found = null;
    const findSeg = (segs) => { for (const s of segs || []) { if (s.k === 'forward' && (s.resid || '') === resid) { found = s; return; } if (s.k === 'forward') for (const it of s.items || []) findSeg(it.segments); } };
    findSeg(items.map((it) => it.segments));
    if (found) openForward(found);
    else toast('嵌套转发暂无可还原明细');
  }));
}

/* ---------------- gallery ---------------- */
function favKey(img) { return `${state.active}:${state.gid}:${img.md5 || img.file}`; }
function favSet() { return new Set(LS.get('favs', [])); }
function isFav(img) { return favSet().has(favKey(img)); }
function toggleFav() {
  const img = state.lbList[state.lbIdx]; if (!img) return;
  const set = favSet(); const k = favKey(img);
  if (set.has(k)) set.delete(k); else set.add(k);
  LS.set('favs', Array.from(set));
  updateLbFav(); render();
}
function updateLbFav() {
  const img = state.lbList[state.lbIdx]; const b = $('#lb-fav');
  b.textContent = img && isFav(img) ? '★ 已收藏' : '☆ 收藏';
}

function groupImages(list) {
  const map = new Map();
  for (const img of list) { const k = img.md5 || img.file; if (!map.has(k)) map.set(k, []); map.get(k).push(img); }
  return Array.from(map.values());
}

function renderGallery() {
  const view = $('#view');
  const cats = {};
  for (const img of state.images) { const k = img.sender; cats[k] = (cats[k] || 0) + 1; }
  const favs = favSet();
  const flat = state.images.filter((i) => {
    if (state.gallerySender !== 'all' && i.sender !== state.gallerySender) return false;
    if (state.galleryFavOnly && !favs.has(favKey(i))) return false;
    return true;
  });
  const groups = groupImages(flat);
  const chips = [`<button class="chip ${state.gallerySender === 'all' ? 'active' : ''}" data-sender="all">全部 ${state.images.length}</button>`]
    .concat(Object.keys(cats).map((s) => `<button class="chip ${state.gallerySender === s ? 'active' : ''}" data-sender="${escAttr(s)}">${esc(s || '其他')} ${cats[s]}</button>`))
    .concat(`<button class="chip ${state.galleryFavOnly ? 'active' : ''}" data-favonly="1">★ 收藏</button>`);
  let html = `<div class="gallery"><div class="gal-head"><span class="gal-title">共 ${groups.length} 组 · ${flat.length} 张</span>${chips.join('')}</div><div class="gal-grid">`;
  groups.forEach((g, i) => {
    const img = g[0]; const count = g.length;
    html += `<button class="gal-cell" data-idx="${i}" data-md5="${escAttr(img.md5 || '')}" data-file="${escAttr(img.file || '')}"><img loading="lazy" src="${escAttr(mediaUrl(img.file))}" alt="" onerror="this.remove();this.parentElement.insertAdjacentHTML('beforeend','<span class=&quot;missing-txt&quot;>加载失败</span>')">
      ${favs.has(favKey(img)) ? '<span class="fav-mark">★</span>' : ''}<span class="date-tag">${esc(fmtDate(img.ts).slice(5))}</span>${count > 1 ? `<span class="stack-badge">${count}</span>` : ''}</button>`;
  });
  html += '</div></div>';
  if (!groups.length) html = `<div class="empty">没有可显示的图片</div>`;
  view.innerHTML = html;
  $$('.chip', view).forEach((c) => c.addEventListener('click', () => {
    if (c.dataset.sender != null) { state.gallerySender = c.dataset.sender; state.galleryFavOnly = false; }
    else if (c.dataset.favonly) { state.galleryFavOnly = !state.galleryFavOnly; if (state.galleryFavOnly) state.gallerySender = 'all'; }
    renderGallery();
  }));
  const lbList = groups.map((g) => ({ file: g[0].file, md5: g[0].md5, caption: g[0].caption + (g.length > 1 ? ` · 重复 ${g.length} 次` : ''), ts: g[0].ts }));
  $$('.gal-cell', view).forEach((cell) => {
    const i = parseInt(cell.dataset.idx, 10);
    attachLongPress(cell, () => ({ md5: cell.dataset.md5, file: cell.dataset.file }));
    cell.addEventListener('click', () => { if (lpSuppressed()) return; openLightbox(lbList, i); });
  });
  requestAnimationFrame(updateJumpBtn);
}

/* ---------------- lightbox ---------------- */
function openLightbox(list, idx) {
  state.lbList = list; state.lbIdx = idx || 0;
  const lb = $('#lightbox'); const wasHidden = lb.classList.contains('hidden');
  lb.classList.remove('hidden');
  showLb();
  if (wasHidden) overlayPush();
}
function showLb() {
  const img = state.lbList[state.lbIdx]; if (!img) return;
  $('#lb-img').src = mediaUrl(img.file);
  $('#lb-caption').textContent = img.caption || '';
  updateLbFav();
  $('#lb-prev').style.display = state.lbList.length > 1 ? '' : 'none';
  $('#lb-next').style.display = state.lbList.length > 1 ? '' : 'none';
}
function stepLightbox(d) {
  if ($('#lightbox').classList.contains('hidden') || !state.lbList.length) return;
  state.lbIdx = (state.lbIdx + d + state.lbList.length) % state.lbList.length; showLb();
}
function closeLightbox() { overlayClose(); }

/* ---------------- sheets ---------------- */
function openSheet(title, html, cls) {
  $('#sheet-title').textContent = title;
  $('#sheet-body').innerHTML = html;
  $('#sheet-body').className = 'sheet-body' + (cls ? ' ' + cls : '');
  const wasHidden = $('#sheet').classList.contains('hidden');
  $('#sheet').classList.remove('hidden');
  if (wasHidden) overlayPush();
}
function closeSheet() { overlayClose(); }

let FWD_LIST = [];
function openProfileSheet() {
  let html = '<div class="set-group"><h4>账号</h4>';
  for (const p of state.profiles) {
    const on = String(p.uin) === String(state.active);
    html += `<button class="list-item" data-uin="${escAttr(p.uin)}">${avatarHtml(p.avatar, p.nickname || p.uin, 'md')}<span class="t"><b>${esc(p.nickname || p.uin)}</b><small>${esc(p.uin)}</small></span>${on ? '<span class="check">✓</span>' : ''}</button>`;
  }
  html += '</div><div class="hint">在设置里可以导入别的账号的归档包，导入后会出现在这里。</div>';
  openSheet('切换账号', html);
  $$('#sheet-body .list-item').forEach((b) => b.addEventListener('click', async () => { closeSheet(); await loadProfile(b.dataset.uin); render(); }));
}
function openGroupSheet() {
  let html = '<div class="set-group"><h4>群聊</h4>';
  for (const g of (state.index.groups || [])) {
    const on = String(g.id) === String(state.gid);
    html += `<button class="list-item" data-gid="${escAttr(g.id)}">${avatarHtml(g.avatar, g.name, 'md')}<span class="t"><b>${esc(g.name || g.id)}</b><small>${esc(g.id)} · ${g.messageCount || 0} 条 · ${g.images || 0} 图</small></span>${on ? '<span class="check">✓</span>' : ''}</button>`;
  }
  html += '</div>';
  openSheet('切换群聊', html);
  $$('#sheet-body .list-item').forEach((b) => b.addEventListener('click', async () => { closeSheet(); await loadGroup(b.dataset.gid); state._scrolledGid = null; render(); }));
}

/* ---------------- settings ---------------- */
function applyTheme(id, silent) {
  const t = state.themes.find((x) => x.id === id) || state.themes[0];
  if (!t) return;
  $('#theme-css').href = 'themes/' + t.file;
  state.settings.theme = t.id;
  if (!silent) saveSettings({ theme: t.id });
}
async function saveSettings(patch) {
  Object.assign(state.settings, patch || {});
  try { await apiPost('/api/settings', patch || {}); } catch (e) {}
}

function openSettings() {
  const s = state.settings;
  const sync = state.syncing ? '同步中…' : (s.lastSyncAt ? `上次同步 ${new Date(s.lastSyncAt * 1000).toLocaleString()}` : '尚未同步');
  let html = `
  <div class="set-group"><h4>同步</h4>
    <div class="set-row"><div><div>立即同步</div><div class="desc" id="sync-status">${esc(sync)}</div></div><button class="btn" id="sync-btn" ${state.syncing ? 'disabled' : ''}>同步</button></div>
    <div class="set-row"><div><div>选择要读取的群</div><div class="desc">首次同步会先询问；这里可重新选择</div></div><button class="btn secondary" id="pick-groups">选群</button></div>
    <div class="set-row"><div><div>自动同步</div><div class="desc">按下面间隔在后台更新</div></div><div class="switch ${s.autoSync ? 'on' : ''}" data-toggle="autoSync"></div></div>
    <div class="set-row"><div><div>自动同步间隔</div></div><select id="sync-interval">
      ${[15, 30, 60, 180, 360].map((n) => `<option value="${n}" ${Number(s.autoSyncIntervalMin || 30) === n ? 'selected' : ''}>${n >= 60 ? (n / 60) + ' 小时' : n + ' 分钟'}</option>`).join('')}
    </select></div>
    <div class="set-row"><div><div>同步撤回</div><div class="desc">源库里消失的消息在本机标记为“已撤回”；关闭则保留</div></div><div class="switch ${s.syncRetractions ? 'on' : ''}" data-toggle="syncRetractions"></div></div>
    <div class="set-row"><div><div>实验性：跨账号同群补齐</div><div class="desc">同群号不同账号之间自动合并缺失消息，并从其他账号归档补齐图片</div></div><div class="switch ${s.experimentalCrossSync !== false ? 'on' : ''}" data-toggle="experimentalCrossSync"></div></div>
    <div class="set-row"><div><div>实验性：反向补 QQ 缓存</div><div class="desc">把归档图片写回 QQ 缓存目录（只补缺失、不删）；QQ 可能不认，默认关</div></div><div class="switch ${s.experimentalReverseCache ? 'on' : ''}" data-toggle="experimentalReverseCache"></div></div>
    <div class="log hidden" id="sync-log"></div>
  </div>
  <div class="set-group"><h4>外观主题</h4>
    ${state.themes.map((t) => `<button class="theme-item" data-theme="${escAttr(t.id)}"><span>${esc(t.name || t.id)}</span>${s.theme === t.id || (!s.theme && t.id === 'qq') ? '<span class="check">✓</span>' : ''}</button>`).join('')}
    <div class="hint" style="margin-top:8px">想加新样式：在 themes/ 里放一个 CSS（只覆盖 :root 变量和少量类），再在 themes/index.json 里加一项即可。</div>
  </div>
  <div class="set-group"><h4>数据</h4>
    <div class="set-row"><div><div>导出当前群</div><div class="desc">图片 + 聊天记录打包为 .zip，顺序和时间不变</div></div><button class="btn secondary" id="export-btn" ${state.gid ? '' : 'disabled'}>导出</button></div>
    <div class="set-row"><div><div>导入归档包</div><div class="desc">可导入其他账号或备份的 .zip</div></div><button class="btn secondary" id="import-btn">导入</button></div>
    <div class="hint">账号 ${esc(state.active || '')} · 群 ${esc(state.gid || '')} · 消息 ${(state.group && state.group.messages || []).length} 条 · 图片 ${state.images.length} 张<br>图片与记录只保存在 App 私有目录，相册里不会出现。</div>
  </div>
  <div class="set-group"><h4>关于/扩展</h4>
    <div class="hint">合并转发已内嵌显示；视频、语音、文件、表情包在数据与代码里留了位置（占位），之后可直接接入。头像框字段已预留（frame），目前头像按 QQ 号在线获取缓存。</div>
  </div>`;
  openSheet('设置', html);
  const body = $('#sheet-body');
  $('#sync-btn', body).addEventListener('click', () => startSyncFlow());
  $('#pick-groups', body).addEventListener('click', () => startSyncFlow(true));
  $$('[data-toggle]', body).forEach((el) => el.addEventListener('click', () => {
    const key = el.dataset.toggle; el.classList.toggle('on'); saveSettings({ [key]: el.classList.contains('on') });
  }));
  $('#sync-interval', body).addEventListener('change', (e) => saveSettings({ autoSyncIntervalMin: parseInt(e.target.value, 10) }));
  $$('[data-theme]', body).forEach((el) => el.addEventListener('click', () => { applyTheme(el.dataset.theme); openSettings(); toast('已切换主题'); }));
  $('#export-btn', body).addEventListener('click', () => {
    if (window.QQVaultBridge && window.QQVaultBridge.exportGroup) window.QQVaultBridge.exportGroup(state.active, state.gid);
    else toast('导出功能在 App 内可用（网页预览不支持）');
  });
  $('#import-btn', body).addEventListener('click', () => {
    if (window.QQVaultBridge && window.QQVaultBridge.importArchive) window.QQVaultBridge.importArchive();
    else toast('导入功能在 App 内可用（网页预览不支持）');
  });
}

async function doSync() {
  if (state.syncing) return;
  state.syncing = true; state.syncLog = '';
  const btn = $('#sync-btn'), st = $('#sync-status'), lg = $('#sync-log');
  if (btn) btn.disabled = true;
  if (st) st.textContent = '同步中…';
  if (lg) lg.classList.remove('hidden');
  try {
    const r = await apiPost('/api/sync', {});
    if (!r || r.started === false) {
      state.syncing = false;
      if (st) st.textContent = (r && r.error) || '无法同步';
      if (lg) lg.textContent = (r && r.error) || '';
      if (btn) btn.disabled = false;
      return;
    }
    await pollSync();
  } catch (e) {
    state.syncing = false; if (st) st.textContent = '同步失败：' + (e.message || e); if (btn) btn.disabled = false;
  }
}
async function pollSync() {
  const st = $('#sync-status'), lg = $('#sync-log');
  for (let i = 0; i < 3600; i++) {
    const s = await apiGet('/api/status').catch(() => null);
    if (!s) break;
    if (lg && s.log) lg.textContent = Array.isArray(s.log) ? s.log.join('\n') : s.log;
    if (st) st.textContent = s.syncing ? (s.phase || '同步中…') : (s.error ? '同步失败：' + s.error : '同步完成');
    if (!s.syncing) { state.syncing = false; if (s.error) toast('同步失败：' + s.error, 3000); else toast('同步完成'); await reloadData(); if (!$('#sheet').classList.contains('hidden')) openSettings(); return; }
    await new Promise((r) => setTimeout(r, 700));
  }
  state.syncing = false;
}

async function reloadData() {
  try {
    const profs = await apiGet('/vault/profiles.json');
    state.profiles = profs.profiles || [];
    try { state.settings = await apiGet('/api/settings'); } catch (e) {}
    if (state.settings.theme) applyTheme(state.settings.theme, true);
    const has = state.profiles.some((p) => String(p.uin) === String(state.active));
    const active = has ? state.active : (profs.active || (state.profiles[0] && state.profiles[0].uin));
    if (active) {
      await loadProfile(active);
      state._scrolledGid = null;
      render();
    } else {
      state.group = null; state.gid = null; state.images = [];
      showEmptyState();
    }
  } catch (e) { toast('刷新失败: ' + (e.message || e)); }
}

/* ---------------- render switch ---------------- */
function render() {
  if (!state.group) { $('#view').innerHTML = `<div class="empty">没有可显示的群聊</div>`; return; }
  if (state.view === 'gallery') renderGallery(); else renderChat();
}

window.addEventListener('DOMContentLoaded', boot);

/* Called from Android bridge after import */
window.qqvaultReload = async function () {
  try {
    const profs = await apiGet('/vault/profiles.json');
    state.profiles = profs.profiles || [];
    try { state.settings = await apiGet('/api/settings'); } catch (e) {}
    if (state.settings.theme) applyTheme(state.settings.theme, true);
    await reloadData();
    if (!$('#sheet').classList.contains('hidden')) openSettings();
  } catch (e) { toast('刷新失败: ' + (e.message || e)); }
};
