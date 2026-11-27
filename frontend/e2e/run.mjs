// Real-browser acceptance harness: drives the actual UI at http://localhost:8080 through Chrome DevTools
// Protocol and proves upload resilience by COUNTING the presigned PUT requests per part number.
//
//   cd frontend/e2e && npm install && node run.mjs            # everything
//   node run.mjs login offline                                  # selected scenarios
//
// Needs: the stack running (docker compose up), google-chrome, and the sample files made by
//   scripts/make-sample-video.sh -d 60 --size-mb 150 -o sample/e2e-a.mp4   (and e2e-b.mp4, e2e-g.mp4 -d 20 --size-mb 25)
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import puppeteer from 'puppeteer-core';

const BASE = process.env.BASE ?? 'http://localhost:8080';
const CHROME = process.env.CHROME ?? '/usr/bin/google-chrome';
const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const SAMPLE = path.join(ROOT, 'sample');
const SHOTS = path.join(SAMPLE, 'screenshots');
const UPLOAD_BPS = Number(process.env.UPLOAD_BPS ?? 6 * 1024 * 1024); // throttle so there is time to interrupt
fs.mkdirSync(SHOTS, { recursive: true });

const results = [];
const check = (name, ok, detail = '') => {
  results.push({ name, ok: !!ok, detail });
  console.log(`  ${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`);
  return !!ok;
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function waitFor(fn, { timeout = 30000, interval = 150, what = 'condition' } = {}) {
  const t0 = Date.now();
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() - t0 > timeout) throw new Error(`timeout (${timeout}ms) waiting for ${what}`);
    await sleep(interval);
  }
}

// ---------------------------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------------------------
const tid = (id) => `[data-testid="${id}"]`;
const text = async (page, id) => page.$eval(tid(id), (e) => e.textContent.trim()).catch(() => null);
const partOf = (url) => Number(new URL(url).searchParams.get('partNumber'));
const isPartPut = (r) => r.method() === 'PUT' && r.url().includes('/storage/raw/');

/** Counts presigned part PUTs per part number, as the browser sees them. */
function trackNetwork(page) {
  const t = { reqs: {}, ok: {}, failed: {}, seq: [], partUrlCalls: [], resume: [], completeCalls: 0, status403: 0 };
  const inc = (o, n) => (o[n] = (o[n] ?? 0) + 1);
  page.on('request', (r) => {
    if (isPartPut(r)) { const n = partOf(r.url()); inc(t.reqs, n); t.seq.push({ at: Date.now(), n, ev: 'req' }); }
    if (r.method() === 'POST' && /\/parts\/urls$/.test(r.url())) t.partUrlCalls.push({ at: Date.now(), body: r.postData() });
    if (r.method() === 'POST' && /\/upload\/complete$/.test(r.url())) t.completeCalls++;
  });
  page.on('response', async (r) => {
    const req = r.request();
    if (isPartPut(req)) {
      const n = partOf(req.url());
      if (r.status() === 200) { inc(t.ok, n); t.seq.push({ at: Date.now(), n, ev: 'ok' }); } else if (r.status() === 403) t.status403++;
    }
    if (req.method() === 'GET' && /\/api\/videos\/[^/]+\/upload$/.test(req.url())) {
      try { t.resume.push({ at: Date.now(), ...(await r.json()) }); } catch { /* body gone */ }
    }
  });
  page.on('requestfailed', (r) => { if (isPartPut(r)) inc(t.failed, partOf(r.url())); });
  return t;
}

async function throttle(client, { offline = false, up = UPLOAD_BPS } = {}) {
  await client.send('Network.emulateNetworkConditions', {
    offline, latency: 10, downloadThroughput: -1, uploadThroughput: offline ? 0 : up,
  });
}

async function login(page, user, password, { expectOk = true } = {}) {
  await page.goto(`${BASE}/login`, { waitUntil: 'networkidle0' });
  await page.type(tid('username'), user);
  await page.type(tid('password'), password);
  await page.click(tid('login-submit'));
  if (expectOk) await page.waitForFunction(() => location.pathname === '/videos', { timeout: 15000 });
}

const partsDone = async (page) => {
  const t = await text(page, 'upload-parts'); // "3 / 15"
  return t ? Number(t.split('/')[0]) : 0;
};
const phase = async (page) => page.$eval(tid('upload-panel'), (e) => e.getAttribute('data-phase')).catch(() => null);

async function selectFile(page, file) {
  const input = await page.waitForSelector(tid('file-input'));
  await input.uploadFile(file);
  await page.waitForFunction((sel) => document.querySelector(sel)?.value, {}, tid('title'));
}

async function apiToken(user) {
  const res = await fetch(`${BASE}/api/auth/login`, {
    method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ username: user, password: user }),
  });
  return (await res.json()).accessToken;
}
const api = async (token, p, init = {}) =>
  fetch(`${BASE}${p}`, { ...init, headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json', ...(init.headers ?? {}) } });

const sampleFile = (n) => {
  const f = path.join(SAMPLE, n);
  if (!fs.existsSync(f)) throw new Error(`missing ${f} — generate it with scripts/make-sample-video.sh (see header of run.mjs)`);
  return f;
};

// ---------------------------------------------------------------------------------------------
// scenarios
// ---------------------------------------------------------------------------------------------
const shared = {}; // videoIds etc. passed between scenarios

async function scenarioLogin(browser) {
  console.log('\n(a) login');
  const ctx = await browser.createBrowserContext();
  const page = await ctx.newPage();
  await login(page, 'user', 'wrong-password', { expectOk: false });
  const err = await waitFor(() => text(page, 'login-error'), { what: 'login error', timeout: 10000 });
  check('(a) wrong password shows an error and stays on /login', /invalid/i.test(err) && new URL(page.url()).pathname === '/login', `"${err}"`);
  await page.screenshot({ path: path.join(SHOTS, '1-login-error.png') });

  await page.$eval(tid('password'), (e) => (e.value = ''));
  await page.click(tid('password'), { clickCount: 3 });
  await page.type(tid('password'), 'user');
  await page.click(tid('login-submit'));
  await page.waitForFunction(() => location.pathname === '/videos', { timeout: 15000 });
  const who = await text(page, 'whoami');
  check('(a) user/user logs in and lands on /videos', /user/.test(who ?? ''), `whoami="${who}"`);
  await waitFor(async () => (await page.$(tid('video-grid'))) || (await page.$(tid('empty'))), { what: 'list' });
  await page.screenshot({ path: path.join(SHOTS, '2-videos-list.png'), fullPage: true });

  // guard: unauthenticated deep link redirects to login with returnUrl
  const anon = await (await browser.createBrowserContext()).newPage();
  await anon.goto(`${BASE}/upload`, { waitUntil: 'networkidle0' });
  check('(a) auth guard: /upload without a session redirects to /login', new URL(anon.url()).pathname === '/login', anon.url());
  await anon.close();
  await ctx.close();
}

async function userPage(browser) {
  const ctx = await browser.createBrowserContext();
  const page = await ctx.newPage();
  const client = await page.createCDPSession();
  await login(page, 'user', 'user');
  return { ctx, page, client };
}

async function scenarioOffline(browser) {
  console.log('\n(b) offline mid-upload -> auto-pause -> online -> continue without re-sending done parts');
  const { ctx, page, client } = await userPage(browser);
  const net = trackNetwork(page);
  await page.goto(`${BASE}/upload`, { waitUntil: 'networkidle0' });
  await throttle(client);
  await selectFile(page, sampleFile('e2e-a.mp4'));
  await page.click(tid('start'));
  await page.waitForSelector(tid('upload-panel'));
  await waitFor(async () => (await partsDone(page)) >= 3, { timeout: 90000, what: '>=3 parts done' });
  await page.screenshot({ path: path.join(SHOTS, '3-upload-in-progress.png') });

  const doneBefore = Object.keys(net.ok).map(Number);
  const reqsBeforeOffline = Object.values(net.reqs).reduce((a, b) => a + b, 0);
  await throttle(client, { offline: true });
  await waitFor(async () => (await phase(page)) === 'paused', { timeout: 15000, what: 'auto-pause on offline' });
  const label = await text(page, 'upload-phase');
  check('(b) UI auto-pauses when the browser goes offline', /offline/.test(label ?? ''), `phase chip="${label}"`);
  const bytesAtPause = await text(page, 'upload-bytes');
  await sleep(2500);
  const reqsWhileOffline = Object.values(net.reqs).reduce((a, b) => a + b, 0);
  check('(b) no new PUTs are attempted while offline (after the in-flight ones were aborted)',
    reqsWhileOffline === reqsBeforeOffline, `PUTs before=${reqsBeforeOffline}, after 2.5s offline=${reqsWhileOffline}`);

  await throttle(client);
  await waitFor(async () => (await phase(page)) === 'uploading', { timeout: 20000, what: 'auto-resume on online' });
  check('(b) auto-resumes when the browser comes back online (no click)', true, `bytes at pause: ${bytesAtPause}`);
  await waitFor(async () => (await phase(page)) === 'finished', { timeout: 180000, what: 'upload finished' });

  const count = (o, n) => o[n] ?? 0;
  const parts = Number((await text(page, 'upload-parts')).split('/')[1]);
  const okCounts = Array.from({ length: parts }, (_, i) => count(net.ok, i + 1));
  check('(b) every part got exactly one 200 response overall (none re-sent after success)',
    okCounts.every((c) => c === 1), `parts=${parts}, parts with ok!=1: ${okCounts.map((c, i) => [i + 1, c]).filter(([, c]) => c !== 1).map(([n, c]) => `#${n}:${c}`).join(',') || 'none'}`);
  const resent = doneBefore.filter((n) => count(net.reqs, n) !== 1);
  check('(b) parts completed BEFORE going offline were PUT exactly once',
    resent.length === 0, `done before offline: [${doneBefore.sort((a, b) => a - b)}], re-sent: [${resent}]`);
  const abortedAndRetried = Object.keys(net.reqs).map(Number).filter((n) => net.reqs[n] > 1);
  console.log(`      total PUTs=${Object.values(net.reqs).reduce((a, b) => a + b, 0)} for ${parts} parts; in-flight parts aborted by the outage and re-sent: [${abortedAndRetried}] (failed requests per part: ${JSON.stringify(net.failed)})`);
  check('(b) /upload/complete called once', net.completeCalls === 1, `calls=${net.completeCalls}`);
  check('(b) resume reconciled with the server (GET /upload) before re-sending',
    net.resume.length >= 1, `GET /upload responses: ${net.resume.map((r) => `${r.uploadedParts?.length} uploaded / ${r.missingParts?.length} missing`).join('; ')}`);

  // (d) SSE-driven status: no reload, no navigation
  console.log('\n(d) SSE-driven status after upload');
  const seen = [];
  await waitFor(async () => {
    const t = await text(page, 'video-status');
    if (t && seen[seen.length - 1] !== t) seen.push(t);
    return t === 'READY' || t === 'FAILED';
  }, { timeout: 240000, interval: 100, what: 'READY' });
  await page.screenshot({ path: path.join(SHOTS, '4-upload-ready.png') });
  const processing = seen.filter((s) => /^PROCESSING \d+%$/.test(s));
  const withPct = processing.filter((s) => { const p = Number(s.match(/\d+/)[0]); return p > 0 && p < 100; });
  check('(d) status went UPLOADED -> PROCESSING n% -> READY live (no reload)',
    seen.includes('READY') && processing.length > 0 && withPct.length > 0, `observed: ${seen.join(' → ')}`);
  const href = await page.$eval(tid('watch-link'), (a) => a.getAttribute('href'));
  shared.userVideo = href.split('/').pop();
  shared.userVideoPage = page;
  shared.userCtx = ctx;
  return { ctx, page };
}

async function scenarioRefresh(browser) {
  console.log('\n(c) refresh mid-upload -> re-select same file -> resume only missing parts');
  const { ctx, page, client } = await userPage(browser);
  const net = trackNetwork(page);
  await page.goto(`${BASE}/upload`, { waitUntil: 'networkidle0' });
  await throttle(client);
  const file = sampleFile('e2e-b.mp4');
  await selectFile(page, file);
  await page.click(tid('start'));
  await page.waitForSelector(tid('upload-panel'));
  await waitFor(async () => (await partsDone(page)) >= 4, { timeout: 90000, what: '>=4 parts done' });
  const okBeforeRefresh = Object.keys(net.ok).map(Number).sort((a, b) => a - b);
  const putsBefore = Object.values(net.reqs).reduce((a, b) => a + b, 0);
  const session = await page.evaluate(() => localStorage.getItem('video-demo.upload-sessions'));
  check('(c) session {videoId, uploadId, fingerprint} is persisted in localStorage',
    (() => { try { const s = JSON.parse(session)[0]; return s.videoId && s.uploadId && s.fingerprint; } catch { return false; } })(), session?.slice(0, 160));

  const seqMark = net.seq.length;
  await page.reload({ waitUntil: 'networkidle0' });
  await throttle(client);
  await page.goto(`${BASE}/upload`, { waitUntil: 'networkidle0' });
  const banner = await waitFor(() => text(page, 'resume-banner'), { timeout: 10000, what: 'resume banner' });
  check('(c) after refresh a banner asks to re-select the file', banner.includes('e2e-b.mp4'), banner.replace(/\s+/g, ' ').slice(0, 120));
  await page.screenshot({ path: path.join(SHOTS, '5-resume-banner.png') });

  await selectFile(page, file);
  const willResume = await page.$$eval('.chip', (cs) => cs.some((c) => /will resume/.test(c.textContent)));
  check('(c) re-selecting the same file matches the stored fingerprint ("will resume")', willResume);
  await page.click(tid('start'));
  await waitFor(async () => (await phase(page)) === 'finished', { timeout: 180000, what: 'resumed upload finished' });

  const info = net.resume[0];
  const missingAtResume = new Set(info.missingParts);
  const afterRefreshPuts = net.seq.slice(seqMark).filter((e) => e.ev === 'req').map((e) => e.n);
  const outsideMissing = afterRefreshPuts.filter((n) => !missingAtResume.has(n));
  const parts = info.partCount;
  const resentDone = okBeforeRefresh.filter((n) => (net.reqs[n] ?? 0) !== 1);
  console.log(`      parts=${parts}; done+seen before refresh=[${okBeforeRefresh}]; server said uploaded=${info.uploadedParts.length} missing=${info.missingParts.length}; PUTs after refresh=${afterRefreshPuts.length}`);
  check('(c) GET /upload on resume reported the already-uploaded parts',
    info.uploadedParts.length >= okBeforeRefresh.length, `server uploaded=${info.uploadedParts.length} >= browser-confirmed=${okBeforeRefresh.length}`);
  check('(c) after the refresh ONLY parts the server was missing were PUT',
    outsideMissing.length === 0 && afterRefreshPuts.length <= info.missingParts.length + 0,
    `PUTs after refresh=${afterRefreshPuts.length}, server-missing=${info.missingParts.length}, PUTs outside missing set=[${outsideMissing}]`);
  check('(c) parts completed before the refresh were not re-sent', resentDone.length === 0, `re-sent: [${resentDone}]`);
  const totalOk = Object.values(net.ok).reduce((a, b) => a + b, 0);
  console.log(`      total PUTs=${Object.values(net.reqs).reduce((a, b) => a + b, 0)} (before refresh ${putsBefore}); 200 responses seen by browser=${totalOk}`);
  await ctx.close();
}

async function scenarioPlayer(browser) {
  console.log('\n(e) player');
  const id = shared.userVideo;
  if (!id) throw new Error('needs the READY video from scenario (b)');
  const page = shared.userVideoPage;
  const segs = [];
  page.on('request', (r) => { if (/\/hls\//.test(r.url()) && /\.m4s$/.test(r.url())) segs.push({ at: Date.now(), url: r.url() }); });
  await page.click(tid('watch-link'));
  await page.waitForFunction(() => location.pathname.startsWith('/watch/'), { timeout: 10000 });
  await page.waitForSelector(tid('video'));
  await waitFor(async () => page.$eval(tid('video'), (v) => v.currentTime > 1.5), { timeout: 30000, what: 'currentTime > 1.5' });
  const t1 = await page.$eval(tid('video'), (v) => v.currentTime);
  await sleep(1500);
  const t2 = await page.$eval(tid('video'), (v) => v.currentTime);
  check('(e) video plays: currentTime advances', t2 > t1 + 0.5, `${t1.toFixed(2)}s → ${t2.toFixed(2)}s`);

  const options = await page.$$eval(`${tid('quality')} option`, (o) => o.map((x) => x.textContent.trim()));
  check('(e) quality selector lists Auto/360p/720p/1080p',
    options[0] === 'Auto' && ['360p', '720p', '1080p'].every((q) => options.some((o) => o.startsWith(q))), JSON.stringify(options));
  const autoNow = await text(page, 'current-rendition');
  console.log(`      Auto currently playing: ${autoNow}`);

  const bufs = [];
  for (let i = 0; i < 6; i++) { bufs.push(await text(page, 'buffer')); await sleep(400); }
  check('(e) buffer length is displayed and updates', bufs.every((b) => /^\d+\.\d s$/.test(b)) && new Set(bufs).size > 1 && bufs.some((b) => parseFloat(b) > 0), bufs.join(' | '));
  await page.screenshot({ path: path.join(SHOTS, '6-player.png') });

  const pickLevel = async (prefix) => {
    const value = await page.$$eval(`${tid('quality')} option`, (o, p) => o.find((x) => x.textContent.trim().startsWith(p))?.value, prefix);
    const mark = Date.now();
    await page.select(tid('quality'), value);
    await waitFor(async () => (await text(page, 'current-rendition'))?.startsWith(prefix), { timeout: 20000, what: `rendition ${prefix}` });
    const dir = prefix;
    await waitFor(() => segs.some((s) => s.at >= mark && s.url.includes(`/${dir}/`)), { timeout: 20000, what: `segment requests from ${dir}` });
    const cur = await text(page, 'current-rendition');
    const ct = await page.$eval(tid('video'), (v) => v.currentTime);
    return { cur, ct };
  };
  const r360 = await pickLevel('360p');
  check('(e) selecting 360p switches the level actually playing (label + 360p segments fetched)', true, `now playing "${r360.cur}", t=${r360.ct.toFixed(1)}s`);
  const r1080 = await pickLevel('1080p');
  check('(e) selecting 1080p switches again (label + 1080p segments fetched)', true, `now playing "${r1080.cur}", t=${r1080.ct.toFixed(1)}s`);
  const stillPlaying = await page.$eval(tid('video'), (v) => !v.paused && !v.ended && v.readyState >= 2);
  check('(e) playback continues after switching', stillPlaying);
  await page.select(tid('quality'), '-1');
  await sleep(1000);
  check('(e) back to Auto works', /\(auto\)/.test((await page.$eval('app-watch', (e) => e.textContent)) ?? ''));
  await page.screenshot({ path: path.join(SHOTS, '7-player-1080p.png') });
  await shared.userCtx?.close();
}

async function scenarioVisibility(browser) {
  console.log('\n(f) per-owner visibility');
  const adminTok = await apiToken('admin');
  const userTok = await apiToken('user');
  // create an admin-owned video through the API (single 10 MiB part)
  const f = sampleFile('e2e-g.mp4');
  const size = fs.statSync(f).size;
  const partSize = 10 * 1024 * 1024;
  const init = await (await api(adminTok, '/api/videos', {
    method: 'POST', body: JSON.stringify({ title: 'Admin-only clip', filename: 'admin.mp4', sizeBytes: size, contentType: 'video/mp4', fingerprint: `admin-${Date.now()}` }),
  })).json();
  const fd = fs.openSync(f, 'r');
  const parts = [];
  for (const p of init.parts) {
    const buf = Buffer.alloc(Math.min(partSize, size - (p.partNumber - 1) * partSize));
    fs.readSync(fd, buf, 0, buf.length, (p.partNumber - 1) * partSize);
    const r = await fetch(p.url, { method: 'PUT', body: buf });
    parts.push({ partNumber: p.partNumber, eTag: r.headers.get('etag') });
  }
  fs.closeSync(fd);
  await api(adminTok, `/api/videos/${init.videoId}/upload/complete`, { method: 'POST', body: JSON.stringify({ parts }) });
  shared.adminVideo = init.videoId;

  const userCtx = await browser.createBrowserContext();
  const up = await userCtx.newPage();
  await login(up, 'user', 'user');
  await waitFor(async () => (await up.$(tid('video-grid'))) || (await up.$(tid('empty'))), { what: 'user list' });
  const userIds = await up.$$eval('[data-testid^="video-"]', (els) => els.map((e) => e.getAttribute('data-testid').slice(6)));
  check('(f) user does NOT see the admin-owned video in the UI list', !userIds.includes(init.videoId), `user sees ${userIds.length} video(s)`);
  const direct = await api(userTok, `/api/videos/${init.videoId}`);
  check('(f) user fetching the admin video id directly gets 404', direct.status === 404, `HTTP ${direct.status}`);
  await userCtx.close();

  const adminCtx = await browser.createBrowserContext();
  const ap = await adminCtx.newPage();
  await login(ap, 'admin', 'admin');
  await waitFor(async () => (await ap.$(tid('video-grid'))), { what: 'admin list' });
  const adminIds = await ap.$$eval('[data-testid^="video-"]', (els) => els.map((e) => e.getAttribute('data-testid').slice(6)));
  const owners = await ap.$$eval('.vcard .muted.small', (els) => [...new Set(els.map((e) => e.textContent.trim()).filter((t) => t.startsWith('owner:')))]);
  check('(f) admin sees the admin video AND other users\' videos',
    adminIds.includes(init.videoId) && adminIds.length > 1 && owners.length >= 2, `admin sees ${adminIds.length} videos; owners: ${owners.join(', ')}`);
  await ap.waitForFunction(() => [...document.images].every((i) => i.complete), { timeout: 10000 }).catch(() => {});
  await ap.screenshot({ path: path.join(SHOTS, '8-videos-grid-admin.png'), fullPage: true });
  await adminCtx.close();
}

async function scenarioExpiredUrl(browser) {
  console.log('\n(g) expired presigned URL (403) -> fresh URLs -> success');
  const { ctx, page } = await userPage(browser);
  const net = trackNetwork(page);
  await page.goto(`${BASE}/upload`, { waitUntil: 'networkidle0' });
  await page.setRequestInterception(true);
  let injected = 0;
  const marks = [];
  page.on('request', (r) => {
    if (r.isInterceptResolutionHandled()) return;
    if (isPartPut(r) && partOf(r.url()) === 2 && injected === 0) {
      injected++;
      marks.push(Date.now());
      r.respond({ status: 403, contentType: 'application/xml', body: '<Error><Code>AccessDenied</Code><Message>Request has expired</Message></Error>' });
    } else r.continue();
  });
  await selectFile(page, sampleFile('e2e-g.mp4'));
  await page.click(tid('start'));
  await waitFor(async () => (await phase(page)) === 'finished', { timeout: 120000, what: 'upload finished' });
  const totalParts = Number((await text(page, 'upload-parts')).split('/')[1]);
  const refreshAfter = net.partUrlCalls.filter((c) => c.at >= marks[0]);
  const body = refreshAfter[0] ? JSON.parse(refreshAfter[0].body) : null;
  check('(g) a 403 on a part PUT triggers POST /parts/urls for that part', injected === 1 && refreshAfter.length >= 1 && body?.partNumbers?.includes(2),
    `403 injected=${injected}, POST /parts/urls after it=${refreshAfter.length}, body=${refreshAfter[0]?.body}`);
  check('(g) the part was retried with the fresh URL and the upload finished',
    (net.ok[2] ?? 0) === 1 && Object.keys(net.ok).length === totalParts, `part 2 requests=${net.reqs[2]} (1 fake-403 + 1 real), ok=${net.ok[2]}, parts ok=${Object.keys(net.ok).length}/${totalParts}`);
  await ctx.close();
}

// ---------------------------------------------------------------------------------------------
async function scenarioNetwork(browser) {
  console.log('\n(h) "open on other devices" footer');
  const page = await (await browser.createBrowserContext()).newPage();
  await page.goto(`${BASE}/login`, { waitUntil: 'networkidle0' });
  await waitFor(() => page.$(tid('network-info')), { what: 'network footer', timeout: 10000 });
  const onLogin = await page.$eval(tid('network-info'), (e) => e.textContent.replace(/\s+/g, ' ').trim());
  check('(h) footer is visible on the LOGIN page (before signing in)', /other devices/i.test(onLogin), onLogin.slice(0, 90));

  const urls = await page.$$eval(tid('network-url'), (as) => as.map((a) => a.textContent.trim()));
  const info = await (await fetch(`${BASE}/api/info`)).json();
  check('(h) every network URL listed is a real LAN address with this port', urls.length > 0 &&
    urls.every((u) => /^https?:\/\/(\d{1,3}\.){3}\d{1,3}(:\d+)?$/.test(u) && !/127\.|169\.254\./.test(u)), JSON.stringify(urls));
  check('(h) the footer matches GET /api/info', JSON.stringify(urls) === JSON.stringify(info.networkUrls), `source=${info.source}`);
  check('(h) the API reports the address this browser used', info.currentUrl === BASE, `currentUrl=${info.currentUrl}`);

  // the copy button must work on plain http://<lan-ip> too (navigator.clipboard needs a secure context)
  await page.click(tid('network-copy'));
  let label = '';
  await waitFor(async () => {
    label = await page.$eval(tid('network-copy'), (e) => e.textContent.trim());
    return /copied/i.test(label);
  }, { timeout: 3000, what: 'Copy button feedback' }).catch(() => {});
  check('(h) Copy works (clipboard API or the legacy fallback)', /copied/i.test(label), `button="${label}"`);

  await login(page, 'user', 'user');
  await waitFor(() => page.$(tid('network-info')), { what: 'footer after login' });
  check('(h) footer is also shown after signing in', !!(await page.$(tid('network-info'))));
  await page.screenshot({ path: path.join(SHOTS, '9-network-footer.png'), fullPage: false });
  await page.close();
}

const ALL = {
  login: scenarioLogin,
  offline: scenarioOffline, // also covers (d)
  player: scenarioPlayer, // needs offline's video
  refresh: scenarioRefresh,
  visibility: scenarioVisibility,
  expired: scenarioExpiredUrl,
  network: scenarioNetwork,
};

const wanted = process.argv.slice(2);
const order = wanted.length ? wanted : ['login', 'network', 'offline', 'player', 'refresh', 'visibility', 'expired'];
const browser = await puppeteer.launch({
  executablePath: CHROME,
  headless: true,
  args: ['--no-sandbox', '--autoplay-policy=no-user-gesture-required', '--window-size=1280,900'],
  defaultViewport: { width: 1280, height: 900 },
});
let crashed = false;
try {
  for (const name of order) {
    try {
      await ALL[name](browser);
    } catch (e) {
      crashed = true;
      check(`scenario "${name}" ran to completion`, false, e.message);
      console.error(e.stack);
    }
  }
} finally {
  await browser.close();
}
const failed = results.filter((r) => !r.ok);
console.log(`\n${results.length - failed.length}/${results.length} checks passed`);
failed.forEach((f) => console.log(`  FAILED: ${f.name} — ${f.detail}`));
process.exit(failed.length || crashed ? 1 : 0);
