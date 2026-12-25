# 首轮基线对照（基线 v1）

> 复现命令：`mvn -q compile exec:java -Dexec.mainClass=io.hospital.eqparts.gold.BaselineCompare`　（金标准 scope≤2 · 计分 41 例）
> 数据纪律：四指标只在**人工标注金标准**（tests/gold/）上计算；压力集（tests/stress/，生成数据）不参与任何准确率声明。

| 指标 | 确定性基线（纯 SKU 精确匹配） | 本产品（判定内核 v2） | 差值 |
|---|---|---|---|
| precision | 0.500 | 1.000 | +0.500 |
| recall | 0.950 | 1.000 | +0.050 |
| 拒判率 | 0.073 | 0.512 | +0.439 |
| 覆盖率 | 0.927 | 0.976 | +0.049 |

## 怎么读这张表

- 基线的 recall 0.950 看着不错，但是用假阳换来的：它把「件号精确相等」的病例全部 ACCEPT（共 19 条假阳——含资产不符、占用缺失、脏数据、保修缺失），拒判率 0.073 低于 spec §7 要求的 0.20 —— 正是「乱猜」告警线。
- 本产品拒判率 0.512 来自对这些应拒/判不出病例的**显式拒判**（逐例明细见 reports/gold-matrix.json 的 negativesAccepted 与 perCase）；precision 1.000、recall 1.000，负样本零漏放。
- 覆盖率对照：基线 0.927（看不见件号不精确相等的病例：GOLD-A05、GOLD-N13、GOLD-N16）vs 本产品 0.976（只看不见导出里根本没有的件号：GOLD-N13）。两边对看不见的库存都如实报「找不到」，不编造。
- 基线 v1 与终验 v2（Task 44）成对：内核加深后重跑本命令，四指标只应改善或持平，逐项对照落 reports/final-compare.md。
