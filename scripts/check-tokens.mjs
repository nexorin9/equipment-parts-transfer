#!/usr/bin/env node
/**
 * 设计系统机检（令牌纪律 + 图标 + 可读性）
 *
 *   node scripts/check-tokens.mjs
 *
 * 退出码 0 = 全部通过；1 = 有 error。
 * 检查项与 uis/UI_BASELINE.md 的硬约束一一对应：
 *   1. 令牌三层结构完整（原始值层 / 语义层 / 派生层），引用全部可解析、无自环
 *   2. 语义层 tokens.css 零裸值（每个令牌值都是纯 var(--…) 引用）
 *   3. 业务样式层（css / html / js）零裸色值、零裸字号、零裸间距
 *   4. 图标目录内全部为 .svg，manifest 与文件一一对应，无 emoji 当图标
 *   5. 关键前景 / 背景配对满足 WCAG 对比度（正文 4.5:1，焦点环 3:1）
 *   6. 语义四色、字号阶梯、间距栅格、动效四档、圆角、阴影、焦点环齐全
 */

import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  parseRootTokens, resolveAll, countRawValues, refsOf, contrast, sha256, stripComments,
} from './lib/token-utils.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const DS = resolve(ROOT, 'design-system');

const errors = [];
const warnings = [];
const rows = [];

function row(layer, item, value, ok = true) {
  rows.push({ layer, item, value, ok });
  if (!ok) errors.push(`${layer} · ${item}：${value}`);
}

/* ------------------------------------------------------------ 1. 令牌三层结构 */

const primitivesSrc = readFileSync(join(DS, 'primitives.css'), 'utf8');
const tokensSrc = readFileSync(join(DS, 'tokens.css'), 'utf8');
const themePath = join(DS, 'theme.css');
const hasTheme = existsSync(themePath);
const themeSrc = hasTheme ? readFileSync(themePath, 'utf8') : '';

const primitives = parseRootTokens(primitivesSrc, 'primitives.css');
const semantics = parseRootTokens(tokensSrc, 'tokens.css');

row('令牌层', '原始值层 primitives.css 令牌数', `${primitives.tokens.size}`, primitives.stray.length === 0);
if (primitives.stray.length) {
  errors.push(`primitives.css 有声明不在 :root 内：${primitives.stray.join(', ')}`);
}
row('令牌层', '语义层 tokens.css 令牌数', `${semantics.tokens.size}`, semantics.stray.length === 0);
if (semantics.stray.length) {
  errors.push(`tokens.css 有声明不在 :root 内：${semantics.stray.join(', ')}`);
}

// 语义层零裸值：每个令牌值都必须是纯 var(--…) 引用
const impure = [];
for (const [name, value] of semantics.tokens) {
  if (!/^var\(\s*--[a-zA-Z0-9_-]+\s*\)$/.test(value)) impure.push(`${name}=${value}`);
}
row('令牌层', '语义层裸值（令牌值必须是纯 var 引用）', `${impure.length}`, impure.length === 0);
impure.forEach((v) => errors.push(`tokens.css 令牌值不是纯 var 引用：${v}`));

const merged = new Map([...primitives.tokens, ...semantics.tokens]);
const { resolved, problems } = resolveAll(merged);
row('令牌层', 'var() 引用解析问题数', `${problems.length}`, problems.length === 0);
problems.forEach((p) => errors.push(p));

// 派生层：theme.css 必须存在、带 DO NOT EDIT 标记、且指纹与当前源文件一致
row('派生层', 'theme.css 存在', hasTheme ? '是' : '否', hasTheme);
if (hasTheme) {
  row('派生层', 'theme.css 带 DO NOT EDIT 标记', themeSrc.includes('DO NOT EDIT') ? '是' : '否',
    themeSrc.includes('DO NOT EDIT'));
  const fingerprint = sha256(primitivesSrc + '\n' + tokensSrc);
  row('派生层', 'theme.css 内容指纹与源文件一致', themeSrc.includes(`sha256:${fingerprint}`) ? '一致' : '不一致',
    themeSrc.includes(`sha256:${fingerprint}`));
  row('派生层', 'theme.css 含 prefers-reduced-motion 降级块',
    themeSrc.includes('prefers-reduced-motion') ? '是' : '否', themeSrc.includes('prefers-reduced-motion'));
}

/* -------------------------------------------------------- 2. 必需令牌族齐全 */

const REQUIRED = {
  '语义四色（可用 / 拒判 / 待确认 / 保外风险）': ['--state-available', '--state-rejected', '--state-pending', '--state-cost-risk'],
  '字号阶梯（8 级）': ['--text-2xs', '--text-xs', '--text-sm', '--text-base', '--text-lg', '--text-xl', '--text-2xl', '--text-3xl'],
  '间距栅格（8 级）': ['--space-1', '--space-2', '--space-3', '--space-4', '--space-5', '--space-6', '--space-8', '--space-10'],
  '动效四档（120 / 180 / 240 / 320ms）': ['--duration-1', '--duration-2', '--duration-3', '--duration-4'],
  '圆角': ['--radius-sm', '--radius-md', '--radius-lg', '--radius-pill'],
  '阴影': ['--shadow-card', '--shadow-overlay', '--shadow-modal'],
  '焦点环': ['--focus-ring-color', '--focus-ring-width', '--focus-ring-offset'],
  '表面与文字层级': ['--surface-page', '--surface-card', '--text-strong', '--text-body', '--text-secondary'],
  '主色': ['--primary', '--primary-hover', '--primary-active', '--on-primary'],
  '表格密度': ['--table-header-height', '--table-row-height', '--table-row-height-compact'],
};
for (const [group, names] of Object.entries(REQUIRED)) {
  const missing = names.filter((n) => !merged.has(n));
  row('令牌族', group, missing.length ? `缺 ${missing.join(', ')}` : '齐全', missing.length === 0);
}

// 动效四档的时长值必须落在 120 / 180 / 240 / 320
const DURATION_EXPECT = ['120ms', '180ms', '240ms', '320ms'];
['--duration-1', '--duration-2', '--duration-3', '--duration-4'].forEach((n, i) => {
  const v = resolved.get(n);
  row('令牌族', `${n} = ${DURATION_EXPECT[i]}`, v || '缺失', v === DURATION_EXPECT[i]);
});

/* -------------------------------------------------- 3. 业务样式层零裸值 */

const SKIP_DIRS = new Set(['node_modules', 'target', 'build', 'dist', 'coverage', '.git', '.idea', 'out', 'reports', 'logs', '.claude']);
const STYLE_EXT = new Set(['.css', '.html', '.htm', '.js', '.mjs', '.jsx', '.ts', '.tsx', '.vue', '.svelte']);

function walk(dir, acc = []) {
  for (const entry of readdirSync(dir)) {
    if (SKIP_DIRS.has(entry)) continue;
    const full = join(dir, entry);
    let st;
    try { st = statSync(full); } catch { continue; }
    if (st.isDirectory()) walk(full, acc);
    else acc.push(full);
  }
  return acc;
}

const businessFiles = walk(ROOT).filter((f) => {
  const rel = relative(ROOT, f);
  if (rel.startsWith('design-system')) return false;   // 令牌三层，由上面单独检查
  if (rel.startsWith('docs')) return false;            // 文档不是样式
  const dot = rel.lastIndexOf('.');
  return dot >= 0 && STYLE_EXT.has(rel.slice(dot));
});

let bareHits = 0;
const bareSamples = [];
for (const f of businessFiles) {
  const rel = relative(ROOT, f);
  const text = readFileSync(f, 'utf8');
  // 只检查样式声明与内联 style 属性里的值
  const decls = [
    ...[...text.matchAll(/(?:^|[;{])\s*([-a-zA-Z]+)\s*:\s*([^;{}]+)/g)].map((m) => `${m[1]}: ${m[2]}`),
  ];
  const { colors, lengths, samples } = countRawValues(decls.join(';'));
  if (colors || lengths) {
    bareHits += colors + lengths;
    bareSamples.push(`${rel}(色值 ${colors} / 长度 ${lengths}: ${samples.slice(0, 4).join(', ')})`);
  }
}
row('业务样式层', `裸值命中（${businessFiles.length} 个样式文件）`, `${bareHits}`, bareHits === 0);
bareSamples.forEach((s) => errors.push(`业务样式层出现裸值：${s}`));

/* ------------------------------------------------------ 4. 图标与 emoji */

const ICON_DIR = join(DS, 'icons');
const EMOJI_RE = /[\u{1F000}-\u{1FAFF}\u{2600}-\u{26FF}\u{2705}\u{2708}\u{274C}\u{2B50}\u{FE0F}\u{1F1E6}-\u{1F1FF}]/gu;
const TEXT_DINGBAT = new Set(['✓', '✗', '✔', '✘']);

function emojiCount(text) {
  let n = 0;
  for (const m of text.matchAll(EMOJI_RE)) {
    if (!TEXT_DINGBAT.has(m[0])) n += 1;
  }
  return n;
}

let iconFiles = [];
let manifest = null;
if (existsSync(ICON_DIR)) {
  iconFiles = readdirSync(ICON_DIR).filter((f) => f.endsWith('.svg'));
  const manifestPath = join(ICON_DIR, 'manifest.json');
  if (existsSync(manifestPath)) manifest = JSON.parse(readFileSync(manifestPath, 'utf8'));
}
const nonSvg = existsSync(ICON_DIR)
  ? readdirSync(ICON_DIR).filter((f) => !f.endsWith('.svg') && f !== 'manifest.json')
  : [];
row('图标', 'design-system/icons/ 内 .svg 数量', `${iconFiles.length}`, iconFiles.length >= 30);
row('图标', '非 .svg 文件（manifest.json 除外）', nonSvg.length ? nonSvg.join(', ') : '无', nonSvg.length === 0);
const manifestNames = manifest ? Object.keys(manifest.icons || {}) : [];
const manifestMissing = manifestNames.filter((n) => !existsSync(join(ICON_DIR, `${n}.svg`)));
row('图标', 'manifest 与文件一一对应', manifestMissing.length ? `缺 ${manifestMissing.join(', ')}` : '一致',
  manifestMissing.length === 0 && manifestNames.length === iconFiles.length);
const orphan = iconFiles.filter((f) => !manifestNames.includes(f.replace(/\.svg$/, '')));
row('图标', '未登记到 manifest 的图标', orphan.length ? orphan.join(', ') : '无', orphan.length === 0);
row('图标', '图标来源与许可', manifest ? `${manifest.source} / ${manifest.license}` : '缺 manifest',
  Boolean(manifest && manifest.license));

// 项目内 emoji 当图标
let emojiHits = 0;
const emojiFiles = [];
for (const f of walk(ROOT)) {
  const rel = relative(ROOT, f);
  const dot = rel.lastIndexOf('.');
  if (dot < 0) continue;
  const ext = rel.slice(dot);
  if (!['.css', '.html', '.htm', '.js', '.mjs', '.jsx', '.ts', '.tsx', '.vue', '.svelte', '.java', '.svg', '.qss'].includes(ext)) continue;
  const n = emojiCount(readFileSync(f, 'utf8'));
  if (n > 0) { emojiHits += n; emojiFiles.push(`${rel}(${n})`); }
}
row('图标', '项目内 emoji 命中', `${emojiHits}`, emojiHits === 0);
emojiFiles.forEach((f) => errors.push(`项目内检出 emoji（不得当图标）：${f}`));

/* ------------------------------------------------------- 5. 对比度抽检 */

const PAIRS = [
  ['正文主文字 / 页面底', '--text-strong', '--surface-page', 4.5],
  ['正文次级 / 卡片底', '--text-body', '--surface-card', 4.5],
  ['辅助文字 / 卡片底', '--text-secondary', '--surface-card', 4.5],
  ['主按钮文字 / 主色', '--text-on-primary', '--primary', 4.5],
  ['可用 / 可用底', '--state-available', '--state-available-bg', 4.5],
  ['拒判 / 拒判底', '--state-rejected', '--state-rejected-bg', 4.5],
  ['待确认 / 待确认底', '--state-pending', '--state-pending-bg', 4.5],
  ['保外风险 / 保外风险底', '--state-cost-risk', '--state-cost-risk-bg', 4.5],
  ['焦点环 / 页面底', '--focus-ring-color', '--surface-page', 3],
  ['焦点环 / 卡片底', '--focus-ring-color', '--surface-card', 3],
];
for (const [label, fg, bg, min] of PAIRS) {
  const f = resolved.get(fg);
  const b = resolved.get(bg);
  const ratio = f && b ? contrast(f, b) : null;
  const ok = ratio !== null && ratio >= min;
  row('可读性', `${label} ≥ ${min}:1`, ratio === null ? '无法计算' : `${ratio}:1`, ok);
  if (!ok) errors.push(`对比度不达标：${label} = ${ratio}（要求 ≥ ${min}:1）`);
}

/* -------------------------------------------------------------- 输出结果 */

const width = [12, 46, 26];
const line = (cells) => `│ ${cells.map((c, i) => String(c).padEnd(width[i])).join(' │ ')} │`;
console.log('');
console.log(line(['层', '检查项', '结果']));
console.log(`├${'─'.repeat(width[0])}┼${'─'.repeat(width[1])}┼${'─'.repeat(width[2])}┤`);
for (const r of rows) {
  console.log(line([r.layer, r.item, `${r.ok ? '✓' : '✗'} ${r.value}`]));
}
console.log('');

if (warnings.length) {
  console.log('警告：');
  warnings.forEach((w) => console.log(`  ! ${w}`));
  console.log('');
}
if (errors.length) {
  console.error(`机检不通过：${errors.length} 项 error`);
  errors.forEach((e) => console.error(`  ✗ ${e}`));
  process.exit(1);
}
console.log(`机检通过：${rows.length} 项检查全部合格（裸值 0 · emoji 0 · 图标 ${iconFiles.length} 个）`);
