// Acceptance #2 in a REAL browser: upload a 1 GB+ file through the UI and show that the API container never
// sees the bytes (network counters) and its memory stays flat.
//
//   node big-upload.mjs ../../sample/big-1150mb.mp4
import { exec, execSync } from 'node:child_process';
import path from 'node:path';
import puppeteer from 'puppeteer-core';

const BASE = process.env.BASE ?? 'http://localhost:8080';
const FILE = path.resolve(process.argv[2] ?? '../../sample/big-1150mb.mp4');
const API = process.env.API_CONTAINER ?? 'video-platform-video-api-1';
const NGINX = process.env.NGINX_CONTAINER ?? 'video-platform-nginx-1';
const tid = (id) => `[data-testid="${id}"]`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const stats = (c) => execSync(`docker stats --no-stream --format '{{.NetIO}} | {{.MemUsage}}' ${c}`).toString().trim();
const peakMem = [];
// async exec on purpose: `docker stats` takes ~2 s and execSync would block the event loop that drives Chrome
let sampling = false;
const sampler = setInterval(() => {
  if (sampling) return;
  sampling = true;
  exec(`docker stats --no-stream --format '{{.MemUsage}}' ${API}`, (err, out) => {
    sampling = false;
    if (!err) peakMem.push(parseFloat(out));
  });
}, 1000);

console.log('before  api  :', stats(API));
console.log('before  nginx:', stats(NGINX));

const browser = await puppeteer.launch({ executablePath: '/usr/bin/google-chrome', headless: true,
  args: ['--no-sandbox'], defaultViewport: { width: 1280, height: 900 } });
const page = await browser.newPage();
page.setDefaultNavigationTimeout(90000);
await page.goto(`${BASE}/login`, { waitUntil: 'networkidle0' });
await page.type(tid('username'), 'user');
await page.type(tid('password'), 'user');
await page.click(tid('login-submit'));
await page.waitForFunction(() => location.pathname === '/videos', { timeout: 15000 });
await page.goto(`${BASE}/upload`, { waitUntil: 'networkidle0' });
await (await page.waitForSelector(tid('file-input'))).uploadFile(FILE);
await page.waitForFunction((s) => document.querySelector(s)?.value, {}, tid('title'));
const t0 = Date.now();
await page.click(tid('start'));

let last = '';
for (;;) {
  const parts = await page.$eval(tid('upload-parts'), (e) => e.textContent.trim()).catch(() => '');
  const speed = await page.$eval(tid('upload-speed'), (e) => e.textContent.trim()).catch(() => '');
  const line = `parts ${parts}  ${speed}`;
  if (line !== last && /0$|5$/.test(parts.split('/')[0].trim())) { console.log('  ', line); last = line; }
  const st = await page.$eval(tid('video-status'), (e) => e.textContent.trim()).catch(() => '');
  if (/UPLOADED|PROCESSING|READY/i.test(st)) { console.log(`  upload finished in ${((Date.now() - t0) / 1000).toFixed(1)}s, UI status: ${st}`); break; }
  if (Date.now() - t0 > 600000) throw new Error('timeout');
  await sleep(500);
}
clearInterval(sampler);
await sleep(2000);
console.log('after   api  :', stats(API));
console.log('after   nginx:', stats(NGINX));
if (peakMem.length) console.log(`api memory samples during upload (MiB): n=${peakMem.length} min=${Math.min(...peakMem)} max=${Math.max(...peakMem)}`);
await browser.close();
