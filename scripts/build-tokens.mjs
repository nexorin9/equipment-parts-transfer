#!/usr/bin/env node
/**
 * 由 primitives.css + tokens.css 生成 design-system/theme.css（派生文件，禁止手改）
 *
 *   node scripts/build-tokens.mjs
 *
 * 生成物头部带 DO-NOT-EDIT 标记与两份源文件的内容指纹；改动令牌后重跑本脚本即可。
 * 校验不通过（未定义引用 / 自环 / 语义层含裸值 / 令牌声明不在 :root 内）一律退出码 1。
 */

import { readFileSync, writeFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import { parseRootTokens, resolveAll, countRawValues, sha256 } from './lib/token-utils.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const DS = resolve(ROOT, 'design-system');

const primitivesPath = resolve(DS, 'primitives.css');
const tokensPath = resolve(DS, 'tokens.css');
const themePath = resolve(DS, 'theme.css');

const primitivesSrc = readFileSync(primitivesPath, 'utf8');
const tokensSrc = readFileSync(tokensPath, 'utf8');

const errors = [];

const primitives = parseRootTokens(primitivesSrc, 'primitives.css');
const semantics = parseRootTokens(tokensSrc, 'tokens.css');

if (primitives.stray.length) {
  errors.push(`primitives.css 有 ${primitives.stray.length} 个令牌声明不在 :root 块内：${primitives.stray.join(', ')}`);
}
if (semantics.stray.length) {
  errors.push(`tokens.css 有 ${semantics.stray.length} 个令牌声明不在 :root 块内：${semantics.stray.join(', ')}`);
}

// 语义层必须零裸值：每个令牌值都只能是 var(--…)
let impure = 0;
for (const [name, value] of semantics.tokens) {
  const refs = [...value.matchAll(/var\(\s*(--[a-zA-Z0-9_-]+)\s*\)/g)];
  if (refs.length !== 1 || !/^var\(\s*--[a-zA-Z0-9_-]+\s*\)$/.test(value)) {
    impure += 1;
    errors.push(`tokens.css 令牌 ${name} 的值不是纯 var(--…) 引用：${value}`);
  }
}

const merged = new Map([...primitives.tokens, ...semantics.tokens]);
const { resolved, problems } = resolveAll(merged);
problems.forEach((p) => errors.push(p));

// 必需令牌族（对应 uis/UI_BASELINE.md 的硬约束）
const REQUIRED = {
  '语义四色（可用/拒判/待确认/保外风险）': [
    '--state-available', '--state-rejected', '--state-pending', '--state-cost-risk',
  ],
  '字号阶梯（8 级）': [
    '--text-2xs', '--text-xs', '--text-sm', '--text-base',
    '--text-lg', '--text-xl', '--text-2xl', '--text-3xl',
  ],
  '间距栅格': ['--space-1', '--space-2', '--space-3', '--space-4', '--space-5', '--space-6', '--space-8', '--space-10'],
  '动效四档': ['--duration-1', '--duration-2', '--duration-3', '--duration-4'],
  '圆角': ['--radius-sm', '--radius-md', '--radius-lg', '--radius-pill'],
  '阴影': ['--shadow-card', '--shadow-overlay', '--shadow-modal'],
  '焦点环': ['--focus-ring-color', '--focus-ring-width', '--focus-ring-offset'],
  '表面与文字层级': ['--surface-page', '--surface-card', '--text-strong', '--text-body', '--text-secondary'],
  '主色': ['--primary', '--primary-hover', '--primary-active', '--on-primary'],
  '表格密度': ['--table-header-height', '--table-row-height', '--table-row-height-compact'],
};
for (const [group, names] of Object.entries(REQUIRED)) {
  const missing = names.filter((n) => !merged.has(n));
  if (missing.length) errors.push(`缺少${group}令牌：${missing.join(', ')}`);
}

if (errors.length) {
  console.error('构建失败：');
  errors.forEach((e) => console.error(`  ✗ ${e}`));
  process.exit(1);
}

/* --------------------------------------------------------------- 生成 theme.css */

const ORDER = [
  '表面与层级', '分隔线', '文字层级', '主色', '语义四色', '字号阶梯', '字重与行高',
  '间距栅格', '圆角', '阴影', '动效四档', '焦点环', '布局尺寸', '字体族与数字',
];

const sectionOf = (name) => {
  if (name.startsWith('--surface-')) return '表面与层级';
  if (name.startsWith('--border-')) return '分隔线';
  if (name.startsWith('--text-')) return '文字层级';
  if (name.startsWith('--state-')) return '语义四色';
  if (name.startsWith('--duration-') || name.startsWith('--ease-')) return '动效四档';
  if (name.startsWith('--focus-')) return '焦点环';
  if (name.startsWith('--radius-')) return '圆角';
  if (name.startsWith('--shadow-')) return '阴影';
  if (name.startsWith('--space-')) return '间距栅格';
  if (name.startsWith('--weight-') || name.startsWith('--leading-')) return '字重与行高';
  if (name.startsWith('--primary') || name === '--on-primary') return '主色';
  if (name.startsWith('--layout-') || name.startsWith('--table-') || name === '--hairline') return '布局尺寸';
  if (name.startsWith('--font-') || name.startsWith('--numeric-')) return '字体族与数字';
  return '其他';
};

const groups = new Map();
for (const [name, value] of resolved) {
  const sec = sectionOf(name);
  if (!groups.has(sec)) groups.set(sec, []);
  groups.get(sec).push([name, value]);
}

const fingerprint = sha256(primitivesSrc + '\n' + tokensSrc);
const lines = [];
lines.push('/* ==========================================================================');
lines.push('   医学装备科备件调拨系统 · 运行时主题（theme.css）');
lines.push('   ------------------------------------------------------------------------');
lines.push('   AUTO-GENERATED —— DO NOT EDIT. 由 scripts/build-tokens.mjs 生成。');
lines.push('   源文件：design-system/primitives.css（原始值层）+ design-system/tokens.css（语义层 · 唯一真源）');
lines.push(`   内容指纹：sha256:${fingerprint}`);
lines.push('   要改令牌请改上面两份源文件后重跑 node scripts/build-tokens.mjs，不要手改本文件。');
lines.push('   ========================================================================== */');
lines.push('');
lines.push(':root {');

const emitted = new Set();
for (const sec of ORDER) {
  const items = groups.get(sec);
  if (!items || !items.length) continue;
  lines.push(`  /* ---- ${sec} ---- */`);
  for (const [name, value] of items) {
    lines.push(`  ${name}: ${value};`);
    emitted.add(name);
  }
  lines.push('');
}
const rest = (groups.get('其他') || []).filter(([n]) => !emitted.has(n));
if (rest.length) {
  lines.push('  /* ---- 其他 ---- */');
  for (const [name, value] of rest) lines.push(`  ${name}: ${value};`);
  lines.push('');
}
lines.push('}');
lines.push('');
lines.push('/* 全局基线：焦点可见（WCAG 2.4.7）—— 禁止 outline: none 了事 */');
lines.push(':where(a, button, input, select, textarea, summary, [tabindex]):focus-visible {');
lines.push('  outline: 2px solid var(--focus-ring-color);');
lines.push('  outline-offset: 2px;');
lines.push('}');
lines.push('');
lines.push('/* 动效降级：尊重系统「减少动态效果」偏好 —— 时长归零，布局不位移 */');
lines.push('@media (prefers-reduced-motion: reduce) {');
lines.push('  :root {');
lines.push('    --duration-1: 0ms;');
lines.push('    --duration-2: 0ms;');
lines.push('    --duration-3: 0ms;');
lines.push('    --duration-4: 0ms;');
lines.push('  }');
lines.push('}');
lines.push('');

const themeSrc = lines.join('\n');
writeFileSync(themePath, themeSrc, 'utf8');

const raw = countRawValues(themeSrc);
console.log('theme.css 生成完成');
console.log(`  源令牌：原始值 ${primitives.tokens.size} · 语义 ${semantics.tokens.size}`);
console.log(`  解析后令牌：${resolved.size}`);
console.log(`  语义层裸值：${impure}（必须为 0）`);
console.log(`  theme.css 令牌声明 ${resolved.size} 条 · 裸色值 ${raw.colors} · 裸长度 ${raw.lengths}`);
console.log(`  内容指纹 sha256:${fingerprint}`);
console.log(`  输出：${themePath}`);
