#!/usr/bin/env node
/**
 * 图标雪碧图生成器
 *
 *   node scripts/build-icon-sprite.mjs
 *
 * 作用：把 design-system/icons/*.svg（Lucide，ISC）转成一枚内联雪碧图，
 * 写进 src/main/resources/web/index.html 的 ICON_SPRITE 标记之间。
 *
 * 为什么要有这一步：
 *   - design-system/icons/ 是图标的唯一真源；界面里不允许另画一份 SVG；
 *   - 雪碧图内联进 index.html，页面不依赖外部 SVG 请求（<use> 引外部文件
 *     在部分浏览器上不可靠），jar 里只带 index.html 也能正常显示图标；
 *   - 骨架阶段图标随字号走（currentColor），禁止 emoji 当图标。
 *
 * 退出码 0 = 已写入；1 = 标记缺失或图标目录为空。
 */

import { existsSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const ICON_DIR = join(ROOT, 'design-system', 'icons');
const TARGET = join(ROOT, 'src', 'main', 'resources', 'web', 'index.html');

const BEGIN = '<!-- ICON_SPRITE:BEGIN -->';
const END = '<!-- ICON_SPRITE:END -->';

/* 骨架阶段真正用到的图标：与 manifest.json 的登记项对应 */
const WANTED = [
  'wrench', 'package', 'warehouse', 'truck', 'clipboard-list', 'clipboard-check',
  'message-square', 'check-circle', 'x-circle', 'alert-triangle', 'shield-check',
  'shield-alert', 'info', 'loader-circle', 'search', 'send', 'rotate-cw',
  'chevron-down', 'chevron-right', 'map-pin', 'list-checks', 'user', 'x',
  'link', 'boxes', 'clock', 'plus', 'square-check-big', 'activity',
];

if (!existsSync(ICON_DIR)) {
  console.error(`图标目录不存在：${ICON_DIR}`);
  process.exit(1);
}
if (!existsSync(TARGET)) {
  console.error(`目标页面不存在：${TARGET}`);
  process.exit(1);
}

const manifest = JSON.parse(readFileSync(join(ICON_DIR, 'manifest.json'), 'utf8'));
const available = new Set(Object.keys(manifest.icons || {}));

const symbols = [];
const missing = [];
for (const name of WANTED) {
  if (!available.has(name)) { missing.push(name); continue; }
  const file = join(ICON_DIR, `${name}.svg`);
  if (!existsSync(file)) { missing.push(name); continue; }
  const raw = readFileSync(file, 'utf8');
  const inner = raw.replace(/^[\s\S]*?<svg[^>]*>/, '').replace(/<\/svg>\s*$/, '');
  symbols.push(
    `    <symbol id="i-${name}" viewBox="0 0 24 24" fill="none" stroke="currentColor"` +
    ` stroke-width="2" stroke-linecap="round" stroke-linejoin="round">\n` +
    `      ${inner.trim()}\n    </symbol>`,
  );
}

if (!symbols.length) {
  console.error('没有可用图标，未写入雪碧图');
  process.exit(1);
}

const html = readFileSync(TARGET, 'utf8');
const beginIdx = html.indexOf(BEGIN);
const endIdx = html.indexOf(END);
if (beginIdx < 0 || endIdx < 0 || endIdx < beginIdx) {
  console.error('index.html 里找不到 ICON_SPRITE 标记，无法写入雪碧图');
  process.exit(1);
}

const block = `${BEGIN}\n  <defs>\n${symbols.join('\n')}\n  </defs>\n  `;
const next = html.slice(0, beginIdx) + block + html.slice(endIdx);
writeFileSync(TARGET, next, 'utf8');

console.log(`图标雪碧图已写入 ${TARGET}`);
console.log(`  写入符号 ${symbols.length} 个`);
if (missing.length) console.log(`  跳过（manifest 未登记 / 文件缺失）：${missing.join(', ')}`);
