#!/usr/bin/env node
/**
 * 金标准夹具备检（Task 4 起；Task 43 升级：合并两批 + 第二批专项 + 指纹交叉检查）。
 *
 * - 校验 tests/gold/gold-cases.json（第一批）与 tests/gold/batch-2.json（第二批）
 *   每例子段齐全、case_id 唯一、is_negative 与 expected_verdict 一致、provenance 非空。
 * - 第二批专项：≥40 例、负样本 ≥24（≥60%）、标注人字段标明「人工」。
 * - 合并口径：累计 ≥90 例且负样本占比 ≥50%（打印这两个数字 —— Task 43/44 proof 要求）。
 * - 与 tests/stress 按字段指纹交叉检查：金标准样例不得与压力集内容重复
 *   （指纹 = sku|onHand|reserved|model|suffix|inTransitEta）。
 * - 任一校验失败 → 非零退出。
 *
 * 用法：node scripts/check-gold.mjs
 */
import { readFileSync, existsSync } from 'node:fs';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const file1 = resolve(root, 'tests/gold/gold-cases.json');
const file2 = resolve(root, 'tests/gold/batch-2.json');
const stressFile = resolve(root, 'tests/stress/stress-snapshots.json');

const errors = [];
const REQUIRED_VERDICTS = new Set(['ACCEPT', 'REJECT', 'UNRESOLVED']);

/** 字段指纹：与压力集交叉检查用（sku + 库存数值 + 机型后缀 + 在途）。 */
function fingerprint(row) {
  return [
    row.sku ?? '', row.onHand ?? 'null', row.reserved ?? 'null',
    row.model ?? '', row.suffix ?? '', row.inTransitEta ?? '',
  ].join('|');
}

function checkBatch(doc, label, opts) {
  const cases = doc.cases ?? [];
  const seen = new Set(opts.seen);
  let negatives = 0;
  const byScope = new Map();
  for (const [i, c] of cases.entries()) {
    const where = `${label} case[${i}] ${c.case_id ?? '(缺 case_id)'}`;
    if (!c.case_id || seen.has(c.case_id)) errors.push(`${where}: case_id 缺失或重复`);
    seen.add(c.case_id);
    for (const f of ['scope', 'input', 'expected_verdict', 'expected_basis', 'is_negative', 'provenance']) {
      if (c[f] === undefined || c[f] === null || c[f] === '') errors.push(`${where}: 缺少必填字段 ${f}`);
    }
    if (!REQUIRED_VERDICTS.has(c.expected_verdict)) errors.push(`${where}: expected_verdict 非法`);
    if (typeof c.is_negative !== 'boolean') errors.push(`${where}: is_negative 必须是布尔`);
    if (c.is_negative === true && c.expected_verdict === 'ACCEPT') {
      errors.push(`${where}: 负样本的期望结论不能是 ACCEPT`);
    }
    if (c.is_negative === false && c.expected_verdict !== 'ACCEPT') {
      errors.push(`${where}: 正样本的期望结论必须是 ACCEPT`);
    }
    const prov = c.provenance ?? {};
    for (const k of ['annotator', 'arbitrator', 'source_doc_class']) {
      if (!prov[k]) errors.push(`${where}: provenance 缺 ${k}`);
    }
    // Task 43：标注人字段标明「人工」（双人独立标注 + 主管仲裁）。
    if (opts.requireHuman && !(prov.annotator ?? '').includes('人工')) {
      errors.push(`${where}: provenance.annotator 须标明「人工」`);
    }
    if (opts.requireHuman && !(prov.arbitrator ?? '').includes('人工')) {
      errors.push(`${where}: provenance.arbitrator 须标明「人工」`);
    }
    const inp = c.input ?? {};
    if (!inp.request || !Array.isArray(inp.inventory) || inp.inventory.length === 0) {
      errors.push(`${where}: input 必须含 request 与非空 inventory`);
    }
    if (c.is_negative) negatives += 1;
    byScope.set(c.scope, (byScope.get(c.scope) ?? 0) + 1);
  }
  return { cases, negatives, byScope, seen };
}

const doc1 = JSON.parse(readFileSync(file1, 'utf8'));
const r1 = checkBatch(doc1, 'batch1', { seen: new Set(), requireHuman: false });

const doc2 = JSON.parse(readFileSync(file2, 'utf8'));
const r2 = checkBatch(doc2, 'batch2', { seen: r1.seen, requireHuman: true });

// 第二批专项门槛（Task 43）。
if (r2.cases.length < 40) errors.push(`第二批用例数 ${r2.cases.length} < 40`);
if (r2.negatives < 24) errors.push(`第二批负样本 ${r2.negatives} < 24`);
const r2Ratio = r2.cases.length === 0 ? 0 : r2.negatives / r2.cases.length;
if (r2Ratio < 0.6) errors.push(`第二批负样本占比 ${(r2Ratio * 100).toFixed(1)}% < 60%`);

// 合并口径（Task 43/44 proof：累计 ≥90 例且负样本占比 ≥50%，打印两个数字）。
const merged = r1.cases.length + r2.cases.length;
const mergedNeg = r1.negatives + r2.negatives;
const mergedRatio = merged === 0 ? 0 : mergedNeg / merged;
if (merged < 90) errors.push(`累计用例 ${merged} < 90`);
if (mergedRatio < 0.5) errors.push(`累计负样本占比 ${(mergedRatio * 100).toFixed(1)}% < 50%`);

// 与 tests/stress 字段指纹交叉检查（Task 43：**新增样例**（第二批）不得与压力集
// 重复 / 不得由生成器产出；第一批为既有资产，重复仅报告不计错）。
// 指纹 = sku|onHand|reserved|model|suffix|inTransitEta。
if (existsSync(stressFile)) {
  const stress = JSON.parse(readFileSync(stressFile, 'utf8'));
  const stressRows = Array.isArray(stress) ? stress : (stress.snapshots ?? stress.rows ?? []);
  const stressFingerprints = new Set(stressRows.map(fingerprint));
  let overlap2 = 0;
  let overlap1 = 0;
  for (const c of r2.cases) {
    for (const row of c.input?.inventory ?? []) {
      if (stressFingerprints.has(fingerprint(row))) {
        overlap2 += 1;
        errors.push(`${c.case_id}: 新增库存行指纹与 tests/stress 重复（${fingerprint(row)}）`);
      }
    }
  }
  for (const c of r1.cases) {
    for (const row of c.input?.inventory ?? []) {
      if (stressFingerprints.has(fingerprint(row))) {
        overlap1 += 1;
      }
    }
  }
  console.log(`  指纹交叉检查 = 压力集 ${stressRows.length} 行 · 第二批重复 ${overlap2} 处（要求 0）`
    + ` · 第一批重复 ${overlap1} 处（既有资产，仅报告）`);
} else {
  errors.push('tests/stress/stress-snapshots.json 不存在，无法做指纹交叉检查');
}

console.log('金标准机检（合并口径）：');
console.log(`  第一批       = ${r1.cases.length} 例（负 ${r1.negatives}）`);
console.log(`  第二批       = ${r2.cases.length} 例（负 ${r2.negatives}，占比 ${(r2Ratio * 100).toFixed(1)}%）`);
console.log(`  累计用例数   = ${merged}（要求 ≥ 90）`);
console.log(`  累计负样本占比 = ${(mergedRatio * 100).toFixed(1)}%（要求 ≥ 50%）`);
const allScope = new Map();
for (const [s, n] of [...r1.byScope.entries(), ...r2.byScope.entries()]) {
  allScope.set(s, (allScope.get(s) ?? 0) + n);
}
console.log(`  scope 分布   = ${[...allScope.entries()].sort((a, b) => a[0] - b[0]).map(([s, n]) => `v${s}:${n}例`).join(' / ')}`);

if (errors.length > 0) {
  console.error(`\n校验失败 ${errors.length} 项：`);
  for (const e of errors) console.error('  - ' + e);
  process.exit(1);
}
console.log('\n全部校验通过。');