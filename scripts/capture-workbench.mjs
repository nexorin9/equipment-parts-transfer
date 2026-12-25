#!/usr/bin/env node
/**
 * 工作台渲染取证：四视口真实截图 + 页面内布局自检
 *
 *   node scripts/capture-workbench.mjs
 *
 * 产出：
 *   docs/screenshots/skeleton-*.png     四视口真实渲染截图
 *   docs/screenshots/skeleton-states.png 七态样例整屏截图
 *   reports/ui-audit.json                页面内自检结果（横向溢出 / 被裁内容 / 元素重叠 / 七态 / 裸值）
 *   reports/ui-audit.md                  人读版核对记录
 *
 * 为什么走 CDP 而不是命令行 --window-size：
 *   命令行方式下 Chrome 会把窗口宽度钳到 500（headless 的最小窗口宽），
 *   于是 390 视口实际按 500 排版再裁图，量出来的横向溢出是假的。
 *   这里用 DevTools 协议的 Emulation.setDeviceMetricsOverride 精确设定视口，
 *   截图尺寸 = 排版视口尺寸，所见即所测。
 *
 * 环境变量：
 *   CHROME_BIN   指定浏览器可执行文件（默认取系统 Chrome）
 */

import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { dirname, extname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const WEB_DIR = join(ROOT, 'src', 'main', 'resources', 'web');
const DS_DIR = join(ROOT, 'design-system');
const SHOT_DIR = join(ROOT, 'docs', 'screenshots');
const REPORT_DIR = join(ROOT, 'reports');

const CHROME_CANDIDATES = [
  process.env.CHROME_BIN,
  '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  '/Applications/Chromium.app/Contents/MacOS/Chromium',
  '/usr/bin/google-chrome',
  '/usr/bin/chromium',
  '/usr/bin/chromium-browser',
].filter(Boolean);

const VIEWPORTS = [
  { name: '1440', width: 1440, height: 900 },
  { name: '1024', width: 1024, height: 768 },
  { name: '768', width: 768, height: 1024 },
  { name: '390', width: 390, height: 844 },
];

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.json': 'application/json; charset=utf-8',
};

/* --------------------------------------------------------- 极简 CDP 客户端 */

class Cdp {
  constructor(ws) {
    this.ws = ws;
    this.seq = 0;
    this.pending = new Map();
    this.handlers = [];
    ws.addEventListener('message', (event) => {
      const msg = JSON.parse(typeof event.data === 'string' ? event.data : String(event.data));
      if (msg.id && this.pending.has(msg.id)) {
        const slot = this.pending.get(msg.id);
        this.pending.delete(msg.id);
        if (msg.error) slot.reject(new Error(JSON.stringify(msg.error)));
        else slot.resolve(msg.result);
        return;
      }
      this.handlers.forEach((fn) => fn(msg));
    });
  }

  static async connect(url) {
    const ws = new WebSocket(url);
    await new Promise((resolvePromise, rejectPromise) => {
      ws.addEventListener('open', resolvePromise, { once: true });
      ws.addEventListener('error', rejectPromise, { once: true });
    });
    return new Cdp(ws);
  }

  send(method, params, sessionId) {
    this.seq += 1;
    const id = this.seq;
    const payload = { id, method, params: params || {} };
    if (sessionId) payload.sessionId = sessionId;
    this.ws.send(JSON.stringify(payload));
    return new Promise((resolvePromise, rejectPromise) => {
      this.pending.set(id, { resolve: resolvePromise, reject: rejectPromise });
    });
  }

  waitFor(method, sessionId) {
    return new Promise((resolvePromise) => {
      const fn = (msg) => {
        if (msg.method === method && (!sessionId || msg.sessionId === sessionId)) {
          this.handlers = this.handlers.filter((h) => h !== fn);
          resolvePromise(msg.params);
        }
      };
      this.handlers.push(fn);
    });
  }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/* ------------------------------------------------------------ 静态服务 */

function startServer() {
  const server = createServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    let pathname = decodeURIComponent(url.pathname);
    if (pathname === '/') pathname = '/index.html';

    let file;
    if (pathname === '/assets/theme.css') {
      file = join(DS_DIR, 'theme.css');
    } else if (pathname.startsWith('/assets/icons/')) {
      file = join(DS_DIR, 'icons', pathname.slice('/assets/icons/'.length));
    } else {
      file = join(WEB_DIR, pathname.replace(/^\/+/, ''));
    }

    if (!file.startsWith(ROOT) || !existsSync(file)) {
      res.writeHead(404, { 'content-type': 'text/plain; charset=utf-8' });
      res.end('not found');
      return;
    }
    res.writeHead(200, { 'content-type': MIME[extname(file)] || 'application/octet-stream' });
    res.end(readFileSync(file));
  });

  return new Promise((resolvePromise) => {
    server.listen(0, '127.0.0.1', () => {
      resolvePromise({ server, port: server.address().port });
    });
  });
}

function findChrome() {
  for (const candidate of CHROME_CANDIDATES) {
    if (existsSync(candidate)) return candidate;
  }
  return null;
}

async function freePort() {
  return new Promise((resolvePromise) => {
    const probe = createServer();
    probe.listen(0, '127.0.0.1', () => {
      const port = probe.address().port;
      probe.close(() => resolvePromise(port));
    });
  });
}

async function waitForDevTools(port) {
  for (let i = 0; i < 60; i += 1) {
    try {
      const res = await fetch(`http://127.0.0.1:${port}/json/version`);
      if (res.ok) return await res.json();
    } catch (err) {
      /* 还没起来，继续等 */
    }
    await sleep(250);
  }
  throw new Error('Chrome 调试端口未就绪');
}

/* ------------------------------------------------------------------ 主流程 */

const chrome = findChrome();
if (!chrome) {
  console.error('找不到浏览器可执行文件，请设置 CHROME_BIN 后重试');
  process.exit(1);
}

mkdirSync(SHOT_DIR, { recursive: true });
mkdirSync(REPORT_DIR, { recursive: true });

const { server, port } = await startServer();
const base = `http://127.0.0.1:${port}`;
const profile = mkdtempSync(join(tmpdir(), 'eqparts-chrome-'));
const devtoolsPort = await freePort();

const chromeProc = spawn(chrome, [
  '--headless=new',
  '--disable-gpu',
  '--hide-scrollbars',
  '--force-device-scale-factor=1',
  '--no-first-run',
  '--no-default-browser-check',
  '--disable-extensions',
  `--user-data-dir=${profile}`,
  `--remote-debugging-port=${devtoolsPort}`,
], { stdio: ['ignore', 'ignore', 'pipe'] });

let chromeErr = '';
chromeProc.stderr.on('data', (d) => { chromeErr += d.toString(); });

let results = [];
let statesShot = '';

try {
  const version = await waitForDevTools(devtoolsPort);
  const cdp = await Cdp.connect(version.webSocketDebuggerUrl);
  const { targetId } = await cdp.send('Target.createTarget', { url: 'about:blank' });
  const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true });

  await cdp.send('Page.enable', {}, sessionId);
  await cdp.send('Runtime.enable', {}, sessionId);

  const capture = async (name, width, height, openDrawer) => {
    await cdp.send('Emulation.setDeviceMetricsOverride', {
      width, height, deviceScaleFactor: 1, mobile: false,
    }, sessionId);

    const loaded = cdp.waitFor('Page.loadEventFired', sessionId);
    await cdp.send('Page.navigate', { url: `${base}/index.html?audit=1` }, sessionId);
    await loaded;
    await sleep(400);

    const readAudit = async () => {
      const evaluated = await cdp.send('Runtime.evaluate', {
        expression: "document.getElementById('audit-out').textContent",
        returnByValue: true,
      }, sessionId);
      try {
        return JSON.parse(evaluated.result.value);
      } catch (err) {
        return null;
      }
    };

    let audit = await readAudit();

    const shoot = async (file) => {
      const shot = await cdp.send('Page.captureScreenshot', {
        format: 'png', captureBeyondViewport: false,
        clip: { x: 0, y: 0, width, height, scale: 1 },
      }, sessionId);
      writeFileSync(file, Buffer.from(shot.data, 'base64'));
      return file;
    };

    const file = join(SHOT_DIR, `skeleton-${name}.png`);
    await shoot(file);

    let drawerFile = null;
    if (openDrawer) {
      await cdp.send('Runtime.evaluate', {
        expression: "document.querySelector('[data-action=\"toggle-draft\"]').click()",
      }, sessionId);
      await sleep(500);
      drawerFile = join(SHOT_DIR, `skeleton-drawer-${name}.png`);
      await shoot(drawerFile);
    }

    const actual = audit ? `${audit.viewport.width}×${audit.viewport.height}` : 'n/a';
    console.log(
      `视口 ${name} —— 实际排版 ${actual} · 横向溢出 ${audit ? audit.horizontalOverflow : 'n/a'}`
      + ` · 被裁元素 ${audit && audit.clippedByAncestor ? audit.clippedByAncestor.length : 'n/a'}`
      + ` · 重叠 ${audit ? audit.overlaps.length : 'n/a'} · 截图 ${file.replace(`${ROOT}/`, '')}`
      + (drawerFile ? ` · 抽屉态 ${drawerFile.replace(`${ROOT}/`, '')}` : ''),
    );
    return { name, width, height, file, drawerFile, audit };
  };

  results = [];
  for (const vp of VIEWPORTS) {
    results.push(await capture(`workbench-${vp.name}`, vp.width, vp.height, vp.width <= 768));
  }

  /* 七态样例整屏截图：按该区块在页面中的真实位置裁图，不靠滚动猜位置 */
  const captureStates = async () => {
    const width = 1440;
    const height = 1000;
    await cdp.send('Emulation.setDeviceMetricsOverride', {
      width, height, deviceScaleFactor: 1, mobile: false,
    }, sessionId);
    const loaded = cdp.waitFor('Page.loadEventFired', sessionId);
    await cdp.send('Page.navigate', { url: `${base}/index.html?audit=1` }, sessionId);
    await loaded;
    await sleep(400);

    const rect = await cdp.send('Runtime.evaluate', {
      expression: "JSON.stringify((function(){var e=document.getElementById('states');"
        + "var r=e.getBoundingClientRect();"
        + "return {top:r.top+window.scrollY,height:r.height};})())",
      returnByValue: true,
    }, sessionId);
    const box = JSON.parse(rect.result.value);
    const shot = await cdp.send('Page.captureScreenshot', {
      format: 'png',
      captureBeyondViewport: true,
      clip: { x: 0, y: box.top, width, height: Math.min(box.height, height), scale: 1 },
    }, sessionId);
    const file = join(SHOT_DIR, 'skeleton-states.png');
    writeFileSync(file, Buffer.from(shot.data, 'base64'));
    console.log(`七态样例整屏截图 —— 区块高 ${Math.round(box.height)} · 截图 ${file.replace(`${ROOT}/`, '')}`);
    return { name: 'states', width, height, file, drawerFile: null, audit: null };
  };
  const states = await captureStates();
  statesShot = states.file;

  await cdp.send('Target.closeTarget', { targetId });
} catch (err) {
  console.error(`截图失败：${err.message}`);
  console.error(chromeErr.split('\n').slice(0, 8).join('\n'));
  chromeProc.kill();
  server.close();
  process.exit(1);
}

chromeProc.kill();
server.close();

/* -------------------------------------------------------------- 落盘报告 */

const summary = {
  generatedAt: new Date().toISOString(),
  browser: chrome,
  viewports: results.map((r) => ({
    viewport: `${r.width}×${r.height}`,
    actualViewport: r.audit ? `${r.audit.viewport.width}×${r.audit.viewport.height}` : null,
    screenshot: r.file.replace(`${ROOT}/`, ''),
    drawerScreenshot: r.drawerFile ? r.drawerFile.replace(`${ROOT}/`, '') : null,
    horizontalOverflow: r.audit ? r.audit.horizontalOverflow : null,
    overflowOffenders: r.audit ? r.audit.overflowOffenders : null,
    clippedByAncestor: r.audit ? r.audit.clippedByAncestor : null,
    scrollableOverflow: r.audit ? r.audit.scrollableOverflow : null,
    containerWidths: r.audit ? r.audit.containerWidths : null,
    overlaps: r.audit ? r.audit.overlaps : null,
    sevenStates: r.audit ? r.audit.sevenStates : null,
    focusVisibleRule: r.audit ? r.audit.focusVisibleRule : null,
    reducedMotionRule: r.audit ? r.audit.reducedMotionRule : null,
    keyboard: r.audit ? r.audit.keyboard : null,
    rawValueHits: r.audit ? r.audit.rawValueHits : null,
    emojiHits: r.audit ? r.audit.emojiHits : null,
  })),
  statesScreenshot: statesShot.replace(`${ROOT}/`, ''),
};

writeFileSync(join(REPORT_DIR, 'ui-audit.json'), `${JSON.stringify(summary, null, 2)}\n`, 'utf8');

const md = [];
md.push('# 工作台视觉骨架 · 渲染取证记录');
md.push('');
md.push(`生成时间：${summary.generatedAt}`);
md.push(`渲染引擎：${chrome}（headless，DevTools 协议精确设定视口）`);
md.push('');
md.push('| 视口 | 实际排版 | 截图 | 横向溢出 | 溢出元素 | 被裁元素（hidden 真缺陷） | 表格区横向滚动 | 元素重叠 | 七态齐备 | focus-visible | reduced-motion | 裸值 | emoji |');
md.push('|---|---|---|---|---|---|---|---|---|---|---|---|---|');
for (const v of summary.viewports) {
  const states = v.sevenStates
    ? Object.keys(v.sevenStates).filter((k) => v.sevenStates[k]).length + '/' + Object.keys(v.sevenStates).length
    : 'n/a';
  md.push(`| ${v.viewport} | ${v.actualViewport} | ${v.screenshot} | ${v.horizontalOverflow} | `
    + `${v.overflowOffenders && v.overflowOffenders.length ? v.overflowOffenders.join('；') : '无'} | `
    + `${v.clippedByAncestor && v.clippedByAncestor.length ? v.clippedByAncestor.join('；') : '无'} | `
    + `${v.scrollableOverflow && v.scrollableOverflow.length ? v.scrollableOverflow.length + ' 个（表格区可横向滚动，设计如此）' : '无'} | `
    + `${v.overlaps && v.overlaps.length ? v.overlaps.join('；') : '无'} | ${states} | `
    + `${v.focusVisibleRule ? '有' : '无'} | ${v.reducedMotionRule ? '有' : '无'} | `
    + `${v.rawValueHits} | ${v.emojiHits} |`);
}
md.push('');
md.push(`七态样例整屏截图：${summary.statesScreenshot}`);
md.push('');
writeFileSync(join(REPORT_DIR, 'ui-audit.md'), `${md.join('\n')}\n`, 'utf8');

console.log('');
console.log('报告已落盘');
console.log(`  ${join(REPORT_DIR, 'ui-audit.json')}`);
console.log(`  ${join(REPORT_DIR, 'ui-audit.md')}`);
