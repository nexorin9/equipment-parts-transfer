#!/usr/bin/env node
/**
 * 从 Lucide 图标库抽取本产品实际用到的图标 → design-system/icons/*.svg
 *
 *   node scripts/extract-icons.mjs
 *
 * 图标为行内 SVG（stroke="currentColor"，随字号走），**禁止 emoji 当图标**。
 * 优先从本地已安装的 lucide-react 读取官方路径数据；本机没有该依赖时，
 * 若 design-system/icons/ 下已有抽取结果则保持不变（离线可重现），
 * 否则报错退出。抽取结果已随仓库提交，重跑本脚本只用于核对与升级。
 *
 * 图标清单与用途见 design-system/icons/manifest.json。
 */

import { existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');
const ICON_DIR = resolve(ROOT, 'design-system', 'icons');

/** 本产品实际用到的图标：name → 用途 */
export const ICON_USAGE = {
  'wrench': '维修工单 / 工具',
  'package': '备件（件号 SKU）',
  'boxes': '库存批次',
  'warehouse': '库房',
  'map-pin': '库位',
  'truck': '在途运输',
  'clipboard-list': '工单清单',
  'clipboard-check': '调拨单已核对',
  'list-checks': '逐条勾选',
  'message-square': '提问（左侧对话栏）',
  'search': '检索 / 查询',
  'file-text': '单据与条款出处',
  'link': '关联到原单据',
  'check-circle': '判定通过（可用）',
  'x-circle': '拒判',
  'alert-triangle': '待确认 / 风险提示',
  'clock': '在途 ETA / 等待',
  'info': '说明',
  'send': '递交调拨单',
  'shield-check': '保内',
  'shield-alert': '保外',
  'rotate-cw': '重试 / 刷新',
  'loader-circle': '加载态',
  'x': '关闭',
  'plus': '新增条目',
  'chevron-down': '展开',
  'chevron-right': '折叠 / 下一步',
  'download': '导出',
  'terminal': '工具调用账',
  'user': '维修工程师',
  'users': '库管 / 主管',
  'external-link': '打开原工单',
  'copy': '复制件号',
  'printer': '打印调拨单',
  'flask-conical': '生化分析仪',
  'activity': '设备状态',
  'replace': '替代件 / 兼容',
  'square-check-big': '已勾选条目',
  'help-circle': '帮助提示',
  'layout-panel-left': '左对话右草稿布局',
  'panel-right': '右侧草稿栏',
};

/** 是否为目录 */
function isDirectory(p) {
  try {
    return statSync(p).isDirectory();
  } catch {
    return false;
  }
}

/** 候选 lucide-react 路径：项目内 → 同仓库其它轮次 → 环境变量 */
function candidateIconDirs() {
  const out = [];
  if (process.env.LUCIDE_REACT_DIR) out.push(process.env.LUCIDE_REACT_DIR);
  out.push(join(ROOT, 'node_modules', 'lucide-react', 'dist', 'esm', 'icons'));
  const projectsDir = resolve(ROOT, '..', '..');
  if (existsSync(projectsDir)) {
    for (const entry of readdirSync(projectsDir)) {
      const roundDir = join(projectsDir, entry);
      if (!isDirectory(roundDir)) continue;
      out.push(join(roundDir, 'node_modules', 'lucide-react', 'dist', 'esm', 'icons'));
      // round/<project>/node_modules 形态
      for (const proj of readdirSync(roundDir)) {
        const projDir = join(roundDir, proj);
        if (!isDirectory(projDir)) continue;
        out.push(join(projDir, 'node_modules', 'lucide-react', 'dist', 'esm', 'icons'));
      }
    }
  }
  return out.filter((p) => existsSync(p));
}

/** 别名文件（如 check-circle.js → circle-check-big.js）是再导出，跟随到真实文件 */
function resolveAliasFile(iconFile) {
  let file = iconFile;
  for (let i = 0; i < 5; i += 1) {
    const src = readFileSync(file, 'utf8');
    const m = src.match(/export\s*\{\s*default\s*\}\s*from\s*'\.\/([^']+)'/);
    if (!m) return file;
    file = join(dirname(file), m[1]);
  }
  throw new Error(`${iconFile}: 别名链过深`);
}

/** 从 lucide-react 的 ESM 模块里取出图标节点数组 */
function readIconNodes(iconFile) {
  const file = resolveAliasFile(iconFile);
  const src = readFileSync(file, 'utf8');
  const m = src.match(/createLucideIcon\(\s*"[^"]+"\s*,\s*(\[[\s\S]*?\])\s*\)/);
  if (!m) throw new Error(`${file}: 未找到图标节点数组`);
  // 官方源码是 JS 字面量（键名不带引号），用 Function 求值转成数组
  // eslint-disable-next-line no-new-func
  return new Function(`return ${m[1]}`)();
}

/** 节点数组 → Lucide 官方 SVG 结构 */
function toSvg(nodes) {
  const body = nodes
    .map(([tag, attrs]) => {
      const a = Object.entries(attrs)
        .filter(([k]) => k !== 'key')
        .map(([k, v]) => `${k}="${v}"`)
        .join(' ');
      return `  <${tag} ${a} />`;
    })
    .join('\n');
  return [
    '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24"',
    '  fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"',
    '  stroke-linejoin="round" aria-hidden="true" focusable="false">',
    body,
    '</svg>',
    '',
  ].join('\n');
}

function main() {
  const dirs = candidateIconDirs();
  let srcDir = null;
  for (const d of dirs) {
    if (existsSync(join(d, 'wrench.js'))) { srcDir = d; break; }
  }

  const names = Object.keys(ICON_USAGE);
  mkdirSync(ICON_DIR, { recursive: true });

  if (!srcDir) {
    const existing = existsSync(ICON_DIR)
      ? readdirSync(ICON_DIR).filter((f) => f.endsWith('.svg'))
      : [];
    if (existing.length >= names.length) {
      console.log(`未找到本地 lucide-react；design-system/icons/ 已有 ${existing.length} 个抽取结果，保持不变（离线可重现）`);
      return;
    }
    console.error('未找到本地 lucide-react（node_modules/lucide-react 或 LUCIDE_REACT_DIR），且 design-system/icons/ 为空');
    process.exit(1);
  }

  console.log(`图标源目录：${srcDir}`);
  let written = 0;
  const missing = [];
  for (const name of names) {
    const file = join(srcDir, `${name}.js`);
    if (!existsSync(file)) { missing.push(name); continue; }
    const nodes = readIconNodes(file);
    writeFileSync(join(ICON_DIR, `${name}.svg`), toSvg(nodes), 'utf8');
    written += 1;
  }

  const manifest = {
    source: 'lucide-icons/lucide',
    license: 'ISC',
    note: '行内 SVG，stroke=currentColor 随字号走；禁止 emoji 当图标。',
    icons: Object.fromEntries(names.map((n) => [n, { file: `${n}.svg`, usage: ICON_USAGE[n] }])),
  };
  writeFileSync(join(ICON_DIR, 'manifest.json'), `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');

  console.log(`抽取完成：${written} 个图标 → design-system/icons/`);
  if (missing.length) {
    console.error(`以下图标在 Lucide 中未找到：${missing.join(', ')}`);
    process.exit(1);
  }
}

main();
