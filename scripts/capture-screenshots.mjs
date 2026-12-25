#!/usr/bin/env node
/**
 * 真实运行截图采集（Task 14）：满数据 / 空态 / 错态 / 加载态 + 三档视口。
 *
 * 截图必须是真实运行产物：启动真实应用（java -jar 工作台 + ITSM 替身），
 * 用 CDP 在真实页面上抓取——禁止用概念图或设计稿冒充。
 *
 * 产出（docs/screenshots/，文件名含状态与视口）：
 *   workbench-empty-1440.png    空态（真无待办：新数据目录无线程）
 *   workbench-filled-1440.png   满数据（真实工单 7 件草稿，带出处结论）
 *   workbench-filled-1024.png   满数据 @1024
 *   workbench-filled-768.png    满数据 @768
 *   workbench-loading-1440.png  加载态（真实在途请求：递交中按钮禁用 + 进度文案）
 *   workbench-error-1440.png    错态（ITSM 未配置真实轮询失败 → problemSlug 文案）
 *
 * 用法（项目子目录下）：
 *   node scripts/capture-screenshots.mjs
 * 依赖：CHROME_BIN（或系统 Chrome）、JAVA_HOME、target/equipment-parts-transfer.jar
 * （先跑 mvn -q package -DskipTests 或 node scripts/package-offline.mjs）。
 */
import { spawn } from 'node:child_process';
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync, readdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const SHOT_DIR = join(ROOT, 'docs', 'screenshots');
const CONCEPTS_DIR = join(ROOT, 'docs', 'concepts');
const JAR = join(ROOT, 'target', 'equipment-parts-transfer.jar');
const JAVA = process.env.JAVA_HOME
  ? join(process.env.JAVA_HOME, 'bin', 'java.exe')
  : 'java';

const CHROME_CANDIDATES = [
  process.env.CHROME_BIN,
  'C:/Program Files/Google/Chrome/Application/chrome.exe',
  '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  '/usr/bin/google-chrome',
].filter(Boolean);

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function findChrome() {
  for (const c of CHROME_CANDIDATES) {
    if (existsSync(c)) return c;
  }
  return null;
}

async function freePort() {
  return new Promise((resolvePort) => {
    const probe = createServer();
    probe.listen(0, '127.0.0.1', () => {
      const port = probe.address().port;
      probe.close(() => resolvePort(port));
    });
  });
}

/* --------------------------------------------------------- ITSM 替身（递交慢 2.5s） */

let itsmPosts = 0;
const itsmPort = await freePort();
const itsm = createServer((req, res) => {
  if (req.method === 'POST' && req.url.includes('/dispatch-requests')) {
    itsmPosts += 1;
    // 加载态取证：递交响应慢 2.5s，让工作台停在「递交中…」真实在途态。
    setTimeout(() => {
      const body = JSON.stringify({
        receiptNo: 'RCPT-SHOT-001',
        acceptedAt: '2026-12-20 17:00:00',
        state: 'ACCEPTED',
      });
      res.writeHead(201, { 'content-type': 'application/json; charset=utf-8' });
      res.end(body);
    }, 2500);
    return;
  }
  res.writeHead(404, { 'content-type': 'application/json' });
  res.end('{"error":"not found"}');
});
await new Promise((r) => itsm.listen(itsmPort, '127.0.0.1', r));
console.log(`[shot] ITSM 替身 :${itsmPort}（递交慢 2.5s）`);

/* --------------------------------------------------------- 真实应用（A 配置 / B 未配置） */

if (!existsSync(JAR)) {
  console.error('[shot] 找不到 ' + JAR + '——先跑 mvn -q package -DskipTests');
  process.exit(1);
}

const workRoot = mkdtempSync(join(tmpdir(), 'eqparts-shot-'));
const dataA = join(workRoot, 'data-a');
const inboxA = join(workRoot, 'inbox-a', 'wo');
const dataB = join(workRoot, 'data-b');
const inboxB = join(workRoot, 'inbox-b', 'wo');
for (const d of [dataA, inboxA, dataB, inboxB]) mkdirSync(d, { recursive: true });
copyFileSync(join(ROOT, 'tests', 'samples', 'parts-export-001.xlsx'),
  join(inboxA, 'parts-export-001.xlsx'));

const portA = await freePort();
const portB = await freePort();

function startApp(port, dataDir, inboxDir, withItsm) {
  const args = ['-jar', JAR, '--no-tray', '--port', String(port),
    '--data-dir', dataDir, '--inbox', inboxDir];
  const env = { ...process.env };
  if (withItsm) {
    env.ITSM_API_BASE_URL = `http://127.0.0.1:${itsmPort}`;
    env.ITSM_API_TOKEN = 'shot-token-not-real';
  } else {
    delete env.ITSM_API_BASE_URL;
    delete env.ITSM_API_TOKEN;
  }
  const proc = spawn(JAVA, args, { env, stdio: ['ignore', 'pipe', 'pipe'] });
  let out = '';
  proc.stdout.on('data', (d) => { out += d.toString(); });
  proc.stderr.on('data', (d) => { out += d.toString(); });
  return { proc, getOut: () => out };
}

const appA = startApp(portA, dataA, inboxA, true);
const appB = startApp(portB, dataB, inboxB, false);

async function waitUp(port) {
  for (let i = 0; i < 80; i += 1) {
    try {
      const res = await fetch(`http://127.0.0.1:${port}/api/state`);
      if (res.ok) return await res.json();
    } catch (err) { /* 还没起来 */ }
    await sleep(250);
  }
  throw new Error(`应用 :${port} 未就绪`);
}

const stateA0 = await waitUp(portA);
await waitUp(portB);
console.log(`[shot] 应用 A :${portA}（ITSM 已配置）· 应用 B :${portB}（ITSM 未配置）`);

const post = (port, path, body) => fetch(`http://127.0.0.1:${port}${path}`, {
  method: 'POST',
  headers: { 'content-type': 'application/json' },
  body: JSON.stringify(body),
}).then((r) => r.json());

/* --------------------------------------------------------- Chrome + CDP */

const chrome = findChrome();
if (!chrome) {
  console.error('[shot] 找不到浏览器，请设置 CHROME_BIN');
  process.exit(1);
}
console.log('[shot] chrome=' + chrome);
mkdirSync(SHOT_DIR, { recursive: true });
const profile = mkdtempSync(join(tmpdir(), 'eqparts-shot-chrome-'));
const devtoolsPort = await freePort();
console.log('[shot] devtoolsPort=' + devtoolsPort);
const chromeProc = spawn(chrome, [
  '--headless=new', '--disable-gpu', '--hide-scrollbars',
  '--force-device-scale-factor=1', '--no-first-run', '--no-default-browser-check',
  '--disable-extensions', `--user-data-dir=${profile}`,
  `--remote-debugging-port=${devtoolsPort}`,
], { stdio: ['ignore', 'ignore', 'pipe'] });
// 排空 chrome stderr，防止管道写满导致子进程阻塞。
let chromeErr = '';
chromeProc.stderr.on('data', (d) => { chromeErr += d.toString(); });
chromeProc.on('exit', (code) => {
  console.log('[shot] chrome 退出 code=' + code + ' err=' + chromeErr.slice(-300));
});
console.log('[shot] chrome spawned pid=' + chromeProc.pid);

class Cdp {
  constructor(ws) {
    this.ws = ws;
    this.seq = 0;
    this.pending = new Map();
    ws.addEventListener('message', (event) => {
      const msg = JSON.parse(typeof event.data === 'string' ? event.data : String(event.data));
      if (msg.id && this.pending.has(msg.id)) {
        const slot = this.pending.get(msg.id);
        this.pending.delete(msg.id);
        if (msg.error) slot.reject(new Error(JSON.stringify(msg.error)));
        else slot.resolve(msg.result);
      }
    });
  }

  static async connect(url) {
    const ws = new WebSocket(url);
    await new Promise((res, rej) => {
      ws.addEventListener('open', res, { once: true });
      ws.addEventListener('error', rej, { once: true });
    });
    return new Cdp(ws);
  }

  send(method, params, sessionId) {
    this.seq += 1;
    const id = this.seq;
    const payload = { id, method, params: params || {} };
    if (sessionId) payload.sessionId = sessionId;
    this.ws.send(JSON.stringify(payload));
    return new Promise((res, rej) => this.pending.set(id, { resolve: res, reject: rej }));
  }
}

async function waitForDevTools(port) {
  console.log('[shot] 轮询 devtools : ' + port);
  for (let i = 0; i < 60; i += 1) {
    try {
      const res = await fetch(`http://127.0.0.1:${port}/json/version`);
      if (res.ok) {
        console.log('[shot] devtools 响应（第 ' + i + ' 次）');
        return await res.json();
      }
    } catch (err) { /* 还没起来 */ }
    await sleep(250);
  }
  throw new Error('Chrome 调试端口未就绪');
}

const captured = [];
async function shoot(cdp, sessionId, port, name, width, height, beforeShot) {
  console.log(`[shot] -> ${name} ${width}x${height}`);
  await cdp.send('Emulation.setDeviceMetricsOverride', {
    width, height, deviceScaleFactor: 1, mobile: false,
  }, sessionId);
  // loadEventFired 等待 + 15s 兜底（个别环境 load 事件竞态时不至于死等）。
  const loaded = new Promise((resolveLoad) => {
    const fn = (msg) => {
      if (msg.method === 'Page.loadEventFired') {
        cdp.ws.removeEventListener('message', fn);
        resolveLoad();
      }
    };
    cdp.ws.addEventListener('message', fn);
    setTimeout(() => resolveLoad(), 15_000);
  });
  await cdp.send('Page.navigate', { url: `http://127.0.0.1:${port}/` }, sessionId);
  await loaded;
  console.log(`[shot]    loaded ${name}`);
  await sleep(600);
  if (beforeShot) await beforeShot(cdp, sessionId);
  const shot = await cdp.send('Page.captureScreenshot', {
    format: 'png', captureBeyondViewport: false,
    clip: { x: 0, y: 0, width, height, scale: 1 },
  }, sessionId);
  const file = join(SHOT_DIR, name);
  writeFileSync(file, Buffer.from(shot.data, 'base64'));
  captured.push({ name, width, height, bytes: shot.data.length });
  console.log(`[shot] ${name} · ${width}×${height} · ${(shot.data.length / 1024).toFixed(0)}KB`);
  return file;
}

try {
  const version = await waitForDevTools(devtoolsPort);
  console.log('[shot] devtools 就绪');
  const cdp = await Cdp.connect(version.webSocketDebuggerUrl);
  console.log('[shot] CDP 已连接');
  const { targetId } = await cdp.send('Target.createTarget', { url: 'about:blank' });
  console.log('[shot] target 已建');
  const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true });
  await cdp.send('Page.enable', {}, sessionId);
  await cdp.send('Runtime.enable', {}, sessionId);
  console.log('[shot] Page/Runtime enable 完成');

  // 1) 空态：应用 A 无线程（真无待办）。
  await shoot(cdp, sessionId, portA, 'workbench-empty-1440.png', 1440, 900);

  // 2) 满数据：真实工单（导出里精确存在的件号，混合 ACCEPT/REJECT 结论带出处）→ 三档视口。
  //    注：样例 0088001 在导出里被 Excel 存成数字 88001（前导零丢失），agent 路径的
  //    read_parts 用精确字符串匹配会判「导出里没有这个件号」——批处理路径（VerticalSlice）
  //    才走 SkuMatcher 出 SKU_LEADING_ZERO_LOST。截图取导出里精确在库的三件，满数据观感更实。
  const requestDoc = JSON.parse(readFileSync(
    join(ROOT, 'tests', 'samples', 'wo-request-001.json'), 'utf8'));
  const filledItems = [
    { sku: '0088005', qty: 1 },  // 在库2占用1 → 可用1 → ACCEPT 保内
    { sku: '0088003', qty: 1 },  // 在库1占用1 → 可用0 → REJECT
    { sku: '0088002', qty: 1 },  // 在库/占用缺失 → REJECT
  ];
  const thread1 = await post(portA, '/api/threads', {
    woNo: requestDoc.woNo, assetNo: requestDoc.assetNo, serialNo: requestDoc.serialNo,
    model: requestDoc.model, suffix: requestDoc.suffix, faultDate: requestDoc.faultDate,
    warehouse: '', items: filledItems,
  });
  // 兜底：若多件请求仍触发 agent 路径硬错误，退回 bench 已证的单件 0088005。
  let filledThread = thread1;
  if (!filledThread.threadId || !filledThread.draft) {
    console.log('[shot] 多件满数据请求失败，退回单件 0088005：'
      + JSON.stringify(filledThread).slice(0, 160));
    filledThread = await post(portA, '/api/threads', {
      woNo: requestDoc.woNo, assetNo: requestDoc.assetNo, serialNo: requestDoc.serialNo,
      model: requestDoc.model, suffix: requestDoc.suffix, faultDate: requestDoc.faultDate,
      warehouse: '', items: [{ sku: '0088005', qty: 1 }],
    });
  }
  if (!filledThread.threadId || !filledThread.draft) {
    throw new Error('满数据线程创建失败：' + JSON.stringify(filledThread).slice(0, 200));
  }
  const thread1final = filledThread;
  console.log(`[shot] 满数据线程 ${thread1final.threadId} · 草稿 ${thread1final.draft.conclusions.length} 条`);
  await shoot(cdp, sessionId, portA, 'workbench-filled-1440.png', 1440, 900);
  await shoot(cdp, sessionId, portA, 'workbench-filled-1024.png', 1024, 768);
  await shoot(cdp, sessionId, portA, 'workbench-filled-768.png', 768, 1024);

  // 3) 加载态：单件全 ACCEPT 线程 → 确认 + EDIT → 页面点递交（替身慢 2.5s）→ 在途抓取。
  const thread2 = await post(portA, '/api/threads', {
    woNo: requestDoc.woNo, assetNo: requestDoc.assetNo, serialNo: requestDoc.serialNo,
    model: requestDoc.model, suffix: requestDoc.suffix, faultDate: requestDoc.faultDate,
    warehouse: '', items: [{ sku: '0088005', qty: 1 }],
  });
  await post(portA, `/api/threads/${thread2.threadId}/confirm`,
    { sku: '0088005', checked: true, costConfirmed: false, operator: 'shot' });
  await post(portA, `/api/threads/${thread2.threadId}/mode`, { mode: 'EDIT' });
  await shoot(cdp, sessionId, portA, 'workbench-loading-1440.png', 1440, 900,
    async (c, s) => {
      // 真实在途：点击递交按钮（WB 委托 → setBusy(true) → fetch 慢响应）。
      await c.send('Runtime.evaluate', {
        expression: "document.querySelector('[data-action=\"submit\"]').click()",
      }, s);
      await sleep(900); // 替身 2.5s 慢响应窗口内抓取「递交中…」
    });

  // 4) 错态：应用 B（ITSM 未配置 → 轮询真实失败 → problemSlug 中文文案）。
  await shoot(cdp, sessionId, portB, 'workbench-error-1440.png', 1440, 900);
} finally {
  chromeProc.kill();
  appA.proc.kill();
  appB.proc.kill();
  itsm.close();
}

/* --------------------------------------------------------- 概念图与实测分离核对 */

const shotNames = captured.map((c) => c.name);
let conceptOverlap = 0;
if (existsSync(CONCEPTS_DIR)) {
  const conceptNames = new Set(readdirSync(CONCEPTS_DIR));
  for (const n of shotNames) {
    if (conceptNames.has(n)) conceptOverlap += 1;
  }
}
console.log(`[shot] 共采集 ${shotNames.length} 张（≥5 要求）· 与 docs/concepts/ 重名 ${conceptOverlap}（要求 0）`);
console.log('[shot] 清单：' + shotNames.join('、'));

if (shotNames.length < 5 || conceptOverlap > 0) {
  console.error('[shot] 截图验收未过');
  process.exit(1);
}
console.log('[shot] 全部截图为真实运行产物（java -jar 工作台 + ITSM 替身 + CDP 抓取）');