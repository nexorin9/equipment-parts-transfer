#!/usr/bin/env node
/**
 * 惊艳点同题计时对照（Task 13 · bench-baseline）。
 *
 * 人工基线：电话 / 微信群往返查件号、占用与保没保 —— spec.md §7 的 40 分钟
 * （2400 秒）为文档化参照值（本轮不重新实测，报告里如实标注）。
 * 本产品：窗口内一次提问 → 草稿 → 逐条确认 → 递交拿回执号，本机实测秒数。
 *
 * 做法：起一个本地 ITSM 替身（只在 bench/测试层）+ 真实拉起 Main（文件投递形态，
 * inbox 放 tests/samples 的真实形态导出），走真实 HTTP API 计时。
 *
 * 用法（项目子目录下）：
 *   node scripts/bench-baseline.mjs
 * 依赖：JAVA_HOME（或 PATH 里的 java）、mvn（或 MVN_CMD 环境变量）、target/classes 已编译。
 * 输出：reports/bench-baseline.md（含实测秒数与压缩比）。
 */
import { spawn, spawnSync } from 'node:child_process';
import { copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import http from 'node:http';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const MANUAL_BASELINE_SECONDS = 40 * 60; // spec.md §7：40 分钟人工基线（参照值）

function fail(msg) {
  console.error('[bench] ' + msg);
  process.exit(1);
}

const nowMs = () => Number(process.hrtime.bigint() / 1_000_000n);

// ---- 1) ITSM 替身（测试层；真实协议 = POST dispatch-requests → 回执号） ----
let itsmPosts = 0;
const itsm = http.createServer((req, res) => {
  if (req.method === 'POST' && req.url.includes('/dispatch-requests')) {
    itsmPosts += 1;
    req.on('data', () => { /* 丢弃请求体，计数即可 */ });
    req.on('end', () => {
      res.writeHead(201, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({
        receiptNo: 'RCPT-BENCH-' + String(itsmPosts).padStart(3, '0'),
        acceptedAt: new Date().toISOString(),
        state: 'ACCEPTED',
      }));
    });
    return;
  }
  res.writeHead(404, { 'Content-Type': 'application/json' });
  res.end('{"error":"not found"}');
});
await new Promise((r) => itsm.listen(0, '127.0.0.1', r));
const itsmPort = itsm.address().port;

// ---- 2) 临时工作区：data/ + inbox/（放真实形态导出样例） ----
const work = mkdtempSync(join(tmpdir(), 'eqparts-bench-'));
const dataDir = join(work, 'data');
const inboxDir = join(work, 'inbox', 'wo');
mkdirSync(dataDir, { recursive: true });
mkdirSync(inboxDir, { recursive: true });
copyFileSync(join(root, 'tests', 'samples', 'parts-export-001.xlsx'),
  join(inboxDir, 'parts-export-001.xlsx'));
const requestDoc = JSON.parse(
  readFileSync(join(root, 'tests', 'samples', 'wo-request-001.json'), 'utf8'));

// ---- 3) classpath：mvn dependency:build-classpath（缓存于临时目录） ----
const mvn = process.env.MVN_CMD || 'mvn';
const cpFile = join(work, 'cp.txt');
const mvnRun = spawnSync(mvn, [
  '-q', 'dependency:build-classpath', `-Dmdep.outputFile=${cpFile}`,
], { cwd: root, encoding: 'utf8', shell: true, timeout: 120_000 });
if (mvnRun.status !== 0) {
  itsm.close();
  rmSync(work, { recursive: true, force: true });
  fail('mvn dependency:build-classpath 失败：' + String(mvnRun.stderr || mvnRun.stdout || '').slice(-400));
}
const deps = readFileSync(cpFile, 'utf8').trim();
const classpath = [join(root, 'target', 'classes'), deps]
  .join(process.platform === 'win32' ? ';' : ':');

// ---- 4) 拉起真实应用（文件投递形态 + ITSM 替身） ----
const javaBin = process.env.JAVA_HOME
  ? join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java')
  : 'java';
const child = spawn(javaBin, [
  '-Dfile.encoding=UTF-8', '-Djava.awt.headless=true',
  '-cp', classpath, 'io.hospital.eqparts.shell.Main',
  '--port', '0', '--no-tray', '--data-dir', dataDir, '--inbox', inboxDir,
], {
  cwd: root,
  env: {
    ...process.env,
    ITSM_API_BASE_URL: `http://127.0.0.1:${itsmPort}/`,
    ITSM_API_TOKEN: 'bench-token',
  },
  stdio: ['ignore', 'pipe', 'pipe'],
});

let appPort = null;
let stdoutBuf = '';
child.stdout.on('data', (chunk) => {
  stdoutBuf += chunk.toString('utf8');
  const m = stdoutBuf.match(/http:\/\/127\.0\.0\.1:(\d+)/);
  if (m) appPort = Number(m[1]);
});

let result = null;
try {
  // ---- 5) 等待服务就绪 ----
  const deadline = Date.now() + 20_000;
  while (Date.now() < deadline && !appPort) {
    await new Promise((r) => setTimeout(r, 200));
  }
  if (!appPort) fail('应用未报告端口');
  const readyDeadline = Date.now() + 15_000;
  while (Date.now() < readyDeadline) {
    try {
      const resp = await fetch(`http://127.0.0.1:${appPort}/api/state`);
      if (resp.ok) break;
    } catch { /* 还没起来 */ }
    await new Promise((r) => setTimeout(r, 250));
  }

  const post = (path, body) => fetch(`http://127.0.0.1:${appPort}${path}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  }).then((r) => r.json());

  // 5.1 一次提问 → 草稿（只问样例里唯一可判的件号 0088005）
  let t0 = nowMs();
  const created = await post('/api/threads', {
    woNo: requestDoc.woNo,
    assetNo: requestDoc.assetNo,
    serialNo: requestDoc.serialNo,
    model: requestDoc.model,
    suffix: requestDoc.suffix,
    faultDate: requestDoc.faultDate,
    warehouse: '',
    items: [{ sku: '0088005', qty: 1 }],
  });
  const draftMs = nowMs() - t0;
  if (!created.threadId || !created.draft) {
    fail('提问→草稿失败：' + JSON.stringify(created).slice(0, 300));
  }
  const threadId = created.threadId;
  const verdict = created.draft.conclusions && created.draft.conclusions[0].verdict;
  if (verdict !== 'ACCEPT') fail(`样例件号应判 ACCEPT，实际 ${verdict}`);

  // 5.2 逐条确认
  t0 = nowMs();
  await post(`/api/threads/${threadId}/confirm`,
    { sku: '0088005', checked: true, costConfirmed: false, operator: 'bench' });
  const confirmMs = nowMs() - t0;

  // 5.3 切递交模式
  t0 = nowMs();
  await post(`/api/threads/${threadId}/mode`, { mode: 'EDIT' });
  const modeMs = nowMs() - t0;

  // 5.4 递交 → 回执号
  t0 = nowMs();
  const submitted = await post(`/api/threads/${threadId}/submit`, { operator: 'bench' });
  const submitMs = nowMs() - t0;
  if (!submitted.submitted || !submitted.receiptNo) {
    fail('递交失败：' + JSON.stringify(submitted).slice(0, 300));
  }
  if (itsmPosts !== 1) fail(`ITSM 替身应只收到 1 张单，实际 ${itsmPosts}`);

  result = {
    draftMs, confirmMs, modeMs, submitMs,
    totalMs: draftMs + confirmMs + modeMs + submitMs,
    receiptNo: submitted.receiptNo,
  };
} catch (err) {
  fail(String(err && err.message ? err.message : err));
} finally {
  child.kill();
  itsm.close();
  try { rmSync(work, { recursive: true, force: true }); } catch { /* 清理失败不致命 */ }
}

if (!result) process.exit(1);

const sec = (ms) => (ms / 1000).toFixed(2);
const ratio = Math.round(MANUAL_BASELINE_SECONDS / (result.totalMs / 1000));

const md = `# 惊艳点同题计时对照（bench · 首轮）

> 复现命令：\`node scripts/bench-baseline.mjs\`（需 JAVA_HOME / mvn / 已编译的 target/classes）
> 测量方式：真实拉起应用（文件投递形态 + 本地 ITSM 替身），走真实 HTTP API 计时。

## 人工基线（参照值，未本轮重测）

电话 / 微信群往返查件号、占用与保没保：**40 分钟（2400 秒）** —— spec.md §7 文档化基线。
院内现状：维修工程师到场发现可能缺件时，平均花 20–40 分钟问库管、问同事在途、翻合同看保没保。

## 本产品实测（本机，单次提问到草稿与递交）

| 阶段 | 耗时（秒） |
|---|---|
| 一次提问 → 带出处草稿（取数 + 判定 + 落盘） | ${sec(result.draftMs)} |
| 逐条确认 | ${sec(result.confirmMs)} |
| 切递交模式 | ${sec(result.modeMs)} |
| 递交 → 回执号（${result.receiptNo}） | ${sec(result.submitMs)} |
| **合计** | **${sec(result.totalMs)}** |

**压缩比：约 ${ratio} 倍**（2400 秒 → ${sec(result.totalMs)} 秒）。

## 诚实标注

- 人工基线 40 分钟是 spec.md §7 的文档化参照值，本轮**未重新实测**（无真实院内通话样本）。
- 本产品秒数是**本机实测**（文件投递形态 + ITSM 替身）：真实部署下取数走院内接口/只读库，
  网络往返会计入；替身只省外部系统，不省产品自身处理时间。
- 每条结论的出处（库存行号 / 在途单号 / 保修条款）见草稿 JSON 的 evidenceRefs[]，可点回原文。
`;

const outPath = join(root, 'reports', 'bench-baseline.md');
mkdirSync(dirname(outPath), { recursive: true });
writeFileSync(outPath, md, 'utf8');
console.log(`[bench] 提问→草稿 ${sec(result.draftMs)}s · 确认 ${sec(result.confirmMs)}s · `
  + `模式 ${sec(result.modeMs)}s · 递交 ${sec(result.submitMs)}s · 合计 ${sec(result.totalMs)}s`);
console.log(`[bench] 人工基线 2400s vs 本产品 ${sec(result.totalMs)}s → 约 ${ratio} 倍`);
console.log('[bench] 落盘 ' + outPath);