#!/usr/bin/env node
/**
 * 离线打包与体检（Task 45）：
 *
 *  1. mvn package（shade fat jar，主类 shell.Main）；
 *  2. 组装绿色版目录 dist/eqparts-offline/：
 *     jre/（占位说明，IT 随包拷 JRE 17+）+ launcher/（bat + command）+
 *     config/（application.properties 模板 + itsm-dispatch-spec.json）+
 *     data/ + inbox/wo/ + equipment-parts-transfer.jar + docs/install.md；
 *  3. 打包内容体检：jar 内无 .env、无明文口令、无测试夹具大文件；
 *  4. 构建与体检输出写 **round 根 logs/** 下（不写项目子目录）。
 *
 * 用法（项目子目录下）：
 *   node scripts/package-offline.mjs [--skip-build]
 * 依赖：JAVA_HOME、mvn（或 MVN_CMD）、JDK jar 工具（体检用）。
 */
import { spawnSync } from 'node:child_process';
import {
  copyFileSync, existsSync, mkdirSync, readFileSync, rmSync, statSync,
  writeFileSync, readdirSync,
} from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '..');                       // 项目子目录
const ROUND_LOGS = resolve(ROOT, '..', 'logs');         // round 根 logs/
const DIST = join(ROOT, 'dist', 'eqparts-offline');
const JAR_NAME = 'equipment-parts-transfer.jar';
const MVN = process.env.MVN_CMD || 'mvn';
const JAVA = process.env.JAVA_HOME
  ? join(process.env.JAVA_HOME, 'bin')
  : null;
const JAR_TOOL = JAVA ? join(JAVA, 'jar.exe') : 'jar';

const logLines = [];
function log(msg) {
  logLines.push(msg);
  console.log(msg);
}

function run(cmd, args, opts = {}) {
  const r = spawnSync(cmd, args, {
    cwd: opts.cwd || ROOT,
    encoding: 'utf8',
    timeout: opts.timeout || 600_000,
    // Windows 上 mvn.cmd 必须经 shell 执行（spawnSync 不能直接跑 .cmd）。
    shell: true,
    env: { ...process.env, ...(opts.env || {}) },
  });
  return r;
}

// ---- 1. 构建 fat jar ----
if (!process.argv.includes('--skip-build')) {
  log('[package] mvn package -DskipTests（shade fat jar）...');
  const r = run(MVN, ['-q', 'package', '-DskipTests'], { timeout: 900_000 });
  if (r.status !== 0) {
    log('[package] 构建失败：\n' + (r.stdout || '') + (r.stderr || ''));
    writeLog();
    process.exit(1);
  }
  log('[package] 构建完成');
}

const jarSrc = join(ROOT, 'target', JAR_NAME);
if (!existsSync(jarSrc)) {
  log('[package] 找不到 ' + jarSrc + '（先跑构建）');
  writeLog();
  process.exit(1);
}
log('[package] jar 大小 = ' + (statSync(jarSrc).size / 1024 / 1024).toFixed(1) + ' MB');

// ---- 2. 组装绿色版目录 ----
log('[package] 组装绿色版目录 ' + DIST);
rmSync(DIST, { recursive: true, force: true });
mkdirSync(join(DIST, 'jre'), { recursive: true });
mkdirSync(join(DIST, 'launcher'), { recursive: true });
mkdirSync(join(DIST, 'config'), { recursive: true });
mkdirSync(join(DIST, 'data'), { recursive: true });
mkdirSync(join(DIST, 'inbox', 'wo'), { recursive: true });
mkdirSync(join(DIST, 'docs'), { recursive: true });

copyFileSync(jarSrc, join(DIST, JAR_NAME));
copyFileSync(join(ROOT, 'launcher', '启动备件调拨系统.bat'),
  join(DIST, 'launcher', '启动备件调拨系统.bat'));
copyFileSync(join(ROOT, 'launcher', 'start-command.sh'),
  join(DIST, 'launcher', 'start-command.sh'));
copyFileSync(join(ROOT, 'config', 'itsm-dispatch-spec.json'),
  join(DIST, 'config', 'itsm-dispatch-spec.json'));
copyFileSync(join(ROOT, 'docs', 'install.md'), join(DIST, 'docs', 'install.md'));

// 配置模板：凭据键全空（.env.example 同口径），绝不带真实凭据。
const template = readFileSync(join(ROOT, '.env.example'), 'utf8');
writeFileSync(join(DIST, 'config', 'application.properties'),
  '# 绿色版配置模板（缺省值；环境变量优先，spec.md §5）\n'
  + '# 凭据一律由信息科写入环境变量，本模板凭据键全空。\n'
  + template, 'utf8');
writeFileSync(join(DIST, 'jre', 'README.txt'),
  '把随包 JRE 17+ 解压到本目录（jre/bin/java.exe 就位即可）。\n'
  + '启动器优先用 jre/，其次 JAVA_HOME，再次系统常见 JRE 路径。\n', 'utf8');
writeFileSync(join(DIST, 'data', '.gitkeep'), '', 'utf8');
writeFileSync(join(DIST, 'inbox', 'wo', '.gitkeep'), '', 'utf8');

// ---- 3. 打包内容体检 ----
log('[package] jar 内容体检...');
const listResult = run(JAR_TOOL, ['tf', jarSrc]);
if (listResult.status !== 0) {
  log('[package] jar tf 失败：' + listResult.stderr);
  writeLog();
  process.exit(1);
}
const entries = listResult.stdout.split(/\r?\n/).filter(Boolean);
const problems = [];

// 3a. 无 .env / 凭据文件。
for (const e of entries) {
  if (/^\.env$|(^|\/)\.env(\.|$)|\.env\.local$|credentials\.json$|\.pem$|\.p12$|\.jks$/i.test(e)) {
    problems.push('jar 内含凭据文件：' + e);
  }
}
// 3b. 无测试夹具大文件（src/test 的样例/压力集不进 jar）。
for (const e of entries) {
  if (e.includes('tests/samples') || e.includes('tests/stress') || e.includes('tests/gold')
      || e.includes('stress-snapshots') || e.includes('gold-cases')
      || e.includes('parts-export-001')) {
    problems.push('jar 内含测试夹具：' + e);
  }
}
// 3c. 主类与 manifest。
const manifestEntry = entries.find((e) => e === 'META-INF/MANIFEST.MF');
if (!manifestEntry) {
  problems.push('jar 缺 META-INF/MANIFEST.MF');
}
// 3d. 明文口令扫描：解出我方资源（web/ + 我方类资源）grep password= 实值。
const tmpExtract = join(ROOT, 'target', 'jar-healthcheck');
rmSync(tmpExtract, { recursive: true, force: true });
mkdirSync(tmpExtract, { recursive: true });
const extract = run(JAR_TOOL, ['xf', jarSrc], { cwd: tmpExtract });
if (extract.status !== 0) {
  log('[package] jar 解压失败：' + extract.stderr);
  writeLog();
  process.exit(1);
}
function walk(dir) {
  const out = [];
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    if (statSync(p).isDirectory()) out.push(...walk(p));
    else out.push(p);
  }
  return out;
}
const extracted = walk(tmpExtract);
let passwordHits = 0;
for (const f of extracted) {
  // 只扫我方文本资源（class 二进制跳过；properties/xml/html/js/css 扫）。
  if (!/\.(properties|xml|html|js|css|json|txt|md)$/i.test(f)) continue;
  if (!f.includes('io' + String.fromCharCode(92) + 'hospital') && !f.includes('web')) continue;
  const text = readFileSync(f, 'utf8');
  const m = text.match(/(password|passwd|pwd|secret|api[_-]?key|token)\s*[=:]\s*['"]?([^\s'"&,;]{6,})/gi);
  if (m) {
    for (const hit of m) {
      // 掩码与空值不算明文。
      if (/(\*\*\*|已掩码|placeholder|your[-_]|xxx|changeme|\{\}|null|empty)/i.test(hit)) continue;
      passwordHits++;
      problems.push('疑似明文口令（' + f.replace(tmpExtract, '') + '）：' + hit.slice(0, 60));
    }
  }
}
rmSync(tmpExtract, { recursive: true, force: true });

log('[package] 体检条目数 = ' + entries.length + ' · 疑似明文口令命中 = ' + passwordHits);
if (problems.length > 0) {
  log('[package] 体检失败 ' + problems.length + ' 项：');
  for (const p of problems.slice(0, 20)) log('  - ' + p);
  writeLog();
  process.exit(1);
}
log('[package] 体检通过：无 .env / 无明文口令 / 无测试夹具大文件');

// ---- 4. 日志落 round 根 logs/ ----
function writeLog() {
  mkdirSync(ROUND_LOGS, { recursive: true });
  const stamp = new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19);
  const logFile = join(ROUND_LOGS, 'task45-package-' + stamp + '.log');
  writeFileSync(logFile, logLines.join('\n') + '\n', 'utf8');
  console.log('[package] 构建与体检日志落盘 ' + logFile);
}
writeLog();
log('[package] 绿色版目录就绪：' + DIST);
log('[package] 离线安装步骤见 docs/install.md（绿色版目录 + 启动器 + 验证）');