# 离线安装说明（医学装备科备件调拨系统）

> 面向院内工位：**不开终端、不装环境、不联外网**。绿色版目录 + 一键启动器，
> 凭据由信息科写入环境变量或配置模板。

## 1. 绿色版目录结构

```
equipment-parts-transfer/
├── jre/                      # 随包 JRE 17+（绿色版，不装系统）
├── launcher/
│   ├── 启动备件调拨系统.bat    # Windows 一键启动（自动探测 JAVA_HOME / jre/）
│   └── start-command.sh       # macOS 备选启动脚本
├── config/
│   ├── application.properties # 键位模板（缺省值；环境变量优先）
│   └── itsm-dispatch-spec.json# ITSM 外发字段规范（机器可读）
├── data/                     # 本机 SQLite（线程账 / 事件账 / 幂等键 / 草稿）
├── inbox/wo/                 # 库管文件投递目录（*.xlsx / *.csv）
├── equipment-parts-transfer.jar  # 可执行 jar（主类 io.hospital.eqparts.shell.Main）
└── docs/install.md           # 本文件
```

## 2. 安装步骤（信息科）

1. 把绿色版目录整体复制到工位机（如 `D:\eqparts\`）；目录可写（data/ 要落 SQLite）。
2. 配置凭据（**三选一形态，配齐哪套用哪套**，spec.md §5）：
   - 正式接口形态：`EQUIPMENT_API_BASE_URL` / `EQUIPMENT_API_TOKEN` /
     `PARTS_API_BASE_URL` / `PARTS_API_TOKEN`；
   - 只读库视图形态：`EQUIPMENT_DB_URL/_USER/_PASSWORD`、`PARTS_DB_URL/_USER/_PASSWORD`
     （只读账号，视图名 `EQUIPMENT_VIEW` / `PARTS_VIEW` 可配）；
   - 文件投递形态：无需配置，库管把导出投到 `inbox/wo/` 即可。
   - 写回与待办轮询：`ITSM_API_BASE_URL` / `ITSM_API_TOKEN`。
   - 模型网关（语义归因）：`MODEL_BASE_URL` / `MODEL_API_KEY` / `MODEL_NAME`
     （OpenAI-compatible；不可达时产品自动走确定性通道并明示）。
   凭据写入系统环境变量，或填进 `config/application.properties` 模板
   （环境变量优先；**不要把真实密钥提交到任何仓库**）。
3. 双击 `launcher/启动备件调拨系统.bat`。启动器按
   「环境变量 JAVA_HOME → 随包 jre/ → Windows 常见 JRE 路径 → PATH 里的 java」
   四段兜底探测，并打印探测结果。
4. 浏览器自动打开 `http://127.0.0.1:8765/`（**仅本机回环，不对外开端口**）；
   系统托盘出现图标，角标数字来自真实工单轮询结果。

## 3. 验证（安装后必做）

```bat
:: 工作台首页应返回 200
curl -sS -o NUL -w "%%{http_code}" http://127.0.0.1:8765/
:: 端口只监听 127.0.0.1（不应出现 0.0.0.0）
netstat -ano | findstr :8765
```

或无终端自检：`java -jar equipment-parts-transfer.jar --smoke`
（启动 → 本机拉首页 → 打印 `SMOKE OK PORT=...` → 退出）。

## 4. 日常使用（工程师）

1. 托盘角标出现待办工单 → 双击托盘图标打开工作台；
2. 左栏对话里看到逐条结论（带库存行号 / 在途单号 / 保修条款出处，可点回）；
3. 右栏《备件调拨单》草稿逐条勾选（保外条目需二次确认成本）；
4. 顶部切到「递交」模式 → 点「递交调拨单」→ 成功提示回执号；
   失败会给出可读原因与重试入口（网络抖动时转入补发队列，托盘提示）。

## 5. 升级与数据

- 升级 = 替换 jar，`data/` 不动（schema 版本迁移链见 Task 41 / docs）；
- 备份 = 复制 `data/eqparts.sqlite`（WAL 模式，建议停机或用 sqlite 备份命令）；
- 日志：工作台错误态自带「找谁」文案；排障用 CLI `doctor`（Task 12 后补 docs/cli.md）。

## 5b. 绿色版打包与体检（信息科，发版前）

```bash
# 项目子目录下：构建 fat jar + 组装 dist/eqparts-offline/ + 内容体检
# 构建与体检日志落 round 根 logs/（不写项目子目录）
node scripts/package-offline.mjs            # 需 JAVA_HOME 与 mvn（或 MVN_CMD）
node scripts/package-offline.mjs --skip-build   # 只重组装与体检
```

体检项（任一不过即非零退出）：
1. jar 内无 `.env` / `.env.local` / 凭据文件 / `.pem` / `.jks`；
2. jar 内无测试夹具（tests/samples、tests/stress、tests/gold 不进 jar）；
3. 我方资源无明文口令（password/secret/token 实值扫描，掩码与空值不算）；
4. MANIFEST 主类 = `io.hospital.eqparts.shell.Main`，`java -jar` 即起。

绿色版目录（dist/eqparts-offline/）：`jre/`（IT 随包拷 JRE 17+，启动器优先用）+
`launcher/`（启动备件调拨系统.bat + start-command.sh）+ `config/`（application.properties
模板·凭据键全空 + itsm-dispatch-spec.json）+ `data/` + `inbox/wo/` + jar + docs/install.md。

离线验证（发版前必做）：断网环境双击启动器 → 工作台首页应返回 200 →
`java -jar equipment-parts-transfer.jar --smoke` 应打印 `SMOKE OK PORT=...` 并退出码 0。

## 6. 边界（安全与合规）

- 本产品**不落任何患者可识别明细**（本项目无患者数据）；不输出诊断或治疗建议。
- 出站仅：3 个 HTTP 端点（资产读 / 库存读 / ITSM 写回）+ 2 个只读 SQL 视图 + 模型网关；
  入站仅 `inbox/wo/` 文件投递。
- 凭据只从环境变量读，不进日志、不进 URL、不进线程账、不进模型上下文。