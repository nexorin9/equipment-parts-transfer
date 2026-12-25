/**
 * 令牌解析与校验工具（design-system 构建与机检共用）
 *
 * 三层结构：
 *   primitives.css  原始值层（唯一允许裸值的地方）
 *   tokens.css      语义层（唯一真源，值必须是 var(--…) 引用）
 *   theme.css       派生层（由 scripts/build-tokens.mjs 生成，禁止手改）
 */

import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';

export const DECL_RE = /--([a-zA-Z0-9_-]+)\s*:\s*([^;]+);/g;
export const VAR_RE = /var\(\s*(--[a-zA-Z0-9_-]+)\s*(?:,[^)]*)?\)/g;

/** 去掉 CSS 注释 */
export function stripComments(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, '');
}

/**
 * 解析 :root 块内的令牌声明。
 * @returns {{tokens: Map<string,string>, stray: string[]}} stray = :root 之外的声明（违规）
 */
export function parseRootTokens(css, file = '<css>') {
  const src = stripComments(css);
  const tokens = new Map();
  const rootRe = /:root\s*\{([^}]*)\}/g;
  let m;
  while ((m = rootRe.exec(src)) !== null) {
    for (const d of m[1].matchAll(DECL_RE)) {
      const name = `--${d[1]}`;
      if (tokens.has(name)) {
        throw new Error(`${file}: 令牌 ${name} 重复声明`);
      }
      tokens.set(name, d[2].trim());
    }
  }
  const outside = src.replace(/:root\s*\{[^}]*\}/g, '');
  const stray = [...outside.matchAll(DECL_RE)].map((d) => `--${d[1]}`);
  return { tokens, stray };
}

/** 解析所有 var() 引用 */
export function refsOf(value) {
  return [...value.matchAll(VAR_RE)].map((m) => m[1]);
}

/**
 * 递归解析令牌到最终值。
 * @returns {{resolved: Map<string,string>, problems: string[]}}
 */
export function resolveAll(tokens) {
  const resolved = new Map();
  const problems = [];

  function resolve(name, chain) {
    if (resolved.has(name)) return resolved.get(name);
    if (!tokens.has(name)) {
      problems.push(`引用了未定义令牌 ${name}（引用链：${[...chain, name].join(' → ')}）`);
      return null;
    }
    if (chain.includes(name)) {
      problems.push(`令牌自环：${[...chain, name].join(' → ')}`);
      return null;
    }
    const raw = tokens.get(name);
    const value = raw.replace(VAR_RE, (_, ref) => {
      const v = resolve(ref, [...chain, name]);
      return v === null ? `var(${ref})` : v;
    });
    resolved.set(name, value);
    return value;
  }

  for (const name of tokens.keys()) resolve(name, []);
  return { resolved, problems };
}

/** 色值字面量（十六进制 / rgb / hsl） */
export const COLOR_RE = /#[0-9a-fA-F]{3,8}\b|\brgba?\s*\(|\bhsla?\s*\(/g;
/** 带单位的长度 / 时长字面量 */
export const LENGTH_RE = /\b\d*\.?\d+(px|rem|em|ms|s)\b/g;
/** 允许出现的三个例外值 */
export const ALLOWED_LITERALS = new Set(['0', '0px', '0rem', '0ms', '0s', '1px', '100%']);

/**
 * 统计一段文本里的裸值。
 * @returns {{colors: number, lengths: number, samples: string[]}}
 */
export function countRawValues(text) {
  const colors = (text.match(COLOR_RE) || []).length;
  const lengths = (text.match(LENGTH_RE) || []).filter((v) => !ALLOWED_LITERALS.has(v)).length;
  const samples = [];
  for (const m of text.matchAll(COLOR_RE)) samples.push(m[0]);
  for (const m of text.matchAll(LENGTH_RE)) {
    if (!ALLOWED_LITERALS.has(m[0])) samples.push(m[0]);
  }
  return { colors, lengths, samples };
}

/** 读文件并返回文本 */
export function readText(path) {
  return readFileSync(path, 'utf8');
}

/** 内容指纹 */
export function sha256(text) {
  return createHash('sha256').update(text, 'utf8').digest('hex');
}

/* ------------------------------------------------------------------ 对比度 */

/** #rrggbb → [r,g,b] */
export function hexToRgb(hex) {
  let h = hex.trim().replace('#', '');
  if (h.length === 3) h = h.split('').map((c) => c + c).join('');
  if (h.length !== 6) return null;
  return [parseInt(h.slice(0, 2), 16), parseInt(h.slice(2, 4), 16), parseInt(h.slice(4, 6), 16)];
}

function channelLuminance(c) {
  const s = c / 255;
  return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
}

/** WCAG 相对亮度 */
export function relativeLuminance(hex) {
  const rgb = hexToRgb(hex);
  if (!rgb) return null;
  const [r, g, b] = rgb.map(channelLuminance);
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

/** WCAG 对比度 */
export function contrastRatio(fg, bg) {
  const l1 = relativeLuminance(fg);
  const l2 = relativeLuminance(bg);
  if (l1 === null || l2 === null) return null;
  const hi = Math.max(l1, l2);
  const lo = Math.min(l1, l2);
  return (hi + 0.05) / (lo + 0.05);
}

/** 保留两位小数的对比度 */
export function contrast(fg, bg) {
  const r = contrastRatio(fg, bg);
  return r === null ? null : Math.round(r * 100) / 100;
}
