#!/usr/bin/env node
/**
 * 合成样例与压力集生成器（Task 24）。
 *
 * 真实院内数据本轮不可得，样例与压力集由确定性合成脚本产出：
 * 脚本化、可重跑、断网自动回落。该生成器只允许写 tests/stress 与 reports，
 * **绝不写 tests/gold** —— 金标准必须人工标注（Task 4 与 Task 43）。
 *
 * 用法：
 *   node scripts/gen-fixtures.mjs [--count N] [--seed S] [--offline]
 *                                 [--fetch] [--fetch-url URL] [--out DIR]
 *
 * 产出：
 *   tests/stress/gen-snapshots.json   N 条 PartsSnapshot（字段分布与脏值比例见参数表）
 *   tests/stress/gen-dirty.csv        真实形态脏数据 CSV（UTF-8）
 *   tests/stress/gen-dirty-gb18030.csv  GB18030 编码变体（有 python 时生成；生僻字货位保真）
 *   reports/fixtures-manifest.json    条数、sha256、脏数据构成比例、离线/联网状态
 *
 * 确定性：固定 seed → 逐字节一致输出（mulberry32 PRNG + 固定键序序列化）。
 */
import { mkdirSync, readFileSync, writeFileSync, existsSync, statSync, readdirSync } from 'node:fs';
import { resolve, dirname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';
import { spawnSync } from 'node:child_process';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');

// ---------------------------------------------------------------------------
// 参数表：字段分布与脏值比例（写进 manifest，机检可核对）
// ---------------------------------------------------------------------------
const PARAMS = {
  models: ['BS-200', 'XS-800', 'CL-1200'],
  suffixes: ['A', 'B', 'C'],
  warehouses: ['城东库', '城南库', '城北库', '城西库'],
  vendors: ['示例医疗', '示例医疗设备有限公司', '联合生物'],
  rareLocations: ['城东库·龘区·靐号架', '城南库·靐区·龘号架'],
  dirtyRatio: {
    reservedMissing: 0.08,      // 占用量缺失（库存系统未维护）
    onHandNegative: 0.04,       // 负在库
    skuLeadingZeroLost: 0.06,   // 件号前导零丢失（Excel 当数字）
    warrantyMissing: 0.05,      // 保修起止缺失
    reservedGreaterThanOnHand: 0.03, // 脏占用
    inTransitPresent: 0.12,     // 有在途
    rareCharLocation: 0.10,     // 生僻字货位
    longContractNo: 0.02,       // 超长合同号
    fullWidthAssetNo: 0.02,     // 全角资产号
    duplicateRow: 0.03,         // 重复行（同物异名/同件号不同库位）
  },
  longContract: 'HT-SUPERLONG-压力集超长合同号不截断校验样例'.padEnd(220, '样'),
};

// ---------------------------------------------------------------------------
// 确定性 PRNG（mulberry32）
// ---------------------------------------------------------------------------
function mulberry32(seed) {
  let a = seed >>> 0;
  return function () {
    a |= 0; a = (a + 0x6D2B79F5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function pick(rnd, arr) {
  return arr[Math.floor(rnd() * arr.length)];
}

function maybe(rnd, ratio) {
  return rnd() < ratio;
}

// ---------------------------------------------------------------------------
// 生成 N 条 PartsSnapshot
// ---------------------------------------------------------------------------
function generateSnapshots(count, seed) {
  const rnd = mulberry32(seed);
  const rows = [];
  // 精确 count 条：重复行占额（不追加超出 --count）。
  while (rows.length < count) {
    const i = rows.length;
    const model = pick(rnd, PARAMS.models);
    const suffix = pick(rnd, PARAMS.suffixes);
    let assetNo = `EQ-GEN-${String(1000 + i)}`;
    if (maybe(rnd, PARAMS.dirtyRatio.fullWidthAssetNo)) {
      assetNo = toFullWidth(assetNo);
    }
    let sku = `00${String(88000 + Math.floor(rnd() * 400))}`;
    if (maybe(rnd, PARAMS.dirtyRatio.skuLeadingZeroLost)) {
      sku = sku.replace(/^0+/, ''); // 前导零丢失
    }
    let onHand = Math.floor(rnd() * 9);
    if (maybe(rnd, PARAMS.dirtyRatio.onHandNegative)) {
      onHand = -(Math.floor(rnd() * 3) + 1);
    }
    let reserved = null;
    const roll = rnd();
    if (roll < PARAMS.dirtyRatio.reservedMissing) {
      reserved = null; // 占用缺失
    } else if (roll < PARAMS.dirtyRatio.reservedMissing + PARAMS.dirtyRatio.reservedGreaterThanOnHand) {
      reserved = (onHand < 0 ? 2 : onHand) + Math.floor(rnd() * 3) + 1; // 脏占用
    } else {
      reserved = Math.floor(rnd() * Math.max(1, onHand + 1));
    }
    const hasWarranty = !maybe(rnd, PARAMS.dirtyRatio.warrantyMissing);
    const location = maybe(rnd, PARAMS.dirtyRatio.rareCharLocation)
      ? pick(rnd, PARAMS.rareLocations)
      : `${pick(rnd, PARAMS.warehouses)}·${pick(rnd, ['A', 'B', 'C'])}区·${1 + Math.floor(rnd() * 9)}号架`;
    rows.push({
      woNo: `WO-GEN-${1000 + Math.floor(i / 3)}`,
      assetNo,
      model,
      suffix,
      serialNo: `SN-GEN-${String(i).padStart(5, '0')}`,
      sku,
      onHand,
      reserved,
      inTransitEta: maybe(rnd, PARAMS.dirtyRatio.inTransitPresent)
        ? `2026-1${1 + Math.floor(rnd() * 8)}-${1 + Math.floor(rnd() * 9)}`
        : '',
      location,
      warrantyFrom: hasWarranty ? '2026-01-01' : '',
      warrantyTo: hasWarranty ? '2026-12-31' : '',
      vendor: pick(rnd, PARAMS.vendors),
      contractNo: maybe(rnd, PARAMS.dirtyRatio.longContractNo)
        ? PARAMS.longContract
        : `HT-GEN-${10000 + i}`,
    });
    // 重复行：约 3%（同物异名或同件号不同库位），占额不追加。
    if (rows.length < count && maybe(rnd, PARAMS.dirtyRatio.duplicateRow)) {
      const dup = { ...rows[rows.length - 1] };
      dup.location = `${pick(rnd, PARAMS.warehouses)}·D区·9号架`;
      if (rnd() < 0.5) {
        dup.sku = `${dup.sku}-BOX`; // 同物异名：包装单位写法
      }
      rows.push(dup);
    }
  }
  return rows;
}

function toFullWidth(s) {
  let out = '';
  for (const ch of s) {
    const code = ch.codePointAt(0);
    if (code >= 0x21 && code <= 0x7E) {
      out += String.fromCodePoint(code + 0xFEE0);
    } else {
      out += ch;
    }
  }
  return out;
}

// ---------------------------------------------------------------------------
// CSV（UTF-8 + GB18030 变体）
// ---------------------------------------------------------------------------
const CSV_HEADERS = ['工单号', '资产编号', '机型', '后缀', '序列号', '备件料号',
  '在库量', '已占用', '在途到货', '库位', '保修起', '保修止', '承保厂商', '合同号'];

function csvEscape(v) {
  const s = v == null ? '' : String(v);
  return /[",\n]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s;
}

function rowsToCsv(rows) {
  const lines = [CSV_HEADERS.join(',')];
  for (const r of rows) {
    lines.push([
      r.woNo, r.assetNo, r.model, r.suffix, r.serialNo, r.sku,
      r.onHand == null ? '' : r.onHand,
      r.reserved == null ? '' : r.reserved,
      r.inTransitEta, r.location, r.warrantyFrom, r.warrantyTo, r.vendor, r.contractNo,
    ].map(csvEscape).join(','));
  }
  return lines.join('\n') + '\n';
}

/** GB18030 变体：有 python 就转（生僻字货位字节级保真），没有就跳过并提示。 */
function writeGb18030Variant(csvPath, gbPath) {
  const py = process.env.PYTHON_CMD || 'python';
  const script = [
    'import pathlib, sys',
    'data = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")',
    'pathlib.Path(sys.argv[2]).write_bytes(data.encode("gb18030"))',
  ].join('\n');
  const conv = spawnSync(py, ['-c', script, csvPath, gbPath],
    { encoding: 'utf8', timeout: 15_000 });
  if (conv.status === 0 && existsSync(gbPath)) {
    return true;
  }
  console.warn('[gen-fixtures] 未找到可用的 python，跳过 GB18030 变体（UTF-8 主文件已含生僻字货位，'
    + '字节级保真由 Java 适配器测试守住）');
  return false;
}

// ---------------------------------------------------------------------------
// 白名单校验：只允许 tests/stress 与 reports；绝不触碰 tests/gold
// ---------------------------------------------------------------------------
function assertAllowedPath(p) {
  const rootNorm = normalize(root).replace(/\\/g, '/');
  const abs = normalize(resolve(p)).replace(/\\/g, '/');
  if (!abs.startsWith(rootNorm + '/')) {
    throw new Error(`白名单校验拒绝：只能写项目目录内（${p}）`);
  }
  const rel = abs.substring(rootNorm.length + 1);
  if (rel.includes('gold') || rel.startsWith('tests/gold')) {
    throw new Error(`白名单校验拒绝：生成器不得触碰金标准目录（${rel}）`);
  }
  if (!(rel.startsWith('tests/stress') || rel.startsWith('reports'))) {
    throw new Error(`白名单校验拒绝：只允许写 tests/stress/ 与 reports/（${rel}）`);
  }
}

// ---------------------------------------------------------------------------
// 主流程
// ---------------------------------------------------------------------------
function parseArgs(argv) {
  const opts = { count: 500, seed: 20261123, offline: true, fetch: false, fetchUrl: null, outDir: null };
  for (let i = 0; i < argv.length; i++) {
    switch (argv[i]) {
      case '--count':
        opts.count = Math.max(1, parseInt(argv[++i], 10));
        break;
      case '--seed':
        opts.seed = parseInt(argv[++i], 10) >>> 0;
        break;
      case '--offline':
        opts.offline = true;
        break;
      case '--fetch':
        opts.fetch = true;
        opts.offline = false;
        break;
      case '--fetch-url':
        opts.fetchUrl = argv[++i];
        break;
      case '--out':
        opts.outDir = argv[++i];
        break;
      default:
        console.error(`[gen-fixtures] 未知参数：${argv[i]}`);
        process.exit(2);
    }
  }
  return opts;
}

const opts = parseArgs(process.argv.slice(2));

// --fetch：拉公开设备目录类 CSV；失败或断网自动回落本地生成并打印提示。
let fetchedRows = null;
if (opts.fetch) {
  const url = opts.fetchUrl || 'https://example.invalid/device-catalog.csv';
  try {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 5000);
    const resp = await fetch(url, { signal: controller.signal });
    clearTimeout(timer);
    if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
    const text = await resp.text();
    fetchedRows = text.split('\n').slice(1).filter((l) => l.trim()).length;
    console.log(`[gen-fixtures] 联网拉取成功：${url}（${fetchedRows} 行参考）`);
  } catch (e) {
    console.log(`[gen-fixtures] 联网拉取失败/断网（${e.message}），自动回落本地生成`);
    fetchedRows = null;
  }
} else {
  console.log('[gen-fixtures] 离线生成（默认；--fetch 可拉公开设备目录，失败自动回落）');
}

const stressDir = opts.outDir ? resolve(opts.outDir) : join(root, 'tests', 'stress');
try {
  assertAllowedPath(stressDir);
} catch (e) {
  console.error('[gen-fixtures] ' + e.message);
  process.exit(3);
}
mkdirSync(stressDir, { recursive: true });

const snapshots = generateSnapshots(opts.count, opts.seed);
const jsonPath = join(stressDir, 'gen-snapshots.json');
const csvPath = join(stressDir, 'gen-dirty.csv');
const gbPath = join(stressDir, 'gen-dirty-gb18030.csv');
for (const p of [jsonPath, csvPath]) {
  try {
    assertAllowedPath(p);
  } catch (e) {
    console.error('[gen-fixtures] ' + e.message);
    process.exit(3);
  }
}

const jsonText = JSON.stringify(snapshots, null, 2) + '\n';
writeFileSync(jsonPath, jsonText, 'utf8');
const csvText = rowsToCsv(snapshots);
writeFileSync(csvPath, csvText, 'utf8');
const gbOk = writeGb18030Variant(csvPath, gbPath);

const sha256 = (p) => createHash('sha256').update(readFileSync(p)).digest('hex');
const manifest = {
  generatedBy: 'scripts/gen-fixtures.mjs',
  seed: opts.seed,
  count: snapshots.length,
  offline: !opts.fetch,
  fetchedReferenceRows: fetchedRows,
  files: [
    { path: 'tests/stress/gen-snapshots.json', sha256: sha256(jsonPath), bytes: statSync(jsonPath).size },
    { path: 'tests/stress/gen-dirty.csv', sha256: sha256(csvPath), bytes: statSync(csvPath).size },
    ...(gbOk ? [{ path: 'tests/stress/gen-dirty-gb18030.csv', sha256: sha256(gbPath), bytes: statSync(gbPath).size }] : []),
  ],
  dirtyComposition: PARAMS.dirtyRatio,
  note: '压力集为确定性合成数据，只做规模与鲁棒性验证，不得用于任何准确率声明；'
    + '金标准见 tests/gold/（人工标注）。生成器白名单：只写 tests/stress 与 reports。',
};
const manifestPath = join(root, 'reports', 'fixtures-manifest.json');
try {
  assertAllowedPath(manifestPath);
} catch (e) {
  console.error('[gen-fixtures] ' + e.message);
  process.exit(3);
}
mkdirSync(dirname(manifestPath), { recursive: true });
writeFileSync(manifestPath, JSON.stringify(manifest, null, 2) + '\n', 'utf8');

console.log(`[gen-fixtures] 生成 ${snapshots.length} 条（seed=${opts.seed}）`);
console.log(`[gen-fixtures] sha256(json)   = ${manifest.files[0].sha256}`);
console.log(`[gen-fixtures] sha256(csv)    = ${manifest.files[1].sha256}`);
if (gbOk) console.log(`[gen-fixtures] sha256(gb18030) = ${manifest.files[2].sha256}`);
console.log(`[gen-fixtures] manifest 落盘 reports/fixtures-manifest.json`);