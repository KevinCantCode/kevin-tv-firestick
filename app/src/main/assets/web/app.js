/* Kevin TV front end — vanilla JS, no build step.
   Fire TV build: same page as the browser version. The differences are marked "TV:" — the video is played by the
   native player behind the page (NV below), POSTs go through the Native bridge, and everything works from the remote. */
(() => {
'use strict';
const $ = (s, el = document) => el.querySelector(s);
const $$ = (s, el = document) => [...el.querySelectorAll(s)];
const view = $('#view');
const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const imgUrl = (u, hq) => u ? '/img?u=' + encodeURIComponent(u) + (hq ? '&hq=1' : '') : '';   // TV: posters are fetched card-sized unless hq
let STATUS = {};

// ---------------------------------------------------------------- utils
async function api(path, tries = 40) {
  for (let i = 0; i < tries; i++) {
    const r = await fetch('/api/' + path);
    if (r.status === 503) { await new Promise(r => setTimeout(r, 600)); continue; }
    if (!r.ok) throw new Error('HTTP ' + r.status);
    return r.json();
  }
  throw new Error('Catalog is still loading');
}
function h(html) { const t = document.createElement('template'); t.innerHTML = html.trim(); return t.content.firstElementChild; }
function hash(s) { let x = 2166136261; for (const c of String(s)) { x ^= c.charCodeAt(0); x = Math.imul(x, 16777619); } return x >>> 0; }
const PALETTE = [['#4b2c91','#1b1145'],['#0f5c7a','#0a2236'],['#7a2e4d','#2a0e1d'],['#2f6b4f','#0d2419'],['#8a4b1e','#2e1608'],['#3f4a8f','#121633'],['#6b2f80','#200d29'],['#1f6d6d','#082424'],['#8c2f39','#2b0b10'],['#4f5d2f','#191f0c']];
function colors(s) { return PALETTE[hash(s) % PALETTE.length]; }
function fmtTime(t) { if (!isFinite(t) || t < 0) t = 0; t = Math.floor(t); const hh = Math.floor(t/3600), mm = Math.floor(t%3600/60), ss = t%60; return (hh ? hh + ':' + String(mm).padStart(2,'0') : mm) + ':' + String(ss).padStart(2,'0'); }
function clock(ts) { return new Date(ts*1000).toLocaleTimeString([], {hour:'numeric', minute:'2-digit'}); }
function toast(msg, ms = 2600) { const t = $('#toast'); t.textContent = msg; t.classList.remove('hidden'); clearTimeout(toast._t); toast._t = setTimeout(() => t.classList.add('hidden'), ms); }
function initials(name) {
  const w = String(name).replace(/[^\p{L}\p{N} ]+/gu, ' ').split(/\s+/).filter(Boolean);
  if (!w.length) return 'TV';
  if (/^[A-Z0-9]{2,5}$/.test(w[0])) return w[0];
  return w.slice(0, 2).map(x => x[0]).join('').toUpperCase();
}
function chanTag(n) { const m = String(n).replace(/^\s*\|+(?=\|)/, '').match(/^\s*(?:\|([A-Z]{2,3})\||([A-Z]{2,3})\s*[|:-])\s*/); return m ? (m[1] || m[2]) : ''; }
function cleanChan(n) { return String(n).replace(/^\s*\|+(?=\|)/, '').replace(/^\s*(?:\|[A-Z]{2,3}\||[A-Z]{2,3}\s*[|:-])\s*/, '').replace(/[ᴴᴰᵁᴿᴬᵂ⁶⁰ᶠᵖˢ³⁸⁴ᴷ]+/g,'').replace(/\s{2,}/g,' ').trim() || String(n); }
function plural(n, w) { return n + ' ' + w + (n === 1 ? '' : 's'); }

// ---------------------------------------------------------------- local storage (progress + my list)
const store = {
  get(k, d) { try { return JSON.parse(localStorage.getItem('ktv.' + k)) ?? d; } catch { return d; } },
  set(k, v) { localStorage.setItem('ktv.' + k, JSON.stringify(v)); }
};
// Per-profile data lives on the Kevin TV server (data/profiles.json); this is the in-memory copy.
const PROFILE = { id: null, name: '', color: '#7c5cff', data: {progress: {}, mylist: []}, pending: {}, flushT: 0 };
// TV: a WebView can't hand POST bodies to the app, so POSTs go through the Native bridge (same paths, same JSON).
function nativePost(url, body) { const r = JSON.parse(Native.post(url, JSON.stringify(body))); return {ok: r.s >= 200 && r.s < 300, j: r.b || {}}; }
async function postJSON(url, body) {
  const {ok, j} = nativePost(url, body);
  if (!ok) throw new Error(j.error || 'Could not save');
  return j;
}
function flushProgress() {
  clearTimeout(PROFILE.flushT);
  const items = PROFILE.pending; PROFILE.pending = {};
  if (!PROFILE.id || !Object.keys(items).length) return;
  try { if (!nativePost(`/api/profile/${PROFILE.id}/progress`, {items}).ok) throw 0; } catch { Object.assign(PROFILE.pending, items); }
}
window.addEventListener('pagehide', () => flushProgress());
const progress = {
  all() { return PROFILE.data.progress; },
  get(key) { return this.all()[key]; },
  set(key, rec) { const a = this.all(); a[key] = {...a[key], ...rec, at: Date.now()}; PROFILE.pending[key] = a[key]; clearTimeout(PROFILE.flushT); PROFILE.flushT = setTimeout(flushProgress, 2000); },
  frac(key) { const p = this.get(key); return p && p.dur ? Math.min(1, p.pos / p.dur) : 0; }
};
const myList = {
  all() { return PROFILE.data.mylist; },
  has(it) { return this.all().some(x => x.k === it.k && x.id === it.id); },
  toggle(it) {
    let a = this.all();
    if (this.has(it)) a = a.filter(x => !(x.k === it.k && x.id === it.id));
    else a = [{k: it.k, id: it.id, t: it.t, y: it.y, p: it.p, r: it.r, g: it.g, x: it.x, ne: it.ne}, ...a];
    PROFILE.data.mylist = a;
    postJSON(`/api/profile/${PROFILE.id}/mylist`, {list: a}).catch(() => toast('Could not save My List'));
    return this.has(it);
  }
};

// ---------------------------------------------------------------- cards
function placeholder(it, label) {
  const [c1, c2] = colors(it.t || it.id);
  return `<div class="ph" style="--c1:${c1};--c2:${c2}"><span class="ph-ico">${esc(label)}</span><div class="ph-t">${esc(it.t)}</div>${it.y ? `<div class="ph-y">${it.y}</div>` : ''}</div>`;
}
function wireImg(img) {
  img.addEventListener('load', () => { if (img.naturalWidth > 2) img.classList.add('ok'); else img.remove(); }, {once: true});
  img.addEventListener('error', () => img.remove(), {once: true});
}
function card(it, opts = {}) {
  if (it.k === 'l') return liveCard(it);
  const label = it.k === 'm' ? 'Movie' : 'Series';
  const key = it.k === 'm' ? 'movie:' + it.id : null;
  const frac = opts.frac ?? (key ? progress.frac(key) : 0);
  const sub = [it.y, it.r ? '★ ' + it.r : '', it.k === 's' && it.ns ? plural(it.ns, 'season') : ''].filter(Boolean).join(' · ');
  const el = h(`<button class="card" data-k="${it.k}" data-id="${esc(it.id)}" aria-label="${esc(it.t)}">
    ${placeholder(it, label)}
    ${it.p ? `<img loading="lazy" decoding="async" alt="" src="${imgUrl(it.p, opts.hq)}">` : ''}
    ${opts.tag ? `<span class="tag ${opts.tagClass||''}">${esc(opts.tag)}</span>` : ''}
    <div class="ov"><div class="t">${esc(opts.title || it.t)}</div><div class="s">${esc(opts.sub || sub)}</div></div>
    ${frac > 0.01 ? `<div class="pbar"><i style="width:${(frac*100).toFixed(1)}%"></i></div>` : ''}
  </button>`);
  const img = $('img', el); if (img) wireImg(img);
  el.addEventListener('click', () => opts.onClick ? opts.onClick(it) : openDetail(it));
  return el;
}
function liveCard(it) {
  const now = it.now; let pct = 0;
  if (now) pct = Math.max(0, Math.min(100, (Date.now()/1000 - now.s) / (now.e - now.s) * 100));
  const [c1] = colors(it.t);
  const el = h(`<button class="card live" data-k="l" data-id="${esc(it.id)}" aria-label="${esc(cleanChan(it.t))}">
    <div class="logo"><span class="ini" style="color:${c1};filter:brightness(1.9)">${esc(initials(cleanChan(it.t)))}</span></div>
    ${chanTag(it.t) ? `<span class="tag">${esc(chanTag(it.t))}</span>` : ''}<div class="lv-info"><div class="lv-n">${esc(cleanChan(it.t))}</div>
      <div class="lv-now">${now ? `<b>NOW</b>${esc(now.t)}` : `<span class="muted">${esc(it.g.replace(/^(EN|CN) \| /,''))}</span>`}</div>
      ${now ? `<div class="lv-p"><i style="width:${pct.toFixed(0)}%"></i></div>` : ''}</div>
  </button>`);
  if (it.p) {
    const img = new Image(); img.loading = 'lazy'; img.alt = ''; img.src = imgUrl(it.p);
    img.onload = () => { if (img.naturalWidth > 2) { const l = $('.logo', el); l.innerHTML = ''; l.appendChild(img); } };
  }
  el.title = now ? `${now.t} (${clock(now.s)}–${clock(now.e)})${it.next ? '\nNext: ' + it.next.t + ' at ' + clock(it.next.s) : ''}` : cleanChan(it.t);
  el.addEventListener('click', () => playLive(it));
  return el;
}
function row(r) {
  const el = h(`<section class="row${r.kind === 'live' ? ' live-row' : ''}"><div class="row-head"><h2>${esc(r.title)}</h2>${r.more ? `<a href="${r.more}">Explore all ›</a>` : ''}</div>
    <div class="track-wrap"><button class="arrow l" aria-label="Scroll left" tabindex="-1">‹</button><div class="track"></div><button class="arrow r" aria-label="Scroll right" tabindex="-1">›</button></div></section>`);
  const tr = $('.track', el);
  r.items.forEach(it => tr.appendChild(r.cardFn ? r.cardFn(it) : card(it)));
  $('.arrow.l', el).onclick = () => tr.scrollBy({left: -tr.clientWidth * .85});
  $('.arrow.r', el).onclick = () => tr.scrollBy({left: tr.clientWidth * .85});
  return el;
}

// ---------------------------------------------------------------- router
const routes = { '': home, home, movies: browse('movies'), shows: browse('shows'), live, chinese, search: searchPage, mylist };
function parseHash() {
  const raw = location.hash.replace(/^#\/?/, '');
  const [path, qs] = raw.split('?');
  return { name: path.split('/')[0] || 'home', params: new URLSearchParams(qs || '') };
}
let renderToken = 0;
async function router() {
  if (!PROFILE.id) return;
  const {name, params} = parseHash();
  const fn = routes[name] || home;
  $$('.links a').forEach(a => a.classList.toggle('on', a.dataset.route === name || (name === '' && a.dataset.route === 'home')));
  if (name !== 'search') $('#search').value = '';
  const tok = ++renderToken;
  window.scrollTo(0, 0);
  view.innerHTML = '<div class="page"><div class="empty">Loading…</div></div>';
  try { await fn(params, tok); }
  catch (e) { if (tok === renderToken) view.innerHTML = `<div class="page"><div class="empty">Something went wrong loading this page.<br><small>${esc(e.message)}</small></div></div>`; }
  if (tok === renderToken) autoFocus();
}
// TV: if the redraw left nothing focused, focus the first thing on the page so the remote has a visible starting point.
function autoFocus() {
  if (!modal.classList.contains('hidden') || !profilesEl.classList.contains('hidden') || !P.el.classList.contains('hidden')) return;
  const a = document.activeElement;
  if (a && a !== document.body && a !== view && a.getBoundingClientRect().width > 0) return;
  const f = focusables(view).find(el => el.closest('.hero-info, .row, .page')) || focusables($('#nav'))[0];
  if (f) f.focus({preventScroll: true});
}
window.addEventListener('scroll', () => $('#nav').classList.toggle('solid', scrollY > 30), {passive: true});

// ---------------------------------------------------------------- home
let heroTimer;
async function home(params, tok) {
  const d = await api('home');
  if (tok !== renderToken) return;
  view.innerHTML = '';
  if (!STATUS.configured) view.appendChild(h(`<div class="banner"><b>Almost there:</b> <span>connect your TV service so videos can play.</span><a class="btn primary small" href="/setup">Set up</a></div>`));
  view.appendChild(heroEl(d.hero));
  const liveRow = d.rows.find(r => r.id === 'live');
  if (liveRow && liveRow.items.length) view.appendChild(row(liveRow));
  const cont = continueItems();
  if (cont.length) { const cr = row({title: 'Continue Watching', items: cont, cardFn: contCard}); cr.classList.add('continue'); view.appendChild(cr); }
  const ml = myList.all();
  if (ml.length) view.appendChild(row({title: 'My List', items: ml.slice(0, 30), more: '#/mylist'}));
  for (const r of d.rows) {
    if (r.id === 'continue' || r.id === 'live' || !r.items.length) continue;
    view.appendChild(row(r));
  }
}
function heroEl(items) {
  const el = h(`<section class="hero"><div class="hero-art"></div><div class="hero-bg"></div><div class="hero-shade"></div><div class="hero-poster-wrap"></div>
    <div class="hero-info"></div><div class="hero-dots"></div></section>`);
  let i = 0;
  const dots = $('.hero-dots', el);
  items.forEach((_, j) => { const b = h(`<button aria-label="Featured ${j+1}" tabindex="-1"></button>`); b.onclick = () => { i = j; show(); restart(); }; dots.appendChild(b); });
  function show() {
    const it = items[i]; if (!it) return;
    const [c1, c2] = colors(it.t);
    el.style.setProperty('--h1', c1); el.style.setProperty('--h2', c2);
    const bg = $('.hero-bg', el); bg.style.opacity = 0; bg.className = 'hero-bg';
    const src = it.b || it.p;
    if (src) { const im = new Image(); im.onload = () => { if (items[i] !== it) return; bg.style.backgroundImage = `url("${imgUrl(src)}")`; bg.classList.toggle('blur', !it.b); bg.style.opacity = 1; }; im.src = imgUrl(src); }
    const pw = $('.hero-poster-wrap', el); pw.innerHTML = '';
    if (!it.b) { const pc = card(it, {hq: true}); pc.classList.add('hero-poster'); pc.tabIndex = -1; pc.style.position = 'absolute'; pw.appendChild(pc); }
    const kind = it.k === 's' ? 'Series' : 'Movie';
    const meta = [it.y, it.r ? `<span class="star">★</span> ${it.r}` : '', it.g ? esc(it.g) : '', it.k === 's' && it.ns ? plural(it.ns, 'Season') : ''].filter(Boolean).join(' <span class="muted">•</span> ');
    $('.hero-info', el).innerHTML = `<div class="hero-kicker"><span class="pill">${it.k === 's' ? 'NEW EPISODES' : 'NEW'}</span> ${kind}</div><h1>${esc(it.t)}</h1>
      <div class="meta">${meta}</div>${it.pl ? `<p>${esc(it.pl)}</p>` : '<p></p>'}
      <div class="btns"><button class="btn primary hp"><svg viewBox="0 0 24 24" class="ico"><path d="M8 5v14l11-7z"/></svg>Play</button>
      <button class="btn ghost hi"><svg viewBox="0 0 24 24" class="ico"><path d="M11 7h2v2h-2zm0 4h2v6h-2zm1-9a10 10 0 1 0 0 20 10 10 0 0 0 0-20z"/></svg>More Info</button></div>`;
    $('.hp', el).onclick = () => it.k === 'm' ? playMovie(it) : playShowSmart(it.id);
    $('.hi', el).onclick = () => openDetail(it);
    $$('button', dots).forEach((b, j) => b.classList.toggle('on', j === i));
  }
  function restart() { clearInterval(heroTimer); heroTimer = setInterval(() => { if (!document.body.contains(el)) return clearInterval(heroTimer); if (el.matches(':hover') || el.contains(document.activeElement)) return; i = (i + 1) % items.length; show(); }, 9000); }
  show(); restart();
  return el;
}
function continueItems() {
  const all = progress.all();
  const seen = new Set(), out = [];
  Object.entries(all).sort((a, b) => b[1].at - a[1].at).forEach(([k, p]) => {
    if (!p.dur || p.pos < 30 || p.pos > p.dur * 0.94) return;
    const gk = p.showId ? 'show:' + p.showId : k;
    if (seen.has(gk)) return; seen.add(gk);
    out.push({...p, key: k});
  });
  return out.slice(0, 20);
}
function contCard(p) {
  const it = {k: p.showId ? 's' : 'm', id: p.showId || p.id, t: p.showTitle || p.title, p: p.poster, y: null};
  return card(it, {frac: p.pos / p.dur, title: p.showId ? `${p.showTitle} · S${p.season}:E${p.n}` : p.title,
    sub: fmtTime(p.dur - p.pos) + ' left', onClick: () => p.showId ? playEpisode(p.id, {resume: true}) : playMovie({id: p.id, t: p.title, p: p.poster, x: p.x})});
}

// ---------------------------------------------------------------- browse pages (movies / shows)
function browse(type) {
  return async function (params, tok) {
    const genre = params.get('genre') || '', sort = params.get('sort') || 'new';
    const genres = await api(type + '/genres');
    if (tok !== renderToken) return;
    const title = type === 'movies' ? 'Movies' : 'TV Shows';
    const main = genres.filter(g => !/^\d{4}$/.test(g.g)), years = genres.filter(g => /^\d{4}$/.test(g.g));
    view.innerHTML = `<div class="page"><div class="page-head"><h1>${genre ? esc(genre) + ' ' + title : title}</h1><span class="count" id="cnt"></span><span class="grow"></span>
      <select class="sel" id="sort" aria-label="Sort"><option value="new">Recently added</option><option value="top">Top rated</option><option value="az">A–Z</option>${type==='movies'?'<option value="year">Release year</option>':''}</select></div>
      <div class="chips" id="chips"></div><div class="grid" id="grid"></div><div class="sentinel" id="sent"></div></div>`;
    const chips = $('#chips');
    const mk = (g, label, n) => { const a = h(`<a class="chip ${g === genre ? 'on' : ''}" href="#/${type}?${new URLSearchParams({...(g ? {genre: g} : {}), sort})}">${esc(label)}${n != null ? `<small>${n.toLocaleString()}</small>` : ''}</a>`); chips.appendChild(a); };
    mk('', 'All');
    main.forEach(g => mk(g.g, g.g, g.n));
    years.forEach(g => mk(g.g, g.g, g.n));
    $('#sort').value = sort;
    $('#sort').onchange = e => { location.hash = `#/${type}?` + new URLSearchParams({...(genre ? {genre} : {}), sort: e.target.value}); };
    pagedGrid($('#grid'), $('#sent'), off => api(`${type}?` + new URLSearchParams({genre, sort, offset: off, limit: 60})), tok, $('#cnt'), type === 'movies' ? 'movie' : 'show');
  };
}
function pagedGrid(grid, sent, fetchPage, tok, cntEl, noun) {
  let off = 0, total = Infinity, busy = false;
  async function more() {
    if (busy || off >= total || tok !== renderToken) return;
    busy = true;
    const d = await fetchPage(off);
    if (tok !== renderToken) return;
    total = d.total; off += d.items.length;
    if (cntEl) cntEl.textContent = plural(total, noun).replace(/^(\d+)/, n => (+n).toLocaleString());
    const frag = document.createDocumentFragment();
    d.items.forEach(it => frag.appendChild(card(it)));
    grid.appendChild(frag);
    if (!total) grid.outerHTML = '<div class="empty">Nothing here yet.</div>';
    busy = false;
    if (sent.getBoundingClientRect().top < innerHeight + 800) more();
  }
  const io = new IntersectionObserver(es => es.some(e => e.isIntersecting) && more(), {rootMargin: '800px'});
  io.observe(sent);
  more();
}

// ---------------------------------------------------------------- live tv page
async function live(params, tok) {
  const groups = await api('live/groups');
  if (tok !== renderToken) return;
  const g = params.get('group') || (groups[0] && groups[0].g) || '';
  view.innerHTML = `<div class="page"><div class="page-head"><h1>Live TV</h1><span class="count" id="cnt"></span></div>
    <div class="live-layout"><aside class="side" id="side"></aside><div><div class="grid live-grid" id="grid"></div><div class="sentinel" id="sent"></div></div></div></div>`;
  const side = $('#side');
  groups.forEach(x => { const b = h(`<button class="${x.g === g ? 'on' : ''}"><span>${esc(x.g.replace(/^EN \| /, '').replace(/^CN \| /, '中文 · '))}</span><small>${x.n}</small></button>`); b.onclick = () => location.hash = '#/live?group=' + encodeURIComponent(x.g); side.appendChild(b); });
  pagedGrid($('#grid'), $('#sent'), off => api('live?' + new URLSearchParams({group: g, offset: off, limit: 90})), tok, $('#cnt'), 'channel');
}

// ---------------------------------------------------------------- search
let searchT;
$('#search').addEventListener('input', e => {
  clearTimeout(searchT);
  const q = e.target.value.trim();
  searchT = setTimeout(() => {
    const target = '#/search?q=' + encodeURIComponent(q);
    if (!q) { if (parseHash().name === 'search') location.hash = '#/'; return; }
    if (parseHash().name === 'search') { history.replaceState(history.state, '', target); router(); }
    else location.hash = target;
  }, 280);
});
async function searchPage(params, tok) {
  const q = params.get('q') || '';
  const s = $('#search'); if (s.value !== q && document.activeElement !== s) s.value = q;
  if (!q) { view.innerHTML = '<div class="page"><div class="page-head"><h1>Search</h1></div><div class="empty">Type in the search box above to find movies, TV shows and channels.</div></div>'; editInput(s); return; }
  const d = await api('search?' + new URLSearchParams({q, limit: 60}));
  if (tok !== renderToken) return;
  view.innerHTML = `<div class="page"><div class="page-head"><h1>Results for “${esc(q)}”</h1></div><div id="res"></div></div>`;
  const res = $('#res');
  const sec = (title, items, cls) => { if (!items.length) return; const w = h(`<section style="margin-bottom:34px"><h2 style="font-size:20px;margin:0 0 14px">${title} <span class="count">${items.length}${items.length >= 60 ? '+' : ''}</span></h2><div class="grid ${cls||''}"></div></section>`); items.forEach(it => $('.grid', w).appendChild(card(it))); res.appendChild(w); };
  sec('Shows', d.shows); sec('Movies', d.movies); sec('Live channels', d.live, 'live-grid');
  if (!d.shows.length && !d.movies.length && !d.live.length) res.innerHTML = `<div class="empty">No matches for “${esc(q)}”. Try fewer words.</div>`;
}
async function chinese(params, tok) {
  const groups = (await api('live/groups')).filter(g => g.g.startsWith('CN'));
  if (tok !== renderToken) return;
  view.innerHTML = `<div class="page"><div class="page-head"><h1>Chinese · 中文</h1><span class="count" id="cnt"></span></div><div id="cn"></div></div>`;
  const box = $('#cn'); let total = 0;
  for (const g of groups) {
    const d = await api('live?' + new URLSearchParams({group: g.g, limit: 300}));
    if (tok !== renderToken) return;
    total += d.total;
    const w = h(`<section style="margin-bottom:34px"><h2 style="font-size:20px;margin:0 0 14px">${esc(g.g.replace(/^CN \| /, ''))} <span class="count">${d.total}</span></h2><div class="grid live-grid"></div></section>`);
    d.items.forEach(it => $('.grid', w).appendChild(card(it)));
    box.appendChild(w);
  }
  $('#cnt').textContent = plural(total, 'live channel');
  if (!groups.length) box.innerHTML = '<div class="empty">No Chinese channels in the catalog right now.</div>';
  box.appendChild(h('<p class="muted small">Your provider has Chinese live channels only (no Chinese movie or series sections).</p>'));
}
async function mylist() {
  const items = myList.all();
  view.innerHTML = `<div class="page"><div class="page-head"><h1>My List</h1><span class="count">${plural(items.length, 'title')}</span></div><div class="grid" id="grid"></div></div>`;
  if (!items.length) $('#grid').outerHTML = '<div class="empty">Add movies and shows with the ＋ My List button and they will show up here.</div>';
  items.forEach(it => $('#grid').appendChild(card(it)));
}

// ---------------------------------------------------------------- detail modals
const modal = $('#modal'), mcard = $('#modal-card');
function openModalShell(html) {
  mcard.innerHTML = `<button class="m-close" aria-label="Close">✕</button>` + html;
  $('.m-close', mcard).onclick = closeModal;
  const wasOpen = !modal.classList.contains('hidden');
  modal.classList.remove('hidden'); modal.scrollTop = 0; document.body.style.overflow = 'hidden';
  if (!wasOpen) history.pushState({modal: 1}, '');
  modal._ret = modal._ret || document.activeElement;
}
function closeModal(fromPop) {
  if (modal.classList.contains('hidden')) return;
  if (fromPop === 'keep') { modal.classList.add('hidden'); mcard.innerHTML = ''; document.body.style.overflow = ''; P.retModal = modal._ret; modal._ret = null; return; }
  modal.classList.add('hidden'); mcard.innerHTML = ''; document.body.style.overflow = '';
  if (modal._ret && modal._ret.focus) modal._ret.focus(); modal._ret = null;
  if (fromPop !== true && history.state && history.state.modal) history.back();
}
modal.addEventListener('click', e => { if (e.target === modal) closeModal(); });
function openDetail(it) { return it.k === 'm' ? movieModal(it.id) : it.k === 's' ? showModal(it.id) : playLive(it); }
function heroBlock(it, bgUrl, blur, metaHtml, btnsHtml, extra = '') {
  const [c1, c2] = colors(it.t);
  return `<div class="m-hero" style="--h1:${c1};--h2:${c2}"><div class="hero-art"></div><div class="hero-bg ${blur ? 'blur' : ''}" data-bg="${esc(bgUrl || '')}"></div><div class="m-shade"></div>
    ${it.p ? `<div class="m-post"></div>` : ''}<div class="m-info"><h2>${esc(it.t)}</h2><div class="meta" style="margin-bottom:16px">${metaHtml}</div><div class="btns">${btnsHtml}</div>${extra}</div></div>`;
}
function fillHero() {
  const bg = $('.m-hero .hero-bg', mcard);
  if (bg && bg.dataset.bg) { const im = new Image(); im.onload = () => { bg.style.backgroundImage = `url("${imgUrl(bg.dataset.bg)}")`; }; im.src = imgUrl(bg.dataset.bg); }
}
function listBtn(it) {
  const b = h(`<button class="btn ghost">${myList.has(it) ? '✓ My List' : '＋ My List'}</button>`);
  b.onclick = () => { const on = myList.toggle(it); b.textContent = on ? '✓ My List' : '＋ My List'; toast(on ? 'Added to My List' : 'Removed from My List'); };
  return b;
}
async function movieModal(id) {
  openModalShell('<div class="m-body" style="padding:60px"><div class="empty">Loading…</div></div>');
  const m = await api('movie/' + id);
  const key = 'movie:' + m.id, p = progress.get(key);
  const resume = p && p.pos > 30 && p.pos < p.dur * 0.94;
  const meta = [m.y, m.r ? `<span class="star">★</span> ${m.r}` : '', esc(m.g), `<span class="badge">${esc((m.x || '').toUpperCase())}</span>`].filter(Boolean).join(' ');
  openModalShell(heroBlock(m, m.p, true, meta,
    `<button class="btn primary mp"><svg viewBox="0 0 24 24" class="ico"><path d="M8 5v14l11-7z"/></svg>${resume ? 'Resume ' + fmtTime(p.pos) : 'Play'}</button>`)
    + `<div class="m-body"><div class="m-cols"><div>${resume ? `<div class="pbar" style="height:4px;background:#333;border-radius:2px;margin:4px 0 12px"><i style="display:block;height:100%;width:${(p.pos/p.dur*100).toFixed(1)}%;background:var(--acc2)"></i></div>` : ''}
      <p class="muted">${m.a ? 'Added ' + new Date(m.a * 1000).toLocaleDateString([], {month: 'short', day: 'numeric', year: 'numeric'}) : ''}</p></div>
      <div class="m-side"><div><b>Genre:</b> ${esc(m.g)}</div><div><b>Format:</b> ${esc((m.x||'').toUpperCase())}</div></div></div>
      <h3 style="margin:26px 0 4px">More like this</h3><div class="more-grid" id="more"></div></div>`);
  const post = $('.m-post', mcard); if (post) post.appendChild(card(m, {hq: true}));
  $('.btns', mcard).appendChild(listBtn(m));
  $('.mp', mcard).onclick = () => playMovie(m);
  m.more.forEach(x => $('#more', mcard).appendChild(card(x)));
  fillHero(); $('.mp', mcard).focus();
}
function nextUp(s) {
  // last-touched episode: resume it if unfinished, else the following one; default S1E1
  const flat = []; Object.keys(s.seasons).sort((a, b) => a - b).forEach(sn => s.seasons[sn].forEach(e => flat.push({...e, season: sn})));
  let best = null, bi = -1;
  flat.forEach((e, i) => { const p = progress.get('ep:' + e.id); if (p && (!best || p.at > best.at)) { best = p; bi = i; } });
  if (!best) return {ep: flat[0], label: 'Play'};
  const e = flat[bi];
  if (best.pos < best.dur * 0.94) return {ep: e, label: `Resume S${e.season}:E${e.n}`, resume: true};
  return flat[bi + 1] ? {ep: flat[bi + 1], label: `Play S${flat[bi+1].season}:E${flat[bi+1].n}`} : {ep: flat[0], label: 'Play from start'};
}
async function playShowSmart(id) { const s = await api('show/' + id); const nu = nextUp(s); if (nu.ep) playEpisode(nu.ep.id, {resume: nu.resume}); }
async function showModal(id) {
  openModalShell('<div class="m-body" style="padding:60px"><div class="empty">Loading…</div></div>');
  const s = await api('show/' + id);
  const sns = Object.keys(s.seasons).sort((a, b) => a - b);
  const nu = nextUp(s);
  const meta = [s.y, s.r ? `<span class="star">★</span> ${s.r}` : '', plural(sns.length, 'Season'), plural(s.ne, 'episode'), esc(s.g)].filter(Boolean).join(' <span class="muted">•</span> ');
  openModalShell(heroBlock(s, s.b || s.p, !s.b, meta,
    `<button class="btn primary sp"><svg viewBox="0 0 24 24" class="ico"><path d="M8 5v14l11-7z"/></svg>${esc(nu.label)}</button>`)
    + `<div class="m-body"><div class="m-cols"><div><p>${esc(s.pl || 'No description available.')}</p></div>
      <div class="m-side">${s.cast ? `<div><b>Cast:</b> ${esc(s.cast)}</div>` : ''}${s.gr ? `<div><b>Genres:</b> ${esc(s.gr)}</div>` : ''}</div></div>
      <div class="ep-head"><h3>Episodes</h3>${sns.length > 1 ? `<select class="sel" id="season">${sns.map(n => `<option value="${n}">Season ${n} (${s.seasons[n].length})</option>`).join('')}</select>` : `<span class="muted">Season ${sns[0] || 1}</span>`}</div>
      <div id="eps"></div></div>`);
  const post = $('.m-post', mcard); if (post) post.appendChild(card(s, {hq: true}));
  $('.btns', mcard).appendChild(listBtn(s));
  $('.sp', mcard).onclick = () => nu.ep && playEpisode(nu.ep.id, {resume: nu.resume});
  const renderSeason = sn => {
    const box = $('#eps', mcard); box.innerHTML = '';
    s.seasons[sn].forEach(e => {
      const p = progress.get('ep:' + e.id), fr = p && p.dur ? Math.min(1, p.pos / p.dur) : 0;
      const it = {t: e.t || `Episode ${e.n}`, id: e.id};
      const row = h(`<button class="ep"><div class="num">${e.n}</div><div class="th">${placeholder({t: s.t, id: s.id}, 'S' + sn + ' · E' + e.n)}${e.p ? `<img loading="lazy" alt="" src="${imgUrl(e.p)}" style="position:absolute;inset:0">` : ''}
        <div class="pl"><svg viewBox="0 0 24 24" class="ico" style="width:40px;height:40px"><path d="M8 5v14l11-7z"/></svg></div>${fr > .01 ? `<div class="pbar"><i style="width:${(fr*100).toFixed(0)}%"></i></div>` : ''}</div>
        <div><div class="et"><span>${esc(it.t)}</span><span class="muted" style="font-weight:400">${e.d ? Math.round(e.d / 60) + 'm' : ''}</span></div>${e.pl ? `<div class="ed">${esc(e.pl)}</div>` : ''}</div></button>`);
      const img = $('img', row); if (img) wireImg(img);
      row.onclick = () => playEpisode(e.id, {resume: fr > 0 && fr < .94});
      box.appendChild(row);
    });
  };
  const sel = $('#season', mcard);
  const startSn = nu.ep ? String(nu.ep.season) : sns[0];
  if (sel) { sel.value = startSn; sel.onchange = () => renderSeason(sel.value); }
  if (sns.length) renderSeason(sel ? sel.value : sns[0]);
  fillHero(); $('.sp', mcard).focus();
}

// ---------------------------------------------------------------- player
// TV: the video is played by the native player (ExoPlayer) underneath this page, which goes transparent while
// something plays. NV stands in for the browser's <video> element: the same properties and events, backed by the
// Native bridge. The app reports back by calling window.__nv(event, state).
const NV = (() => {
  const et = document.createElement('i');
  const fresh = () => ({t: 0, d: NaN, b: 0, paused: false, ready: 0, w: 0});
  let st = fresh(), vol = 1, pending = null, seekT = 0, holdUntil = 0;
  const fire = (name, detail) => et.dispatchEvent(new CustomEvent(name, {detail}));
  window.__nv = (ev, s) => {
    if (s) {
      if (!(s.d > 0)) s.d = NaN;
      if (pending != null || Date.now() < holdUntil) delete s.t;   // a seek is on its way: don't let the old position flash back
      Object.assign(st, s);
    }
    fire(ev, s);
  };
  return {
    addEventListener: (n, f, o) => et.addEventListener(n, f, o),
    get currentTime() { return pending ?? st.t; },
    // Seeks are sent after a short pause, so holding ◀ / ▶ on the remote makes one jump instead of dozens of reconnects.
    set currentTime(t) {
      pending = Math.max(0, t); clearTimeout(seekT);
      seekT = setTimeout(() => { st.t = pending; pending = null; holdUntil = Date.now() + 700; Native.seek(st.t); }, 400);
      fire('timeupdate');
    },
    get duration() { return st.d; },
    get paused() { return st.paused; },
    get readyState() { return st.ready; },
    get buffered() { return {length: st.b > 0 ? 1 : 0, end: () => st.b}; },
    get volume() { return vol; }, set volume(x) { vol = x; Native.volume(x); },
    play() { Native.resume(); return Promise.resolve(); },
    pause() { Native.pause(); },
    reset() { clearTimeout(seekT); pending = null; holdUntil = 0; st = fresh(); }
  };
})();
const SPIN = '<div class="spin"></div>';
const P = { el: $('#player'), v: NV, cur: null, saveT: 0, idleT: 0, stallT: 0 };
function teardown() { clearTimeout(P.stallT); Native.stop(); NV.reset(); }
function openPlayer(cur) {
  saveProgress();
  teardown();
  P.cur = cur;
  $('#p-title').textContent = cur.title;
  $('#p-sub').innerHTML = cur.live ? `<span class="live-badge">LIVE</span>${esc(cur.sub || '')}` : esc(cur.sub || '');
  $('#p-next').classList.toggle('hidden', !cur.next);
  P.subs = []; $('#p-cc').classList.add('hidden'); closeSelMenu(false);
  $('#p-time').textContent = ''; $('#p-prog').style.width = '0'; $('#p-buf').style.width = '0'; $('#p-knob').style.left = '0';
  $('#p-play-path').setAttribute('d', 'M6 5h4v14H6zm8 0h4v14h-4z');
  P.el.classList.toggle('is-live', !!cur.live);
  document.documentElement.classList.add('playing');
  if (P.el.classList.contains('hidden')) {
    P.ret = P.retModal || document.activeElement; P.retModal = null;
    P.el.classList.remove('hidden');
    if (history.state && history.state.modal) history.replaceState({player: 1}, ''); else history.pushState({player: 1}, '');
  }
  msg(SPIN);
  P.el.focus();
  if (!STATUS.configured) return playFail('setup');
  start();
  poke();
}
function start(at) {
  const c = P.cur;
  clearTimeout(P.stallT);
  P.stallT = setTimeout(() => { if (NV.readyState < 2) errorPanel('This is taking a while…', 'The provider is slow to respond, or this stream is offline.', [['Keep waiting', () => { msg(SPIN); P.el.focus(); }], ['Try again', () => retryPlay(at)]]); }, 25000);
  Native.play(JSON.stringify({kind: c.kind, id: c.id, ext: c.ext, live: !!c.live, at: at ?? c.resumeAt ?? 0, subs: store.get('subs', 'off')}));
}
function retryPlay(at) { teardown(); msg(SPIN); P.el.focus(); start(at); }
// The native player retries on its own first (and falls back from the .ts to the .m3u8 form of a live channel), then
// reports why it gave up: 'network' (the provider didn't answer) or 'format' (this device can't decode the video).
function playFail(kind) {
  const c = P.cur; if (!c) return;
  const pos = c.live ? 0 : curTime();
  const again = ['Try again', () => retryPlay(pos)], back = ['Go back', () => closePlayer()];
  if (kind === 'setup') return errorPanel('Connect your TV service first', 'Kevin TV needs your provider link before anything can play.', [['Open setup', () => { closePlayer(); location.href = '/setup'; }], back]);
  if (kind === 'network') return errorPanel('Can\'t reach your TV service', c.live ? 'The channel may be offline right now, or another screen is already using your one connection.' : 'Your provider didn\'t answer for this title. It may be offline right now, or another screen is already using your one connection.', [again, back]);
  if (c.live) return errorPanel('This channel isn\'t playing', 'The stream started but this Fire TV couldn\'t decode it.', [again, back]);
  errorPanel('Can\'t play this here', `This ${String(c.ext).toUpperCase()} file uses a video format this Fire TV can't play (for example 4K on a stick that isn't 4K).`, [back, again]);
}
function msg(html) { $('#p-msg').innerHTML = html; }
function errorPanel(title, text, buttons) {
  clearTimeout(P.stallT);
  msg(`<div class="p-err"><h3>${esc(title)}</h3><p>${esc(text)}</p><div class="btns" style="justify-content:center"></div></div>`);
  const b = $('#p-msg .btns');
  buttons.forEach(([label, fn], i) => { const x = h(`<button class="btn ${i ? 'ghost' : 'primary'} small">${esc(label)}</button>`); x.onclick = fn; b.appendChild(x); });
  P.el.classList.remove('idle'); const f = $('button', b); if (f) f.focus();
}
function curTime() { return NV.currentTime || 0; }
function curDur() { if (!P.cur) return 0; return isFinite(NV.duration) ? NV.duration : (P.cur.dur || 0); }
function seekTo(t) { const d = curDur(); NV.currentTime = Math.max(0, d ? Math.min(t, d - 2) : t); }
function saveProgress() {
  const c = P.cur; if (!c || c.live) return;
  const pos = curTime(), dur = curDur();
  if (!dur || pos < 5) return;
  progress.set(c.key, {pos, dur, id: c.id, title: c.title, poster: c.poster, x: c.ext, showId: c.showId, showTitle: c.showTitle, season: c.season, n: c.n});
}
function closePlayer(fromPop) {
  if (P.el.classList.contains('hidden')) return;
  saveProgress(); flushProgress(); teardown(); P.cur = null;
  P.el.classList.add('hidden'); msg('');
  document.documentElement.classList.remove('playing');
  if (fromPop !== true && history.state && history.state.player) history.back();
  const ret = P.ret; P.ret = null;
  const wasContinue = ret && ret.closest && ret.closest('.row.continue');
  if (parseHash().name === 'home' || parseHash().name === '') refreshContinue();
  const cont = $('.row.continue .card', view);
  if (wasContinue && cont) cont.focus({preventScroll: true});
  else if (ret && ret.focus && document.contains(ret)) ret.focus({preventScroll: true});
  else autoFocus();
}
function refreshContinue() {
  const old = $('.row.continue', view);
  const items = continueItems(); if (!items.length) return old && old.remove();
  const nr = row({title: 'Continue Watching', items, cardFn: contCard}); nr.classList.add('continue');
  if (old) old.replaceWith(nr); else { const anchor = $('.row.live-row', view) || $('.hero', view); if (anchor) anchor.after(nr); }
}
// player events
const v = P.v;
v.addEventListener('playing', () => { clearTimeout(P.stallT); if (!$('.p-err', P.el)) msg(''); });
v.addEventListener('waiting', () => { if (!$('.p-err', P.el)) msg(SPIN); });
v.addEventListener('error', e => { if (P.cur) playFail(e.detail && e.detail.err); });
v.addEventListener('timeupdate', () => {
  if (!P.cur) return;
  const t = curTime(), d = curDur();
  $('#p-time').textContent = P.cur.live ? '' : `${fmtTime(t)} / ${fmtTime(d)}`;
  const pct = d ? Math.min(100, t / d * 100) : 0; $('#p-prog').style.width = pct + '%'; $('#p-knob').style.left = pct + '%';
  $('#p-tip').style.left = Math.max(3, Math.min(97, pct)) + '%'; $('#p-tip').textContent = fmtTime(t);
  const b = v.buffered; if (b.length && d) $('#p-buf').style.width = Math.min(100, b.end(0) / d * 100) + '%';
  if (Date.now() - P.saveT > 5000) { P.saveT = Date.now(); saveProgress(); }
});
v.addEventListener('play', () => { $('#p-play-path').setAttribute('d', 'M6 5h4v14H6zm8 0h4v14h-4z'); poke(); });
v.addEventListener('pause', () => { $('#p-play-path').setAttribute('d', 'M8 5v14l11-7z'); poke(); });
v.addEventListener('ended', () => { saveProgress(); if (P.cur && P.cur.next) { toast('Playing next episode…'); setTimeout(() => P.cur && P.cur.next && playEpisode(P.cur.next.id), 1500); } });
const togglePlay = () => v.paused ? v.play() : v.pause();
$('#p-play').onclick = togglePlay;
$('#p-rew').onclick = () => seekTo(curTime() - 10);
$('#p-fwd').onclick = () => seekTo(curTime() + 10);
$('#p-back').onclick = () => closePlayer();
// TV: scrubbing. With the progress bar focused, Left/Right move along the video — a tap is 10 s, holding the button
// speeds up — and playback jumps there when you let go (NV batches the seek).
let scrubN = 0, scrubAt = 0;
function scrub(sign) {
  const d = curDur(); if (!d || !P.cur || P.cur.live) return;
  const now = Date.now(); scrubN = now - scrubAt < 350 ? scrubN + 1 : 0; scrubAt = now;
  seekTo(curTime() + sign * Math.min(d / 25, 10 * Math.pow(1.18, scrubN)));
}
// TV: subtitles. The app lists the subtitle tracks in the video; they start switched off, the CC button
// picks one or turns them off again, and the choice (off, or a language) is remembered for the next thing you watch.
v.addEventListener('tracks', e => {
  P.subs = (e.detail && e.detail.subs) || [];
  $('#p-cc').classList.toggle('hidden', !P.subs.length);
  $('#p-cc').classList.toggle('on', P.subs.some(s => s.on));
});
$('#p-cc').onclick = () => {
  const sel = document.createElement('select');
  const add = (value, label, on) => { const o = document.createElement('option'); o.value = value; o.textContent = label; o.selected = on; sel.appendChild(o); };
  add('off', 'Subtitles off', !P.subs.some(s => s.on));
  P.subs.forEach(s => add(s.id, s.label, s.on));
  sel.onchange = () => {
    const s = P.subs.find(x => x.id === sel.value);
    store.set('subs', s ? (s.lang || null) : 'off');
    Native.subtitle(sel.value);
    toast(s ? 'Subtitles: ' + s.label : 'Subtitles off', 1500);
  };
  openSelMenu(sel, $('#p-cc'));
};
$('#p-next').onclick = () => P.cur && P.cur.next && playEpisode(P.cur.next.id);
// Controls fade out while playing; any button on the remote brings them back. Focus returns to the video itself so
// the next press of ◀ ▶ or Select acts on the video rather than on a button nobody can see.
function poke() { P.el.classList.remove('idle'); clearTimeout(P.idleT); P.idleT = setTimeout(() => { if (selMenu) return poke(); if (!v.paused && !$('.p-err', P.el)) { P.el.classList.add('idle'); P.el.focus(); } }, 5000); }
P.el.tabIndex = -1;

async function playMovie(m) {
  closeModal('keep');
  const key = 'movie:' + m.id, p = progress.get(key);
  openPlayer({kind: 'movie', id: m.id, ext: m.x || 'mp4', title: m.t, sub: [m.y, m.g].filter(Boolean).join(' · '), poster: m.p, key,
    resumeAt: p && p.pos > 30 && p.pos < p.dur * 0.94 ? p.pos : 0});
}
async function playEpisode(eid, opts = {}) {
  const e = await api('episode/' + eid);
  closeModal('keep');
  const key = 'ep:' + e.id, p = progress.get(key);
  const d = (await api('show/' + e.show.id)).seasons[e.season].find(x => x.id === e.id);
  openPlayer({kind: 'series', id: e.id, ext: e.x || 'mp4', title: e.show.t, sub: `S${e.season}:E${e.n}${e.t ? ' · ' + e.t : ''}`, poster: e.show.p, key, dur: d && d.d,
    showId: e.show.id, showTitle: e.show.t, season: e.season, n: e.n, next: e.next,
    resumeAt: (opts.resume !== false) && p && p.pos > 30 && p.pos < p.dur * 0.94 ? p.pos : 0});
}
function playLive(c) {
  closeModal('keep');
  openPlayer({kind: 'live', id: c.id, ext: 'ts', live: true, title: cleanChan(c.t), sub: c.now ? `${c.now.t} · until ${clock(c.now.e)}` : c.g});
}

// ---------------------------------------------------------------- remote control: arrow navigation, Back, media keys
window.addEventListener('popstate', () => {
  if (!P.el.classList.contains('hidden') && !(history.state && history.state.player)) closePlayer(true);
  else if (!modal.classList.contains('hidden') && !(history.state && history.state.modal)) closeModal(true);
});
function focusables(root) {
  return $$('button, a[href], select, input, [role=slider]', root).filter(el => { if (el.tabIndex < 0 || el.disabled) return false; const r = el.getBoundingClientRect(); return r.width > 0 && r.height > 0; });
}
function navRoot() { return selMenu ? selMenu : !profilesEl.classList.contains('hidden') ? profilesEl : !menu.classList.contains('hidden') ? menu : !modal.classList.contains('hidden') ? modal : document; }
function spatial(dir, root = navRoot()) {
  const cur = document.activeElement;
  const list = focusables(root);
  if (!cur || cur === document.body || !list.includes(cur)) { const f = list.find(el => el.closest('.hero, .row, .page')) || list[0]; f && f.focus(); return true; }
  const a = cur.getBoundingClientRect(), ax = a.left + a.width / 2, ay = a.top + a.height / 2;
  let best = null, bs = Infinity;
  for (const el of list) {
    if (el === cur) continue;
    const b = el.getBoundingClientRect(), bx = b.left + b.width / 2, by = b.top + b.height / 2;
    const dx = bx - ax, dy = by - ay;
    let main, cross;
    if (dir === 'left') { if (b.right > a.left + 4) continue; main = -dx; cross = Math.abs(dy); }
    else if (dir === 'right') { if (b.left < a.right - 4) continue; main = dx; cross = Math.abs(dy); }
    else if (dir === 'up') { if (b.bottom > a.top + 4) continue; main = -dy; cross = Math.abs(dx); }
    else { if (b.top < a.bottom - 4) continue; main = dy; cross = Math.abs(dx); }
    const score = main + cross * (dir === 'up' || dir === 'down' ? 0.6 : 2.5);
    if (score < bs) { bs = score; best = el; }
  }
  if (!best) return false;
  const vert = dir === 'up' || dir === 'down';
  best.focus({preventScroll: true});
  // TV: moving between rows keeps the focused row mid-screen (clear of the fixed top bar); moving along a row only scrolls sideways.
  best.scrollIntoView({block: vert && !best.closest('#nav, .side, .player, .sel-menu, .acct-menu') ? 'center' : 'nearest', inline: 'nearest', behavior: 'smooth'});
  if (dir === 'up' && best.closest('#nav')) window.scrollTo({top: 0, behavior: 'smooth'});
  return true;
}
// TV: our own list for <select> (sort order, season) since the browser's popup can't be driven with a remote.
let selMenu = null, selFor = null, selAnchor = null;
function openSelMenu(sel, anchor = sel) {   // anchor: what the list hangs off and what gets focus back (the CC button passes itself)
  closeSelMenu(false);
  selFor = sel; selAnchor = anchor;
  selMenu = h(`<div class="sel-menu" role="listbox">${[...sel.options].map((o, i) => `<button class="mi${i === sel.selectedIndex ? ' on' : ''}" data-i="${i}">${esc(o.textContent)}</button>`).join('')}</div>`);
  document.body.appendChild(selMenu);
  const r = anchor.getBoundingClientRect(), mw = selMenu.offsetWidth, mh = selMenu.offsetHeight;
  selMenu.style.left = Math.max(16, Math.min(r.left, innerWidth - mw - 16)) + 'px';
  selMenu.style.top = Math.max(16, Math.min(r.bottom + 6, innerHeight - mh - 16)) + 'px';
  $$('button', selMenu).forEach(b => b.onclick = () => { const s = selFor; closeSelMenu(); s.selectedIndex = +b.dataset.i; s.dispatchEvent(new Event('change', {bubbles: true})); });
  ($('.on', selMenu) || selMenu.firstElementChild).focus();
}
function closeSelMenu(refocus = true) { if (!selMenu) return; const a = selAnchor; selMenu.remove(); selMenu = selFor = selAnchor = null; if (refocus && a && document.contains(a)) a.focus(); }
// TV: text boxes don't pop the on-screen keyboard just because the remote's focus passes over them (inputmode=none);
// it opens when you press Select on the box.
function editInput(el) { el.inputMode = 'text'; el.dataset.editing = 1; if (document.activeElement !== el) el.focus(); setTimeout(() => Native.showKeyboard(), 120); }
let toggledAt = 0;
function toggleEdit(el) {
  if (Date.now() - toggledAt < 400) return;      // Select can arrive both as a key event and from the app (see __tv.select)
  toggledAt = Date.now();
  if (el.dataset.editing) { stopEdit(el); if (el.id === 'search') spatial('down'); } else editInput(el);
}
function stopEdit(el) { delete el.dataset.editing; el.inputMode = 'none'; Native.hideKeyboard(); }
// (The keyboard appearing briefly blurs the whole page, which also fires focusout — only reset once focus has really moved on.)
document.addEventListener('focusout', e => { const el = e.target; if (el.tagName === 'INPUT' && el.dataset.editing) setTimeout(() => { if (document.activeElement !== el) { delete el.dataset.editing; el.inputMode = 'none'; } }, 0); });
const ARROWS = {ArrowLeft: 'left', ArrowRight: 'right', ArrowUp: 'up', ArrowDown: 'down'};
document.addEventListener('keydown', e => {
  const ae = document.activeElement, dir = ARROWS[e.key], select = e.key === 'Enter' || e.key === ' ';
  if (selMenu) { if (dir) { e.preventDefault(); spatial(dir); } poke(); return; }
  if (!P.el.classList.contains('hidden')) {
    poke();
    if (ae && ae.id === 'p-bar') {                              // on the progress bar: ◀ ▶ scrub, ▲ back to the video, ▼ to the buttons
      e.preventDefault();
      if (dir === 'left' || dir === 'right') scrub(dir === 'left' ? -1 : 1);
      else if (dir === 'up') P.el.focus();
      else if (dir === 'down') $('#p-play').focus();
      else if (select) togglePlay();
      return;
    }
    if (ae && ae !== P.el && P.el.contains(ae)) {               // on one of the player's buttons: move between them, Select presses it
      if (dir) { e.preventDefault(); if (!spatial(dir, P.el) && dir !== 'left' && dir !== 'right' && !$('.p-err', P.el)) P.el.focus(); }
      return;
    }
    if (select) { e.preventDefault(); togglePlay(); }           // on the video: Select pauses, ◀ ▶ skip 10 s, ▲ ▼ reach the buttons
    else if (dir === 'left' || dir === 'right') { e.preventDefault(); if (!P.cur?.live) seekTo(curTime() + (dir === 'left' ? -10 : 10)); }
    else if (dir) { e.preventDefault(); const f = $(dir === 'up' ? '#p-back' : P.cur?.live ? '#p-play' : '#p-bar'); if (f) f.focus(); }
    return;
  }
  const tag = ae && ae.tagName;
  if (tag === 'SELECT') {
    if (select) { e.preventDefault(); openSelMenu(ae); return; }
    if (dir) { e.preventDefault(); spatial(dir); return; }
  }
  if (tag === 'INPUT' && !/checkbox|radio|button|submit/.test(ae.type)) {
    // Select on a text box brings up the on-screen keyboard; Select again (or the keyboard's own Done/Search key) puts it away.
    if (e.key === 'Enter') { e.preventDefault(); toggleEdit(ae); return; }
    if (dir === 'left' || dir === 'right') {                                        // ◀ ▶ move the caret until it reaches the end of the text
      let edge = true; try { edge = ae.selectionStart === ae.selectionEnd && ae.selectionStart === (dir === 'left' ? 0 : ae.value.length); } catch {}
      if (!edge) return;
    }
    if (dir) { e.preventDefault(); spatial(dir); }
    return;
  }
  if (!dir) return;
  e.preventDefault();
  if (!spatial(dir) && (dir === 'up' || dir === 'down')) {      // nothing further to focus: just scroll (long text, end of a list)
    const box = !modal.classList.contains('hidden') ? modal : window;
    if (navRoot() === document || box === modal) box.scrollBy({top: dir === 'down' ? 320 : -320, behavior: 'smooth'});
  }
});
// Called by the app for the remote's Back, Menu and media buttons, and when the app is sent to the background.
let navDepth = 0, navBack = false;
window.addEventListener('hashchange', () => { if (navBack) navBack = false; else navDepth++; router(); });
window.__tv = {
  toast,
  // The WebView doesn't pass the remote's Select button to the page while a text box is focused, so the app tells us.
  select() { const ae = document.activeElement; if (ae && ae.tagName === 'INPUT' && !/checkbox|radio|button|submit/.test(ae.type) && P.el.classList.contains('hidden')) toggleEdit(ae); },
  // Back closes whatever is on top, then steps back through the pages; returning false tells the app to exit.
  back() {
    if (selMenu) { closeSelMenu(); return true; }
    if (!P.el.classList.contains('hidden')) { closePlayer(); return true; }
    if (!profilesEl.classList.contains('hidden')) {
      const mode = profilesEl.dataset.mode;
      if (mode === 'edit') { showProfiles(true); return true; }
      if (mode === 'manage') { if (PROFILE.id) { hideProfiles(); router(); } else showProfiles(false); return true; }
      if (PROFILE.id) { hideProfiles(); autoFocus(); return true; }
      return false;
    }
    if (!menu.classList.contains('hidden')) { closeMenu(); $('#avatar-btn').focus(); return true; }
    if (!modal.classList.contains('hidden')) { closeModal(); return true; }
    if (navDepth > 0) { navDepth--; navBack = true; setTimeout(() => { navBack = false; }, 600); history.back(); return true; }
    const name = parseHash().name;
    if (name !== 'home' && name !== '') { navBack = true; setTimeout(() => { navBack = false; }, 600); location.replace('#/'); return true; }
    if (scrollY > 60) { window.scrollTo({top: 0, behavior: 'smooth'}); const f = focusables(view)[0]; if (f) f.focus({preventScroll: true}); return true; }
    return false;
  },
  media(k) {
    if (P.el.classList.contains('hidden') || !P.cur) { if (k === 'menu' && PROFILE.id && profilesEl.classList.contains('hidden') && modal.classList.contains('hidden')) $('#avatar-btn').click(); return; }
    poke();
    if (k === 'playpause') togglePlay();
    else if (k === 'ff' && !P.cur.live) seekTo(curTime() + 30);
    else if (k === 'rw' && !P.cur.live) seekTo(curTime() - 30);
    else if (k === 'next' && P.cur.next) playEpisode(P.cur.next.id);
  },
  hidden() { if (!P.el.classList.contains('hidden')) closePlayer(); else flushProgress(); }
};

// ---------------------------------------------------------------- profiles
const profilesEl = $('#profiles');
let PROFILES = [], COLORS = ['#7c5cff'];
function avatarHtml(p, cls = '') { return `<span class="avatar ${cls}" style="--av:${esc(p.color)}">${esc((p.name || '?').trim().charAt(0).toUpperCase())}</span>`; }
async function loadProfiles() { const d = await api('profiles'); PROFILES = d.profiles; COLORS = d.colors; return PROFILES; }
async function selectProfile(p) {
  flushProgress();
  const data = await api(`profile/${p.id}/data`);
  Object.assign(PROFILE, {id: p.id, name: p.name, color: p.color, data: {progress: data.progress || {}, mylist: data.mylist || []}, pending: {}});
  store.set('profile', p.id); sessionStorage.setItem('ktv.picked', p.id);
  // one-time move of progress saved by the earlier, browser-only version into the first profile
  if (!store.get('migrated', false)) {
    const lp = store.get('progress', null), lm = store.get('mylist', null);
    if ((lp && Object.keys(lp).length) || (lm && lm.length)) {
      const first = PROFILES[0];
      try {
        await postJSON(`/api/profile/${first.id}/import`, {progress: lp || {}, mylist: lm || []});
        if (first.id === p.id) { const d2 = await api(`profile/${p.id}/data`); PROFILE.data = {progress: d2.progress || {}, mylist: d2.mylist || []}; }
        localStorage.removeItem('ktv.progress'); localStorage.removeItem('ktv.mylist');
      } catch {}
    }
    store.set('migrated', true);
  }
  $('#avatar-btn').innerHTML = avatarHtml(p, 'sm');
  $('#avatar-btn').title = p.name;
  hideProfiles();
  router();
}
function hideProfiles() { profilesEl.classList.add('hidden'); document.body.classList.remove('picking'); }
async function showProfiles(manage = false) {
  closeMenu();
  await loadProfiles();
  document.body.classList.add('picking');
  profilesEl.classList.remove('hidden'); profilesEl.dataset.mode = manage ? 'manage' : 'pick';
  profilesEl.innerHTML = `<div class="pf-wrap"><div class="brand big"><span class="brand-mark">K</span><span class="brand-text">Kevin<b>TV</b></span></div>
    <h1>${manage ? 'Manage profiles' : 'Who\u2019s watching?'}</h1><div class="pf-list"></div>
    <div class="btns" style="justify-content:center;margin-top:34px"><button class="btn ${manage ? 'primary' : 'outline'}" id="pf-manage">${manage ? 'Done' : 'Manage profiles'}</button></div></div>`;
  const list = $('.pf-list', profilesEl);
  PROFILES.forEach(p => {
    const b = h(`<button class="pf ${manage ? 'edit' : ''}" aria-label="${esc(p.name)}">${avatarHtml(p, 'xl')}${manage ? '<span class="pf-pen">✎</span>' : ''}<span class="pf-name">${esc(p.name)}</span></button>`);
    b.onclick = () => manage ? editProfile(p) : selectProfile(p);
    list.appendChild(b);
  });
  if (PROFILES.length < 8) {
    const add = h(`<button class="pf add" aria-label="Add profile"><span class="avatar xl add-av">＋</span><span class="pf-name">Add profile</span></button>`);
    add.onclick = () => editProfile(null);
    list.appendChild(add);
  }
  $('#pf-manage').onclick = () => manage && PROFILE.id ? (hideProfiles(), router()) : showProfiles(!manage);
  if (manage && !PROFILE.id) $('#pf-manage').onclick = () => showProfiles(false);
  const f = $('.pf', list); if (f) f.focus();
}
function editProfile(p) {
  const isNew = !p;
  let color = p ? p.color : COLORS[0];
  profilesEl.dataset.mode = 'edit';
  profilesEl.innerHTML = `<div class="pf-wrap pf-edit"><h1>${isNew ? 'Add profile' : 'Edit profile'}</h1>
    <div class="pf-form"><div class="pf-prev">${avatarHtml({name: p ? p.name : 'N', color}, 'xl')}</div>
    <div class="pf-fields"><input id="pf-name" inputmode="none" maxlength="20" placeholder="Name" value="${esc(p ? p.name : '')}" autocomplete="off">
    <div class="muted small" style="margin:14px 0 8px">Avatar color</div><div class="swatches">${COLORS.map(c => `<button class="sw" data-c="${c}" style="--av:${c}" aria-label="Color ${c}"></button>`).join('')}</div>
    <div class="pf-err" id="pf-err"></div></div></div>
    <div class="btns" style="justify-content:center;margin-top:30px"><button class="btn primary" id="pf-save">Save</button><button class="btn outline" id="pf-cancel">Cancel</button>${!isNew && PROFILES.length > 1 ? '<button class="btn outline danger" id="pf-del">Delete profile</button>' : ''}</div></div>`;
  const nameEl = $('#pf-name'), prev = $('.pf-prev');
  const paint = () => { prev.innerHTML = avatarHtml({name: nameEl.value || 'N', color}, 'xl'); $$('.sw').forEach(s => s.classList.toggle('on', s.dataset.c === color)); };
  $$('.sw').forEach(s => s.onclick = () => { color = s.dataset.c; paint(); });
  nameEl.oninput = paint; paint(); if (isNew) editInput(nameEl); else nameEl.focus();
  const err = m => $('#pf-err').textContent = m;
  $('#pf-save').onclick = async () => {
    try {
      const r = isNew ? await postJSON('/api/profiles', {name: nameEl.value, color}) : await postJSON(`/api/profiles/${p.id}`, {name: nameEl.value, color});
      if (!isNew && PROFILE.id === p.id) { PROFILE.name = r.name; PROFILE.color = r.color; $('#avatar-btn').innerHTML = avatarHtml(r, 'sm'); }
      showProfiles(true);
    } catch (e) { err(e.message); }
  };
  $('#pf-cancel').onclick = () => showProfiles(true);
  const del = $('#pf-del');
  if (del) del.onclick = async () => {
    if (!del.dataset.sure) { del.dataset.sure = 1; del.textContent = 'Press again to delete'; err(`Delete ${p.name}? Their Continue Watching and My List will be removed.`); return; }
    try { await postJSON(`/api/profiles/${p.id}/delete`, {}); if (PROFILE.id === p.id) { PROFILE.id = null; store.set('profile', null); sessionStorage.removeItem('ktv.picked'); } showProfiles(true); }
    catch (e) { err(e.message); }
  };
}
// avatar menu (top right)
const menu = $('#acct-menu');
function closeMenu() { menu.classList.add('hidden'); }
$('#avatar-btn').addEventListener('click', async e => {
  e.stopPropagation();
  if (!menu.classList.contains('hidden')) return closeMenu();
  await loadProfiles();
  menu.innerHTML = PROFILES.filter(p => p.id !== PROFILE.id).map(p => `<button class="mi" data-id="${p.id}">${avatarHtml(p, 'sm')}<span>${esc(p.name)}</span></button>`).join('')
    + `<button class="mi" data-act="manage"><span class="mi-ico">✎</span><span>Manage profiles</span></button>`
    + `<button class="mi" data-act="switch"><span class="mi-ico">⇄</span><span>Switch profile</span></button><hr>`
    + `<a class="mi" href="/setup"><span class="mi-ico">⚙</span><span>TV service settings</span></a>`;
  $$('.mi[data-id]', menu).forEach(b => b.onclick = () => { closeMenu(); selectProfile(PROFILES.find(p => p.id === b.dataset.id)); });
  $('.mi[data-act=manage]', menu).onclick = () => showProfiles(true);
  $('.mi[data-act=switch]', menu).onclick = () => showProfiles(false);
  menu.classList.remove('hidden');
  const f = $('.mi', menu); if (f) f.focus();
});
document.addEventListener('click', e => { if (!e.target.closest('.acct')) closeMenu(); });

// ---------------------------------------------------------------- boot
(async function boot() {
  try { STATUS = await (await fetch('/api/status')).json(); } catch { STATUS = {}; }
  setInterval(async () => { try { STATUS = await (await fetch('/api/status')).json(); } catch {} }, 60000);
  try { await loadProfiles(); } catch { PROFILES = []; }
  const picked = sessionStorage.getItem('ktv.picked');
  const p = picked && PROFILES.find(x => x.id === picked);
  if (p) selectProfile(p); else showProfiles(false);   // "Who's watching?" once per browser session
})();
})();
