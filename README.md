# 医学装备科备件调拨系统

> 维修工程师到场发现机器可能缺件时，在工作台问一句「这台生化仪的泵管备件现在什么情况」，系统把设备档案、库存占用与保修区间拉到一起，逐条给出带出处的结论，当场起草一张《备件调拨单》；工程师逐条勾完确认，一次递交写回工单系统拿到回执号。

本系统装在医学装备科工程师的工位上，单进程常驻托盘，工作台只绑本机 127.0.0.1，不对外开端口。首版切片聚焦检验科生化 / 血球 / 化学发光分析仪的备件与保修。

## 适用场景 / 目标岗位

| 岗位 | 什么时候用 | 得到什么 |
|------|------------|----------|
| 医学装备科维修工程师 | 工单派到名下、到场发现机器可能缺件时 | 逐条结论：哪个库位有货、几件可用、谁占着、在不在保修，每条都带库存行号可以当场反查 |
| 医学装备科维修工程师 | 备件信息对不上、库管也说不清的时候 | 一张写明「缺哪个字段」「哪两处对不上」的清单，不用再打一圈电话 |
| 医学装备科备件管理员 | 收到工程师发来的调拨申请 | 一份带件号、数量、库位、占用行号的申请单，字段与工单系统接收格式一致 |
| 医学装备科主管 | 复盘某次为什么没修成 | 每条结论当时的依据与出处，可离线导出一份审计材料 |

## 能力要点

- **问一句就出结论**：不用切系统翻表，库存有几件、被谁占着、在不在保修，一屏给全，不用打一圈电话问库管。
- **每条结论都能点回出处**：结论后面直接跟「哪个文件第几行哪个字段是什么值」，工程师当场翻原表核对，不用信系统的说法。
- **对不上就说对不上**：设备编号对不上、件号被 Excel 吃掉前导零、在库量是空的、货全被占了——逐条点名哪个字段缺了或哪两处冲突，不给一个看起来很确定的错答案。
- **草稿不等于单子**：未经逐条勾选，系统不会往外发任何一笔请求；勾完一次递交，带幂等键，重试不会生成第二张单。
- **缺依据就留给人**：保修口径、替代件兼容性这类没有院内书面依据的，结论一律标来源与置信度，不自动写回，等人签字。
- **全程留痕**：每一轮问过什么、取了哪些数、下了什么结论、谁在何时确认了哪几条、拿到什么回执号，都能按时间顺序回放。

## 快速开始

### 依赖

- Java 17（工位机上由绿色版 JRE 随包提供，不需要单独装 JDK）
- Maven 3.9 及以上（仅开发与打包需要；工位机用一键启动器）
- 首次构建需要能连 Maven 中央仓库拉依赖；之后可离线运行

### 安装

```bash
cd equipment-parts-transfer
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home   # 本机 java 不在 PATH 时
mvn -q package
```

工位机安装（离线，见 `docs/install.md`）：

```text
把绿色版目录整个拷到工位机 → 双击 启动.bat → 托盘出现图标 → 浏览器打开 127.0.0.1 工作台
```

### 配置

凭据一律从环境变量读，程序不硬编码、不落盘、不写进日志。院内对接尚未开通时，先用文件投递形态跑通判定链路。

```bash
export EQUIPMENT_API_TOKEN=...   # 资产系统读取令牌
export PARTS_API_TOKEN=...       # 库房库存读取令牌
export ITSM_API_TOKEN=...        # 工单系统写回令牌
export ITSM_BASE_URL=https://itsm.example.org
export MODEL_BASE_URL=http://model-gateway.intranet/v1
export MODEL_API_KEY=...
export MODEL_NAME=qwen2.5-instruct
```

### 构建与验证

```bash
mvn -q test          # 跑竖切验收：真实形态导出 → 带依据的判定 → 落盘草稿
mvn -q package       # 打出可执行 jar
```

### 主命令速查

```bash
# 跑一次竖切判定：工单需求 + 备件导出 → out/dispatch-draft.json
mvn -q exec:java -Dexec.classpathScope=test \
    -Dexec.mainClass=io.hospital.eqparts.slice.VerticalSlice \
    -Dexec.args="tests/samples/wo-request-001.json tests/samples/parts-export-001.xlsx out/dispatch-draft.json"

# 重新生成真实形态样例（两行表头 / 合并单元格 / 前导零丢失 / 生僻字库位）
mvn -q exec:java -Dexec.classpathScope=test \
    -Dexec.mainClass=io.hospital.eqparts.fixtures.PartsExportFixtureWriter

# 启动桌面常驻程序（托盘 + 本机工作台）
java -jar target/equipment-parts-transfer.jar

# 离线打包：shade fat jar + 组装绿色版 dist/eqparts-offline/ + 内容体检（日志落 round 根 logs/）
node scripts/package-offline.mjs

# 金标准机检（合并 94 例口径 + 与压力集指纹交叉检查，打印累计数与负占比）
node scripts/check-gold.mjs

# 真实运行截图（业务四态 + 三档视口，需 CHROME_BIN + JAVA_HOME + target jar）
node scripts/capture-screenshots.mjs

# 验收混淆矩阵终验（94 例四指标达标，落 reports/gold-matrix.json）
mvn -q test -Dtest=FinalAcceptanceTest
```

## 命令 / API / 配置说明

### 关键配置项

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `EQUIPMENT_API_TOKEN` | 无 | 资产系统读取令牌，必填 |
| `PARTS_API_TOKEN` | 无 | 库房库存读取令牌，必填 |
| `ITSM_API_TOKEN` | 无 | 工单系统写回令牌，必填 |
| `ITSM_BASE_URL` | 无 | 工单系统基址，写回调用走这里 |
| `EQUIPMENT_BASE_URL` | 无 | 资产系统基址 |
| `PARTS_BASE_URL` | 无 | 库房库存系统基址 |
| `EQUIPMENT_DB_URL` / `_USER` / `_PASSWORD` | 无 | 资产台账只读视图连接串，口令只从环境变量注入 |
| `PARTS_DB_URL` / `_USER` / `_PASSWORD` | 无 | 库存占用只读视图连接串，只读账号 |
| `MODEL_BASE_URL` / `MODEL_API_KEY` / `MODEL_NAME` | 无 | 院内模型网关，单一出口 |
| `MODEL_TIMEOUT_MS` | `8000` | 模型调用超时 |
| `MODEL_MAX_RETRIES` | `2` | 模型调用退避重试次数，超限走确定性通道 |

### CLI 子命令 / 接口端点

| 命令或路径 | 用途 | 关键参数 |
|------------|------|----------|
| `VerticalSlice <需求.json> <导出.xlsx> <草稿.json>` | 跑一次绑定判定并落草稿 | 三个位置参数，顺序固定 |
| `Main`（`java -jar`） | 拉起托盘 + 本机工作台 + 后台轮询 | 读环境变量，不接受命令行凭据 |
| `GET {equipment_base_url}/api/v1/assets/{asset_no}` | 读设备档案（资产号 / 机型 / 后缀 / 序列号 / 保修 / 合同） | Bearer `$EQUIPMENT_API_TOKEN` |
| `GET {parts_base_url}/api/v1/parts?sku=&warehouse=` | 读库存与占用（在库 / 占用 / 在途 / 库位） | Bearer `$PARTS_API_TOKEN` |
| `POST {itsm_base_url}/api/v1/work-orders/{wo_no}/dispatch-requests` | 递交《备件调拨单》，返回回执号 | Bearer `$ITSM_API_TOKEN` + `Idempotency-Key` 头 |
| `SELECT` 只读视图（资产台账 / 库存占用） | 前两种接口取不到时的取数形态 | 只读账号，只走 `SELECT` |

### 本机工作台接口（仅 127.0.0.1，不对外开端口）

工作台前端（`src/main/resources/web/`）走这组本机 HTTP 接口；凭据不进这些接口（出站调用由后端代发）：

| 方法 路径 | 用途 |
|-----------|------|
| `GET /api/state` | 全量状态：线程列表 + 当前活动线程 + 轮询结果（错态 problemSlug 在此暴露） |
| `POST /api/threads` | 一次提问 → 建线程 + 跑判定 → 返回带出处的草稿 |
| `GET /api/threads/{id}` | 单线程详情（草稿 + 确认状态 + 模式） |
| `POST /api/threads/{id}/turn` | 追加一轮对话（followUp 同口径，newToolCalls=0 时落 CONTEXT_PROJECTED） |
| `POST /api/threads/{id}/confirm` | 逐条勾选确认（保外条目需 costConfirmed 二次确认） |
| `POST /api/threads/{id}/mode` | 切模式：ASK / PLAN / EDIT（递交需 EDIT） |
| `POST /api/threads/{id}/submit` | 递交《备件调拨单》→ 过闸门 → 写回 ITSM → 返回回执号（幂等键同键同回执） |
| `POST /api/threads/{id}/withdraw` | 撤回（窗口 DRAFTED/AWAITING/CONFIRMED，外发恒 0，清确认） |
| `POST /api/threads/{id}/redraft` | 重拟草稿（生成新版本） |
| `GET /api/threads/{id}/versions` · `GET .../compare?a=&b=` | 草稿版本链 + 版本对比 |
| `GET /api/threads/{id}/audit-export?format=md\|json` | 导出审计包（导出前脱敏自检，命中即拒） |
| `GET /api/poll` | 手动触发一次待办工单轮询 |

### 错误与降级

| 场景 | 表现 | 处理方式 |
|------|------|----------|
| 导出表缺列 | 报错点名缺哪一列（如「缺少：备件料号」） | 补列名映射表，或让库管按标准模板重新导出 |
| 认不出表头 | 报错说前 10 行没找到「备件料号」列 | 确认这张表是不是备件库存导出 |
| 文件读不了 | 报错提示文件损坏或被 Excel 独占锁定 | 关掉 Excel 后重试 |
| 件号前导零被 Excel 吃掉 | 该条判为不可用，注明导出里的原值 | 库管把件号列设为文本后重新导出 |
| 在库量或占用量为空 | 该条判为不可用，点名缺哪个字段 | 库管补维护；不得把在库数当可用数 |
| 资产编号或序列号与工单不符 | 该条判为不可用，点名实际值与工单值 | 核对是否串号或借用未销账 |
| 同型号不同后缀 / 替代件候选多于一个 | 该条判为待人工，并列候选 | 人工选型，系统不默认取第一条 |
| 保修起止缺失 | 该条判为待人工 | 人工核对合同；未核定前不自动写回 |
| 模型网关不可达 | 窗口顶部提示「语义归因不可用，仅列候选 SKU，请人工选型」 | 走确定性通道（件号精确匹配 + 库存与保修查询），绝不编造 |
| 工单系统写回失败 | 连续退避重试后仍失败则落补发队列 | 托盘提示补发条数，按原幂等键重投，不静默丢弃 |

### 对接现有系统

| 对端 | 方向 | 协议 | 凭据来源 | 本轮状态 |
|------|------|------|----------|----------|
| 资产系统 | 出站读 | HTTP `GET /api/v1/assets/{asset_no}` | `$EQUIPMENT_API_TOKEN` | 规范已定，本轮先走文件投递形态验证判定链路 |
| ERP / 库房 | 出站读 | HTTP `GET /api/v1/parts?sku=&warehouse=` | `$PARTS_API_TOKEN` | 同上 |
| 院端 ITSM | 出站写 | HTTP `POST /api/v1/work-orders/{wo_no}/dispatch-requests` | `$ITSM_API_TOKEN` + 幂等键 | 字段规范已定，写回客户端 + 幂等键 + 补发队列已落地（本机替身验证，未实连院端） |
| 资产台账 / 库存占用 | 出站只读 | JDBC 只读视图 | `$EQUIPMENT_DB_*` / `$PARTS_DB_*` | 只读账号，口令只从环境变量注入 |
| 库房线下材料 | 入站 | 文件投递目录 `inbox/wo/*.xlsx\|csv` | — | 已落地，本轮竖切即走此形态 |
| 院内模型网关 | 出站读 | OpenAI-compatible HTTP | `$MODEL_*` | 单一出口，模型只出候选与草稿 |

凭据只出现在出站客户端的请求头里，不进日志、不进线程账、不进模型上下文。

## 典型场景

### 场景 1：工程师到场发现泵管漏水，查这个件能不能当场换

1. 工单派到名下，到场发现泵管漏水，怀疑缺件。
2. 在工作台问一句「这台生化仪的泵管备件现在什么情况」。
3. 系统把设备档案、库存占用、保修区间摆成逐条结论，每条带库存行号可当场反查。
4. 对通过的条目勾选，生成《备件调拨单》草稿递交。

```bash
# 这一步现在就能跑（真实形态导出）
mvn -q exec:java -Dexec.classpathScope=test \
    -Dexec.mainClass=io.hospital.eqparts.slice.VerticalSlice \
    -Dexec.args="tests/samples/wo-request-001.json tests/samples/parts-export-001.xlsx out/dispatch-draft.json"
```

### 场景 2：库管说这个件号不对，重新取一次数

1. 工程师收到一条「件号前导零丢失」的结论。
2. 按处置建议让库管把导出模板的件号列设为文本后重新导出。
3. 重新跑一次判定，该条从「不可用」变成「通过」或换一条有据可依的提示。

```bash
# 重新生成样例并重跑，验证脏值处理不靠人工改数
mvn -q exec:java -Dexec.classpathScope=test \
    -Dexec.mainClass=io.hospital.eqparts.fixtures.PartsExportFixtureWriter
```

### 场景 3：主管复盘这次为什么没修成

1. 打开某个工单的线程账，按时间顺序回放：问了什么、取了哪些数、下了什么结论。
2. 每条结论点开能看到当时的出处（文件第几行、字段、原值）。
3. 导出审计材料（Markdown + JSON 双格式，导出前跑脱敏自检，命中即拒），离线核对。

```bash
# 工作台内：左栏点线程 → 回放逐轮事件；顶栏「导出审计」一键落 MD+JSON
# 等价 CLI 一行（走本机工作台 HTTP 接口导出某线程审计包）：
curl -sS "http://127.0.0.1:8765/api/threads/<threadId>/audit-export?format=md" -o out/audit/<threadId>.md
# 回放与导出已落地：audit/ThreadReplay（时间序回放）+ audit/AuditPackageExporter（审计包 + 脱敏自检）
```

## 输出样例

### 终端判定输出

```text
医学装备科备件调拨 · 竖切判定
工单 WO-EXAMPLE-001 / 资产 EQ-EXAMPLE-001 / 生化分析仪-720 标准版
来源 tests/samples/parts-export-001.xlsx · 备件库存 · 7 行
────────────────────────────────────────────────────────────────────────
[不可用] 0088001 ×1  件号前导零丢失
         导出第 3 行的件号是 88001，需求件号 0088001 的前导零被 Excel 当数字吃掉了
         脏字段：sku
         出处：parts-export-001.xlsx / 备件库存 第 3 行 · 备件料号 = 88001
         处置：请库管把导出模板的件号列设为文本格式后重新导出，本条暂不采信
[通过] 0088005 ×1  设备与工单对得上，库存也够
         城东库·龘区·靐号架 在库 2 件、占用 1 件、可用 1 件；保内
         出处：parts-export-001.xlsx / 备件库存 第 5 行 · 库位 = 城东库·龘区·靐号架
         出处：parts-export-001.xlsx / 备件库存 第 5 行 · 保修起 = 2025-03-01
         处置：可勾选后递交调拨单
────────────────────────────────────────────────────────────────────────
合计 7 条：通过 1 · 不可用 6 · 待人工 0
写回闸门：未开（尚有 6 条未通过判定，未产生外发调用）· 本轮外发调用 0 次
```

### 《备件调拨单》草稿片段

```json
{
  "draftNo": "DRAFT-WO-EXAMPLE-001-001",
  "mode": "PLAN",
  "woNo": "WO-EXAMPLE-001",
  "assetNo": "EQ-EXAMPLE-001",
  "sourceFile": "tests/samples/parts-export-001.xlsx",
  "sourceSheet": "备件库存",
  "sourceRows": 7,
  "conclusions": [
    {
      "sku": "0088005",
      "demandQty": 1,
      "verdict": "ACCEPT",
      "reason": "BINDING_CONFIRMED",
      "detail": "城东库·龘区·靐号架 在库 2 件、占用 1 件、可用 1 件；保内",
      "missingFields": [],
      "dirtyFields": [],
      "availableQty": 1,
      "warrantyState": "保内",
      "warrantyBasis": "经验推断 · 待医学装备科核定（spec.md §13）",
      "location": "城东库·龘区·靐号架",
      "evidenceRefs": [
        { "sourceFile": "parts-export-001.xlsx", "sheet": "备件库存", "row": 5, "field": "在库量", "rawValue": "2" },
        { "sourceFile": "parts-export-001.xlsx", "sheet": "备件库存", "row": 5, "field": "已占用", "rawValue": "1" }
      ]
    }
  ],
  "summary": { "total": 7, "accept": 1, "reject": 6, "unresolved": 0 },
  "submitGate": { "open": false, "reason": "尚有 6 条未通过判定，未产生外发调用", "externalCalls": 0 }
}
```

完整草稿落在 `out/dispatch-draft.json`（运行时产物，不入库）。

### 窗口证据面板（每条结论可点回出处）

工作台右栏草稿表的每一条结论，下面挂着「出处」细线——点任一条就跳回源文件的行号与字段原值。下面是 0088005 这条通过结论的证据面板内容（真实渲染见 `docs/screenshots/workbench-filled-1440.png`）：

```text
[通过] 0088005 ×1   设备与工单对得上，库存也够
  城东库·龘区·靐号架 在库 2 件、占用 1 件、可用 1 件；故障日 2026-11-20 落在保修
  区间 2025-03-01 ~ 2027-02-28 内（剩余 400 天），属保内
  出处（可点回原文）：
    · parts-export-001.xlsx / 备件库存 第 5 行 · 在库量 = 2
    · parts-export-001.xlsx / 备件库存 第 5 行 · 已占用 = 1
    · parts-export-001.xlsx / 备件库存 第 5 行 · 库位 = 城东库·龘区·靐号架
    · parts-export-001.xlsx / 备件库存 第 5 行 · 保修起 = 2025-03-01
    · parts-export-001.xlsx / 备件库存 第 5 行 · 保修止 = 2027-02-28
    · wo-request-001.json · 资产编号 = EQ-EXAMPLE-001
  处置：可勾选后递交调拨单
```

### reports/gold-matrix.json 摘要（验收混淆矩阵四指标）

94 例人工标注金标准（第一批 52 + 第二批 42）跑全部判定后的混淆矩阵，四指标全部达到 spec.md §7 门槛：

```json
{
  "total": 94,
  "scored": 94,
  "mismatches": 0,
  "precision": 1.0,
  "recall": 1.0,
  "rejectionRate": 0.5745,
  "coverage": 1.0,
  "pass": true,
  "negativesAccepted": 0,
  "confusion": {
    "expectedAccept": 40, "actualAccept": 40, "trueAccept": 40,
    "actualRejectedOrUnresolved": 54
  },
  "thresholds": { "precision": ">= 0.9", "recall": ">= 0.85", "rejectionRate": ">= 0.2" }
}
```

读法：40 例应通过的全部判通过（recall 1.0、负样本零漏放 negativesAccepted=0），判通过的 40 例全部真通过（precision 1.0）；54 例应拒判/判不出的被显式拒判（拒判率 0.5745 ≥ 0.20）；94/94 全部落在内核适用版本内计分（覆盖率 1.0）。完整逐例明细见 `reports/gold-matrix.json`（运行 `node scripts/check-gold.mjs` 与 `mvn -q test -Dtest=FinalAcceptanceTest` 可复现）。

## 概念 / 实测对照

### 视觉目标

本项目的视觉目标写在 `docs/concepts/visual-target.md`：三栏工作台（左侧对话、中间一条「待确认」细线、右侧逐行可点回出处的调拨单草稿表），设计基调是克制的核查台——一屏一个主角、表格密度高、几乎不用大色块。

本环境不具备图像生成能力，因此只保留结构化视觉目标卡，**不伪造概念图**。

### 实测证据

真实运行截图分两批，都落在 `docs/screenshots/`，均由脚本在真实渲染中抓取（不是人工声称）：

**业务四态 + 三档视口**（`scripts/capture-screenshots.mjs` 启动 `java -jar` 真实工作台 + ITSM 替身 + Chrome CDP 抓取）：

| 截图 | 说明 |
|------|------|
| `docs/screenshots/workbench-filled-1440.png` | 1440×900 主屏满数据：真实线程草稿 3 条（通过 1 / 不可用 2），每条带库存行号出处 |
| `docs/screenshots/workbench-filled-1024.png` | 1024×768 满数据，库位与保修列折起后不塌 |
| `docs/screenshots/workbench-filled-768.png` | 768×1024 满数据，右栏草稿表降级为抽屉前仍完整 |
| `docs/screenshots/workbench-empty-1440.png` | 空态：新数据目录无线程，「还没有待办工单」如实报 |
| `docs/screenshots/workbench-loading-1440.png` | 加载态：点递交后 ITSM 慢响应窗口内的「递交中…」真实在途 |
| `docs/screenshots/workbench-error-1440.png` | 错态：ITSM 未配置时轮询真实失败，problemSlug 驱动中文「找谁」文案 |

**视觉骨架七态**（`scripts/capture-workbench.mjs`，令牌与七态机检）：

| 截图 | 说明 |
|------|------|
| `docs/screenshots/skeleton-workbench-1440.png` | 1440×900 主屏：左对话 / 中待确认细线 / 右《备件调拨单》草稿表 |
| `docs/screenshots/skeleton-workbench-1024.png` | 1024×768 |
| `docs/screenshots/skeleton-workbench-768.png` | 768×1024 |
| `docs/screenshots/skeleton-drawer-workbench-768.png` | 768 视口下的抽屉态 |
| `docs/screenshots/skeleton-workbench-390.png` | 390×844 手机视口主屏 |
| `docs/screenshots/skeleton-drawer-workbench-390.png` | 390 视口下的抽屉态 |
| `docs/screenshots/skeleton-states.png` | 七态样例：默认 / 悬停 / 按下 / 焦点可见 / 禁用 / 加载 / 空态 / 错态 |

四视口的横向溢出、被裁元素、元素重叠、七态齐备、裸值与 emoji 计数见 `reports/ui-audit.md`（同一脚本在真实渲染中测出）。

> **诚实标注**：左为视觉目标（`docs/concepts/visual-target.md`）、右为真实实测。业务四态截图（workbench-*）是**真实取数与判定**下的渲染——满数据图的 3 条草稿来自真实导出样例经绑定判定引擎的结论（通过 1 / 不可用 2，非假数据）。目标与实现的差距主要落在**数据密度**：视觉目标卡画的是多机型多库位的满屏表格，当前样例导出只有 7 行、其中可现取仅 1 件，所以满数据图的实际行数少于目标卡的理想密度。接入更多院内真实导出后，表格会填满到目标卡的密度；在那之前，不声称两者一致。

## 架构与数据流

```
   院内取数（三种形态，产出同一内部结构）
 ┌────────────────┐   ┌──────────────────┐   ┌──────────────────┐
 │ 文件投递        │   │ 正式接口          │   │ 只读库视图        │
 │ inbox/wo/*.xlsx │   │ GET /api/v1/parts │   │ SELECT 只读视图   │
 └───────┬────────┘   └────────┬─────────┘   └────────┬─────────┘
         └─────────────────────┼──────────────────────┘
                               ▼
                  ┌────────────────────────┐
                  │  PartsSnapshot          │  统一内部结构
                  │  资产号 / 件号 / 数量 …    │  （缺字段=null，不填 0）
                  └───────────┬────────────┘
                              ▼
   工单需求  ┌────────────────────────┐
   (资产号/   │  绑定判定引擎           │  R1 资产↔工单 · R2 机型后缀
    序列号/   │  BindingEngine          │  R5 可用量 · 歧义拒判
    需求件号) └───────────┬────────────┘
                          ▼
              ┌───────────────────────────┐
              │ 逐条结论 + 三级出处          │
              │ 结论 · 出处 · 处置建议        │──▶ 证据面板
              └───────────┬───────────────┘
                          ▼
              ┌───────────────────────────┐
              │ 《备件调拨单》草稿            │──▶ 人工逐条勾选
              │ out/dispatch-draft.json     │──▶ 写回 ITSM 拿回执号
              └───────────────────────────┘
```

### 关键不变量

- **未经逐条勾选不外发**：写回客户端在确认闸门未过时根本不会被调用，外发调用计数恒为 0。
- **缺字段不兜底**：在库量 / 占用量缺失一律判为不可用并点名缺哪个字段，不把空值当 0、不把在库当可用。
- **脏值不修正**：件号前导零丢失、负库存、库位生僻字、超长字段——脏值被原样保留并报出来，系统不替源系统「修好」。
- **判不出就是判不出**：候选多于一个时并列候选转人工，绝不静默取第一条。
- **幂等写回**：同一 (工单号, 件号, 批次) 只允许一张调拨单，重复递交返回同一回执号。
- **凭据不落盘**：令牌只从环境变量读，不进日志、不进线程账、不进模型上下文。

## 安全与合规边界

- 本系统只处理设备与备件信息，**不涉及患者任何可识别信息**，也不输出诊断或治疗建议。
- 保修归属与替代件兼容口径尚无院内书面依据，结论一律标注来源与置信度，**核定前不自动写回**。
- 库存占用口径按「在库 − 占用」计算，口径未经核定时结论只作参考，不得直接作为扣款或考核依据。
- 模型只出候选与草稿，库存数、保修判定、幂等键生成与外发写回全部由确定性代码执行。

## 验收与自检

| 验收项 | 命令 | 期望结果 |
|--------|------|----------|
| 竖切跑通并落草稿 | `mvn -q test` | 7 条结论落进 `out/dispatch-draft.json`，通过 1 / 不可用 6 |
| 每条结论带出处 | `mvn -q test` | 每条结论至少一个出处，含源文件 + 行号 + 字段 + 原值 |
| 缺字段被判不可用 | `mvn -q test` | 件号 `0088002` 判为「在库量为空」并点名缺 `onHand` |
| 脏值被报出 | `mvn -q test` | 件号 `0088001` 判为「件号前导零丢失」，原值 `88001` |
| 设备不符被判不可用 | `mvn -q test` | 件号 `0088010` 判为「资产编号与工单不符」 |
| 生僻字库位保真 | `mvn -q test` | `城东库·龘区·靐号架` 逐字相同，且 GB18030 往返一致 |
| 超长字段不截断 | `mvn -q test` | 400 字合同号完整解析 |
| 写回闸门未开 | `mvn -q test` | `submitGate.open=false`，外发调用计数为 0 |
| 样例可重跑 | `mvn -q exec:java -Dexec.classpathScope=test -Dexec.mainClass=io.hospital.eqparts.fixtures.PartsExportFixtureWriter` | 重新写出真实形态样例 |

## 项目结构

```text
equipment-parts-transfer/
├── pom.xml                       # Maven 构建（Java 17，POI / Jackson / SQLite / JUnit 5 / shade 离线打包）
├── README.md                     # 产品说明（本文件）
├── qrcode.jpg                    # README「关注我们」配图
├── .env.example                  # 凭据键模板（19 键全空，凭据只从环境变量读）
├── .gitignore                    # 排除运行时产物与凭据，不排除 qrcode.jpg
├── design-system/                # 设计令牌与图标（全项目唯一允许裸值处）
│   ├── primitives.css            # 原始值层
│   ├── tokens.css                # 语义令牌唯一真源（值全是 var 引用）
│   ├── theme.css                 # 运行时主题（脚本派生，禁手改）
│   └── icons/                    # Lucide 行内 SVG 图标 41 个，禁 emoji
├── docs/
│   ├── concepts/visual-target.md # 结构化视觉目标卡（三状态 + 视觉语言 + 可达约束）
│   ├── screenshots/              # 真实运行截图（业务四态 workbench-* + 骨架七态 skeleton-*）
│   ├── DESIGN.md                 # 设计系统说明（令牌表 / 层级 / 七态 / 机检）
│   └── install.md                # 离线安装说明（绿色版目录 + 启动器 + 验证 + 打包体检）
├── launcher/                     # 一键启动器（现场岗位双击即用）
│   ├── 启动备件调拨系统.bat        # Windows：jre/ → JAVA_HOME → 常见 JRE 路径探测
│   └── start-command.sh          # macOS：jre/ → JAVA_HOME → Homebrew openjdk@17 → java_home
├── config/
│   ├── application.properties    # 本机配置（缺省值，凭据走环境变量；不入库）
│   ├── itsm-dispatch-spec.json   # ITSM 外发字段规范 v1（机器可读）
│   └── degradation-matrix.json   # 降级矩阵（各失败类的重试上限与兜底通道）
├── src/main/java/io/hospital/eqparts/
│   ├── domain/                   # 内部统一结构与判定语义（三形态共用的「世界语」）
│   │   ├── PartsSnapshot.java    # 三种取数形态产出的同一内部结构（15 字段，缺字段=null 不填 0）
│   │   ├── SourceRef.java        # 出处引用（文件 + 行号 + 字段 + 原值，可点回原文）
│   │   ├── Conclusion.java       # 一条判定结论（verdict/reason/detail/出处/可用量/保修档）
│   │   ├── ReasonCode.java       # 22 个判定原因码，各带中文与处置建议
│   │   ├── Verdict.java          # 三值判定：通过 / 不可用 / 待人工
│   │   ├── DemandRequest.java    # 工单需求（左半边）
│   │   ├── DispatchDraft.java    # 调拨单草稿（右半边）
│   │   ├── TextNormalizer.java   # 全角/空白归一（件号、库位、机型后缀）
│   │   ├── AgentMode.java        # 对话模式：ASK / PLAN / EDIT
│   │   └── ThreadStatus.java     # 线程 8 态 + 合法迁移边
│   ├── adapters/                 # 三种取数形态 + 统一错误形状
│   │   ├── FileDeliveryAdapter.java  # 文件投递：xlsx/csv，两行表头 / 合并单元格 / 列名映射 / 脏值点名
│   │   ├── HttpInterfaceAdapter.java # 正式接口：分页 / 429 退避 / 超时分级 / 字段重命名
│   │   ├── DbViewAdapter.java        # 只读库视图：连接超时 / 列重命名 / 只读 SELECT
│   │   ├── HttpProblem.java          # 统一错误形状（problemSlug 驱动错态文案，detail 兜底空串）
│   │   └── ProblemSlugs.java         # 错误码常量（source.* / http.* / local.*）
│   ├── binding/                  # 判定内核（核心差异化，确定性、可回放）
│   │   ├── BindingEngine.java    # 绑定判定引擎：R1 资产↔工单 / R2 机型后缀 / R5 可用量 / 歧义拒判
│   │   ├── SkuMatcher.java       # 料号匹配五档（精确 / 唯一前缀 / 前导零丢失 / 歧义 / 未找到）
│   │   ├── SuffixResolver.java   # 机型后缀解析（同型号不同后缀不可换）
│   │   ├── AlternativeMatrix.java # 替代件兼容矩阵（证据三级 + 5 年有效年限）
│   │   ├── TransitDecider.java   # 在途决策：现取 / 等在途 / 转替代件 / ETA 非法 / 拒判
│   │   ├── StockConflictChecker.java # 三源占用交叉核对（权威两源冲突 / 脏占用 / 补充源差异）
│   │   ├── WarrantyEvaluator.java # 保修三档 + 置信度（保内 / 临界 / 保外 / 判不了）
│   │   ├── WarrantyPolicy.java   # 保修口径策略
│   │   ├── SubmitGateEvaluator.java # 写回闸门：未逐条确认不外发，外发计数恒 0
│   │   ├── BatchEvaluator.java   # 批量评估（K/M/P/Q 汇总，失败类最严重优先）
│   │   ├── EquivalentMerger.java # 等价候选去重合并 + 全序排序
│   │   └── RejectTaxonomy.java   # 22 码拒判分类学（11 族优先级，供拒判统计）
│   ├── agent/                    # 对话代理层（模型只出候选，确定性判定不可替代）
│   │   ├── AgentLoop.java        # 回合循环：runTurn / resume / followUp / withdraw / redraft / dispatchWithRetry
│   │   ├── ToolCatalog.java      # 工具目录 + 模式白名单 + 入参 schema 校验
│   │   ├── ToolContract.java     # 工具契约（7 组件含 inputSchema / returnShape，注册时自检）
│   │   ├── ToolSchema.java       # 入参/返回 schema 原语与校验
│   │   ├── ToolResult.java       # 工具结果（ok / failed / contractViolation）
│   │   ├── AgentTools.java       # 标准六工具 + 网关声明
│   │   ├── ContextProjector.java # 上下文投影（系统提示 + 工具摘要 + 未结结论，token 估算）
│   │   ├── DegradationMatrix.java # 降级矩阵装载（重试上限 + 契约违例计数）
│   │   ├── FailureClassifier.java # 失败分类：RECOVERABLE / FATAL
│   │   └── ModeProfile.java      # 模式画像
│   ├── gateway/                  # 模型网关（单一出口，OpenAI-compatible）
│   │   ├── ModelGateway.java     # tools/json 双通道 + 能力探测 + 退避重试 + 401 不重试
│   │   ├── ModelGatewayConfig.java # 配置 + 密钥指纹（sha256 前 4 位，不落明文）
│   │   └── ModelCallAudit.java   # 调用审计 + 用量报告（按日按线程聚合，脱敏）
│   ├── knowledge/                # 知识召回（只作提示不改判定）
│   │   ├── KnowledgeIndex.java   # 确定性检索 + locate（出处定位）
│   │   ├── SourceSegmenter.java  # 分段：手册按章节 / 工单按字段块 / 清单按行 / 条款按条
│   │   ├── HistoryRecall.java    # 历史换件召回（同构机型 + 5 年有效，stale 标「需核实」）
│   │   ├── SemanticBridge.java   # 语义桥（auto 先探测能力，tools 不支持切 json 通道）
│   │   ├── EvidenceProjector.java # 证据投影 + 确定性抽样回核
│   │   └── CandidateArbitrator.java # 候选仲裁
│   ├── writeback/                # 写回闭环（幂等 + 补发 + 对账）
│   │   ├── DispatchRequest.java  # 调拨单请求（构造校验，错误含字段名）
│   │   ├── DispatchRequestClient.java # 写回客户端：幂等三步 / 重试≤3 / 401 不重试 / 部分成功拆分
│   │   ├── IdempotencyKey.java   # 幂等键 sha256(woNo|sku|batchKey)，同键同回执
│   │   ├── PendingWritebackStore.java # 补发队列（SQLite pending_writeback 表）
│   │   ├── ResendQueue.java      # 按原幂等键重投，成功出队
│   │   ├── PartialSubmitCoordinator.java # 部分成功拆分（缺结果条目保守进待重试）
│   │   ├── ReconciliationView.java # 本地↔远端对账（LOCAL_ONLY / REMOTE_ONLY / STATE_MISMATCH）
│   │   └── PendingNotifier.java  # 补发托盘提示
│   ├── audit/                    # 留痕与审计（哈希链 + 回放 + 导出 + 备份 + 迁移）
│   │   ├── LocalStore.java       # SQLite WAL 七表 + 单写线程 + 审计哈希链 + trimEvents
│   │   ├── ThreadRepository.java # 线程账仓储接口（双实现：内存 / SQLite）
│   │   ├── ThreadReplay.java     # 时间序回放
│   │   ├── AuditPackageExporter.java # 审计包导出（MD+JSON + 脱敏自检，命中即删）
│   │   ├── IdempotencyStore.java # 幂等键存储
│   │   ├── EventTrimming.java    # 事件裁剪（保护关键事件 + THREAD_TRIMMED 留痕）
│   │   ├── BackupManager.java    # 整库导出/恢复（8 表 JSON，显式 seq 保持）
│   │   └── SchemaMigrator.java   # schema 版本迁移（v1→v2，每步独立事务，失败回滚）
│   ├── gold/                     # 验收运行器（金标准矩阵 + 基线对照 + 拒判统计）
│   │   ├── GoldMatrixRunner.java # 混淆矩阵四指标（precision/recall/拒判率/覆盖率）+ 合并多批
│   │   ├── BaselineCompare.java  # 首轮基线对照（scope≤2）
│   │   ├── FinalCompareReport.java # 终验对照（落 reports/final-compare.md）
│   │   ├── RejectStatsReport.java # 拒判分类统计（落 reports/reject-stats.json）
│   │   └── DecisionReport.java   # 七场景决策报告（落 reports/decisions.json）
│   ├── shell/                    # 桌面常驻外壳
│   │   ├── Main.java             # 入口：--port/--data-dir/--inbox/--no-tray/--smoke
│   │   ├── AppContext.java       # 应用上下文（工具装配 + 写回桥 + 确认闸门）
│   │   ├── LocalHttpServer.java  # 本机 HTTP（仅 127.0.0.1）：state/threads/turn/confirm/mode/submit/audit-export
│   │   ├── WorkOrderPoller.java  # 后台轮询待办工单
│   │   ├── TrayController.java   # 托盘角标（headless 安全降级）
│   │   └── ConfigLoader.java     # 配置装载
│   └── slice/
│       └── VerticalSlice.java    # 端到端竖切入口（CLI 一次跑通）
├── src/main/resources/
│   ├── log4j2.xml                # 日志配置（库层降到 warn）
│   └── web/                      # 本机工作台静态资源
│       ├── index.html            # 三栏工作台（左对话 / 中待确认 / 右草稿表）
│       ├── app.js                # 真实 API 接线 + 七态自检（?audit=1）+ Esc/键盘可达
│       └── workbench.css         # 工作台样式（令牌派生，零裸值，tabular-nums）
├── src/test/java/io/hospital/eqparts/
│   ├── VerticalSliceTest.java    # 竖切验收（7 条结论 + 出处 + 脏值点名）
│   ├── GoldMatrixTest.java       # 金标准矩阵第一批（52 例）
│   ├── GoldBatch2Test.java       # 金标准矩阵第二批（42 例逐例过内核）
│   ├── FinalAcceptanceTest.java  # 终验矩阵（94 例四指标达标）
│   ├── FinalScaleTest.java       # 千条压测（逐字段全等 + 耗时）
│   ├── WorkbenchStatesTest.java  # 工作台三态 + 反馈闭环 + 键盘可达
│   ├── DesktopShellTest.java     # 桌面外壳 + 工作台 API 四态
│   └── fixtures/                 # 样例生成器 + 压力集生成器
├── tests/
│   ├── samples/                  # 真实形态样例（两行表头 / 合并单元格 / 生僻字 / 前导零丢失）
│   ├── gold/                     # 人工标注金标准（第一批 52 + 第二批 42 = 94 例，负占比 57.4%）
│   └── stress/                   # 合成压力集（生成器产出，只做规模验证，不参与准确率声明）
├── scripts/                      # 开发期脚本
│   ├── build-tokens.mjs          # 令牌派生（primitives+tokens → theme.css）
│   ├── check-tokens.mjs          # 令牌机检（39 项：裸值 / emoji / 图标）
│   ├── capture-workbench.mjs     # 骨架七态截图 + ui-audit.json（CDP 四视口）
│   ├── capture-screenshots.mjs   # 业务四态真实运行截图（java -jar + CDP）
│   ├── gen-fixtures.mjs          # 压力集生成（白名单只写 tests/stress）
│   ├── check-gold.mjs            # 金标准机检（合并口径 + 指纹交叉检查）
│   ├── bench-baseline.mjs        # 惊艳点同题计时对照
│   └── package-offline.mjs       # 离线打包 + 组装 + 体检（日志落 round 根 logs/）
├── dist/eqparts-offline/         # 绿色版产物（package-offline.mjs 组装，不入库）
└── out/                          # 运行时产物（草稿、报告），不入库
```

## License

MIT

---

## 关注我们

欢迎扫码关注公众号，获取项目更新与交流加群：

![关注我们](qrcode.jpg)