# tests/stress · 压力集（生成数据，不参与通过判定）

> 本目录放**确定性生成器**造的压力数据，只做规模与鲁棒性验证。
> **红线**：压力集上的任何数字都不得用作准确率声明（CLAUDE.md Phase 4 硬约束 5）；
> 判定类指标一律以 `tests/gold/`（人工标注）为准。

## 内容

| 文件 | 说明 |
|---|---|
| `stress-snapshots.json` | 压力集行数据（PartsSnapshot 数据字段，320+ 条） |
| `manifest.json` | 条数、seed、sha256、脏值构成比例 |

## 生成器

- Java 侧：`io.hospital.eqparts.fixtures.StressSnapshotWriter`（`mvn test` 内自动重跑，
  固定 seed `20261123`，同输入逐字节一致）。
- Node 侧（Task 24）：`scripts/gen-fixtures.mjs`，`--count N` 参数化、断网回落、
  同样的白名单纪律。

两个生成器都带**写入路径白名单**：只允许写 `tests/stress/`，
越过该目录（尤其 `tests/gold/`）直接报错退出。

## 脏值构成（与 manifest 一致）

缺占用量 8% · 负在库 4% · SKU 前导零丢失 6% · 保修缺失 5% · 脏占用（占用>在库）3% ·
在途 12% · 生僻字库位 10% · 超长合同号 2% · 全角资产号 2% · 重复行 3%。

这些比例模拟院内导出的真实毛病；压力集只验证「判得稳、跑得快、出处不丢」，
不验证「判得对」。