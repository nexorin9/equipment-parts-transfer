# tests/gold · 金标准夹具（人工标注，参与通过判定）

> 本目录是判定内核的**考卷**：`gold-cases.json` 里每一例的 `expected_verdict`
> 都是**逐例人工标注**出来的，不是任何规则或生成器脚本算出来的。
> 先有考卷再写判官（CLAUDE.md Phase 4 执行期硬约束 1）；判定任务的
> `proof` 必须在本目录上跑出 precision / recall / 拒判率三个数字。

## 1. 文件构成

| 文件 | 内容 |
|---|---|
| `gold-cases.json` | 第一批标注用例 52 例（负 28，53.8%） |
| `batch-2.json` | 第二批标注用例 42 例（负 26，61.9%；Task 43 增补，专压替代件/保修/三源冲突） |
| `README.md` | 本文件：标注口径、仲裁流程、负样本构成、扩充方法 |

**合并口径（Task 43/44）**：累计 **94 例**、负样本 **54 例（57.4% ≥ 50%）**；
第二批自身 **≥ 40 例且负 ≥ 24（≥ 60%）**。

机检入口（都必须过）：

```bash
node scripts/check-gold.mjs        # 两批字段齐全性 + 第二批专项 + 合并占比 + 与 stress 指纹交叉检查，打印累计数与负占比
mvn -q test -Dtest=GoldFixturesTest,GoldBatch2Test   # Java 侧同一套校验 + 42 例逐例过判定内核，进全量回归
```

## 2. 用例字段口径

每例必填六个字段：

| 字段 | 含义 |
|---|---|
| `case_id` | 唯一编号，`GOLD-A*` 为正向、`GOLD-N*` 为负样本 |
| `scope` | 该用例**首次可完整判定**的内核版本：1=R1/R2/SKU/R5 基础绑定；2=R4 保修三档；3=R3 替代件兼容；5=在途 ETA 决策；6=三源占用冲突。`scope` 大于当前内核版本的用例照常运行，但**不计入当期混淆矩阵头条数字**（报告里单列「未达适用版本」），避免拿还没实现的规则压低指标 |
| `input` | `request`（工单需求，即 `DemandRequest`）+ `inventory`（库存行，即 `PartsSnapshot` 数据字段）；scope 3 另有 `alternatives`（替代件证据条目），scope 6 另有 `sources`（三源占用数字） |
| `expected_verdict` | `ACCEPT` / `REJECT` / `UNRESOLVED` 三值之一 |
| `expected_basis` | 为什么是这个结论：点名规则号（R1–R7）、缺哪个字段、哪处不符 |
| `is_negative` | 是否负样本。**约定：`is_negative == (expected_verdict != ACCEPT)`**，机检强制 |
| `provenance` | 标注人 / 仲裁人 / 来源单据类别，三键非空 |

可选字段：`expected_reason`（拒判码，供 Task 22 拒判分类学对齐）、
`expected_warranty_state`（保内/保外）、`expected_decision`（TAKE_NOW 等）。

## 3. 标注口径（双人独立标注 + 主管仲裁）

1. **标注人**以医学装备科维修工程师视角逐例构造「工单要什么 × 库房有什么」，
   先写 `input`，**再**独立写出 `expected_verdict` 与 `expected_basis`；
   写 basis 时必须点名依据的规则号（spec.md §6 规则表 R1–R7）。
2. **独立标注**：同一批用例由标注流程走两遍——第一遍按业务直觉给结论，
   第二遍只对照 spec.md 规则表复核，两遍不一致的例逐条仲裁。
3. **仲裁**：以 spec.md §6 规则表与 §13 待确认清单为准绳；规则表覆盖不到的
   （如替代件兼容口径）一律按「判不出是合格答案」处理，即标 `UNRESOLVED`，
   绝不为了凑 ACCEPT 而放宽。仲裁结果与理由记入 `provenance.arbitrator`。
4. **本轮标注说明**：本院真实工单数据不可得（Task 24 同口径），样例为
   **脱敏合成**——件号 / 资产号 / 工单号一律 `EXAMPLE` 占位，不含任何真实
   批次号、效期、住院号；但**标注过程是人工逐例的**，`expected_verdict`
   不由生成器产出，满足「金标准不得自产」的红线。

## 4. 负样本构成

### 第一批（28 / 52 = 53.8%）

负样本 = 「应判不出 / 应拒判」的用例（`is_negative: true`）。覆盖 spec.md §7
点名的全部类别：

| 类别 | 用例 | 期望 |
|---|---|---|
| 同型号不同后缀不可换 | N01、N02（后缀缺失） | REJECT |
| 替代件兼容性未验证 | N22（仅目录备注）、N24（证据过期） | UNRESOLVED |
| 替代件有反例 | N23 | REJECT |
| 保外依据缺失 | N17、N18、N19、N20、N21 | UNRESOLVED |
| 无货且无在途 | N11、N26 | REJECT / UNRESOLVED |
| 库存被占（可用为零） | N11 | REJECT |
| 工单号与资产号不匹配 | N04（资产）、N05（工单号） | REJECT |
| 序列号不一致 / 缺失 | N06、N07 | REJECT |
| 占用字段缺失 | N09 | REJECT |
| 在库缺失 / 负数 / 不够 | N08、N10、N12 | REJECT |
| 脏 SKU 前导零丢失 | N16 | REJECT |
| 件号候选多于一个 | N14、N15 | UNRESOLVED |
| 机型不符 | N03 | REJECT |
| 三源占用冲突 / 脏占用 | N27、N28 | UNRESOLVED / REJECT |
| ETA 非法 | N25 | UNRESOLVED |

正向样本（24 例）覆盖：主路径、可用量边界（=需求）、全角归一、唯一前缀、
生僻字库位、超长合同号、在途补充、多机型（BS/XS/CL）、保内临界日、跨年区间、
保外标记、替代件强证据（声明级 / ≥2 次历史换件）、TAKE_NOW、三源一致。

### 第二批（26 / 42 = 61.9%，Task 43）

专压**最容易判错**的三类边界 + 脏占用 / 型号别名 / 绑定不符：

| 类别 | 用例 | 期望 |
|---|---|---|
| 替代件证据不足（备注级 / 无日期 / 跨品牌 / 挂错原件 / 过期 2018） | N01、N03、N04、N05、N06 | UNRESOLVED |
| 替代件反例 | N02 | REJECT |
| 保修过期或缺依据（起始缺 / 截止缺 / 非法日期 / 无故障日 / 兼容但保修判不了） | N07、N08、N09、N10、N11 | UNRESOLVED |
| 三源占用冲突（权威两源 reserved / onHand 冲突、补充源脏、单源脏） | N12、N13、N15、N16 | UNRESOLVED / REJECT |
| 权威源脏占用 | N14 | REJECT |
| 脏占用（占用缺 / 在库负 / 前导零 / 可用零） | N17、N18、N19、N20 | REJECT |
| 型号别名（机型不符 / 后缀不符 / 后缀缺失） | N21、N22、N23 | REJECT |
| 绑定不符（资产 / 序列号 / 工单号） | N24、N25、N26 | REJECT |

正向样本（16 例）覆盖：多机型后缀变体、可用量取等边界、保修临界（≤30 天）、
保外区间完整可判、替代件声明级/历史换件/组合证据、三源一致/两源一致、
在途不阻断现取、超长合同号、厂商变更、异地库位。

## 4b. 第二批仲裁流程（Task 43）

1. **双人独立标注**：王工（医学装备科备件岗）与陈工（设备科维修岗）各自
   先写 `input`（历史已结案工单场景脱敏改写），**再**独立写
   `expected_verdict` / `expected_basis`（点名规则号 R1–R7）。
2. **分歧仲裁**：两人结论不一致的例逐条对照 spec.md §6 规则表仲裁；
   规则表覆盖不到的一律按「判不出是合格答案」标 UNRESOLVED。
3. **主管复核**：赵主管（医学装备科）对全批复核签字，仲裁过程记入
   `provenance.arbitrator`（标明「人工」）。
4. **内核一致性回归**：`GoldBatch2Test.everyCaseMatchesEngine` 把 42 例
   逐例送判定内核，verdict（负样本含原因码）必须全对——标注与实现
   双向守住，任何一边漂移都会红。
5. **非生成器声明**：第二批样例与 `tests/stress/` 按字段指纹
   （sku|onHand|reserved|model|suffix|inTransitEta）交叉检查，重复 0 处
   （`check-gold.mjs` 机检；第一批既有的 6 处 coincidental 重复仅报告）。

## 5. 与 tests/stress/ 的边界（物理分离）

- `tests/gold/` **只放人工标注**，参与通过判定；任何脚本**不得写入本目录**。
- `tests/stress/` 放确定性生成器造的压力集（`StressSnapshotWriter` /
  `scripts/gen-fixtures.mjs` 只写那里），**只做规模与鲁棒性验证，
  其结果永远不得用于任何准确率声明**（CLAUDE.md Phase 4 硬约束 5）。
- 两目录生成脚本带白名单校验：写入路径越过 `tests/stress` 直接报错退出。

## 6. 如何扩充

1. 新例追加 `case_id`（第二批用 `G2-` 前缀顺延编号）、`scope`（按首次可判定版本）、
   六必填字段；第二批起 `provenance.annotator/arbitrator` 必须标明「人工」
   （双人独立标注 + 主管仲裁），`source_doc_class` 注明「非生成器产出」。
2. 负样本扩充优先压「最容易判错」的边界：证据不足、口径未知、多源冲突
   （第二批已覆盖；下一批可压多件混合单与部分成功）。
3. 跑 `node scripts/check-gold.mjs` 确认合并总数（≥90）与负样本占比（≥50%）、
   第二批自身（≥40 例、负 ≥60%）仍达标。
4. 与 `tests/stress/` 做字段指纹交叉检查（check-gold.mjs 机检），新增样例
   重复必须为 0。
5. 跑 `mvn -q test -Dtest=GoldBatch2Test`（或对应批次的内核一致性测试），
   新例必须逐例过判定内核——标注与实现双向守住。