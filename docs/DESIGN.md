# 设计系统 · 医学装备科备件调拨系统

> 本文件是**界面层的唯一规范**：颜色、字号、间距、圆角、阴影、动效时长、图标与七态
> 全部以 `design-system/` 下的令牌为准，界面代码只许引用令牌，不许写裸值。
> 硬约束来自 `uis/UI_BASELINE.md`（医院信息系统视觉基线 v1）。

**视觉北极星**：像 Linear 的克制（一屏一个主角、几乎不用大色块），表格密度像 Stripe
Dashboard。本产品自己的那一下是 —— **左侧对话、右侧逐行可点回出处的《备件调拨单》草稿，
中间一条「待确认」细线把「它查到的」与「你确认的」分开**。

---

## 1. 令牌三层结构

| 层 | 文件 | 谁写 | 里面允许出现什么 |
|----|------|------|------------------|
| 原始值层 | `design-system/primitives.css` | 人手写 | **唯一允许出现原始值的地方**：色值 / 字号 / 间距 / 圆角 / 阴影 / 时长 / 字重 / 字体栈 |
| 语义层 | `design-system/tokens.css` | 人手写（**唯一真源**） | 每个令牌值都必须是 `var(--…)` 引用，**零裸值**；界面代码只认这一层的名字 |
| 派生层 | `design-system/theme.css` | `node scripts/build-tokens.mjs` 生成 | 两层扁平化后的运行时主题（解析后的值 + `prefers-reduced-motion` 降级块），**禁止手改**，头部带内容指纹 |

应用实际加载的是 `theme.css`（单文件、随 jar 打包）；改动流程是
**改 primitives/tokens → 重跑 build-tokens.mjs → 重跑 check-tokens.mjs**。

### 令牌表（语义层，85 条）

| 组 | 令牌 | 值 | 用在哪 |
|----|------|----|--------|
| 表面 | `--surface-page` / `--surface-card` / `--surface-sunken` | `#f6f7f8` / `#ffffff` / `#f1f3f5` | 页面底、卡片、表头与凹槽 |
| 分隔 | `--border-subtle` / `--border-default` / `--border-strong` | `#e2e6ea` / `#cbd2d9` / `#98a2ac` | hairline 分层，不靠大色块 |
| 文字 | `--text-strong` / `--text-body` / `--text-secondary` / `--text-muted` | `#1a1f24` / `#3c464f` / `#5b6670` / `#98a2ac` | 主文字 / 正文 / 说明 / 占位与禁用 |
| 主色 | `--primary` / `--primary-hover` / `--primary-active` / `--primary-subtle` | `#0e5a63` / `#12707b` / `#0a454c` / `#e3f0f1` | 深青：主按钮、选中态、关键数据 |
| 语义 | `--state-available` / `--state-rejected` / `--state-pending` / `--state-cost-risk` | `#067647` / `#b42318` / `#b54708` / `#175cd3` | 可用 / 拒判 / 待确认 / 保外风险 |
| 字号 | `--text-2xs` … `--text-3xl` | `0.6875rem` … `2rem` | 8 级阶梯，见 §2 |
| 间距 | `--space-1` … `--space-10` | `4px` … `40px` | 4 基数、8 主格，见 §3 |
| 圆角 | `--radius-sm` / `--radius-md` / `--radius-lg` / `--radius-pill` | `4px` / `6px` / `10px` / `999px` | 控件 / 卡片 / 浮层 / 药丸标签 |
| 阴影 | `--shadow-card` / `--shadow-overlay` / `--shadow-modal` | 极轻 / 中 / 重 | 三级分层 |
| 动效 | `--duration-1` … `--duration-4` | `120ms` / `180ms` / `240ms` / `320ms` | 见 §5 |
| 焦点 | `--focus-ring-color` / `--focus-ring-width` / `--focus-ring-offset` | `#12707b` / `2px` / `2px` | `:focus-visible` 焦点环 |
| 布局 | `--layout-sidebar-width` / `--layout-content-max` | `240px` / `1280px` | 左对话栏宽度、内容最大宽 |
| 表格 | `--table-header-height` / `--table-row-height` / `--table-row-height-compact` / `--table-row-height-active` | `40px` / `36px` / `32px` / `44px` | 见 §8 |
| 字体 | `--font-sans` / `--font-mono` / `--numeric-align` | 中文系统字体栈 / 等宽栈 / `tabular-nums` | 数值列等宽对齐 |

---

## 2. 字号阶梯

界面密度高于内容站，**基数是 14 而不是 16**；Web 端一律 `rem` 写 `font-size`（尊重浏览器字号偏好）。

| 令牌 | 值 | 用途 |
|------|----|------|
| `--text-2xs` | `0.6875rem`（11px） | 辅助标记、单位、图表轴标签 |
| `--text-xs` | `0.75rem`（12px） | 表头、标签、辅助说明 |
| `--text-sm` | `0.8125rem`（13px） | 表格正文、紧凑列表 |
| `--text-base` | `0.875rem`（14px） | 正文、表单、按钮 |
| `--text-lg` | `1rem`（16px） | 区块标题、强调正文 |
| `--text-xl` | `1.25rem`（20px） | 页面内小节标题 |
| `--text-2xl` | `1.625rem`（26px） | 页面主标题 |
| `--text-3xl` | `2rem`（32px） | 概览数字、大屏标题 |

- 行高：标题 `1.25`、正文 `1.5`、表格 `1.35`、数字卡片 `1.1`（`--leading-*`）。
- 字重只用 `400 / 500 / 600`（`--weight-*`），700 以上在中文里会糊。
- 正文不得小于 12px（表头 12px 可以）。
- 所有数值列、件号、回执号、金额必须 `font-variant-numeric: tabular-nums`（`--numeric-align`）。

---

## 3. 间距栅格

以 4 为基数、8 为主格。`--space-1` … `--space-10` 覆盖 4 / 8 / 12 / 16 / 20 / 24 / 32 / 40px。

| 令牌 | 值 | 用途 |
|------|----|------|
| `--space-1` | `4px` | 图标与文字间距 |
| `--space-2` | `8px` | 相邻控件、紧凑单元格内边距 |
| `--space-3` | `12px` | 表单行内间距 |
| `--space-4` | `16px` | 卡片内边距、常规区块间距 |
| `--space-5` | `20px` | 宽松卡片内边距、页面边距 |
| `--space-6` | `24px` | 区块之间 |
| `--space-8` | `32px` | 大区块之间 |
| `--space-10` | `40px` | 页面顶部留白 |

页面结构：左对话栏 `240px` 固定，中右内容区自适应，内容最大宽 `1280px` 居中。

---

## 4. 语义四色

**语义色专用，不得挪用为装饰**；全产品只有这四色，不再加第五色。

| 语义 | 令牌 | 值 | 底色令牌 | 场景 | 配套图标 |
|------|------|----|----------|------|----------|
| 可用 | `--state-available` | `#067647` | `--state-available-bg` `#e4f4ed` | 判定通过、件可现取、已闭环 | `check-circle` |
| 拒判 | `--state-rejected` | `#b42318` | `--state-rejected-bg` `#fbe9e7` | 拒判、缺字段、多候选歧义、必须处理 | `x-circle` |
| 待确认 | `--state-pending` | `#b54708` | `--state-pending-bg` `#fdf1e3` | 等在途、临界、需人工勾选 | `alert-triangle` / `clock` |
| 保外风险 | `--state-cost-risk` | `#175cd3` | `--state-cost-risk-bg` `#e8f0fd` | 保外、需付成本区间、待人工选型 | `shield-alert` |

硬规则：

1. **状态不靠颜色单独承载**（WCAG 1.4.1）：每个状态必须同时带**图标 + 中文文案**
   （「可用」「拒判」「待确认」「保外」），色盲用户靠文字也能分辨。
2. 语义色只做**小面积**呈现（文字、图标、左侧 2px 状态条、淡底标签），不铺大色块。
3. 医疗告警语境下**红色一律表示危险**，不与「红涨绿跌」的金融语义混用。
4. 保外（cost-risk）条目在递交前需二次人工确认（`CONFIRMED_COST`），界面须明示「估算」。

对比度（机检实测）：可用 5.00:1 · 拒判 5.61:1 · 待确认 4.88:1 · 保外风险 5.22:1，
正文 15.47:1，焦点环 5.39:1 —— 均达 WCAG AA。

---

## 5. 动效四档

| 令牌 | 值 | 用在哪三处 |
|------|----|------------|
| `--duration-1` | `120ms` | 按钮、开关、勾选反馈 |
| `--duration-2` | `180ms` | 悬停、展开、tooltip |
| `--duration-3` | `240ms` | 面板、抽屉、弹窗进出 |
| `--duration-4` | `320ms` | 路由切换、视图过渡 |

- 缓动：入场 `cubic-bezier(.2,.8,.2,1)`，出场 `cubic-bezier(.4,0,1,1)`，位移 `ease-in-out`。
- 位移幅度不超过 24px；动效只改 `transform` 与 `opacity`，不改 `width/height/top/left`。
- **动效不超过三处**，其余保持静态 —— 核查类产品要的是稳定，不是热闹。
- 降级：`theme.css` 内置 `@media (prefers-reduced-motion: reduce)`，四档时长归零，
  只保留透明度变化，**布局不位移**。

---

## 6. 层级规则

1. **文字四级**：页面主标题（`--text-2xl`）→ 区块标题（`--text-lg`）→ 正文（`--text-base`）
   → 辅助说明（`--text-xs`）。同一屏出现的字号不超过 3 级。
2. **表面三级**：页面底 `--surface-page` → 卡片 `--surface-card` → 表头/凹槽
   `--surface-sunken`。**层与层之间靠 hairline 与极轻阴影区分，不靠大色块。**
3. **分隔优先**：区块之间优先用 `--border-subtle` 画线，其次才是留白；不要用色块切分。
4. **一个主色**：深青 `--primary` 只用于主按钮、选中态与关键数据，且**每屏最多一个主按钮**。
5. **数字层级**：件号、回执号、数量一律 `--font-mono` + `tabular-nums`，右对齐。
6. **焦点可见**：每个可交互元素必须有
   `:focus-visible { outline: 2px solid var(--focus-ring-color); outline-offset: 2px }`，
   禁止 `outline: none` 了事。

---

## 7. 一屏一个主角

- 每个屏幕只指定**一个**主任务，占据最大视觉权重。
- 出现两个同权重主按钮 → 合并或降级（次要动作降为文字按钮 / 收进「更多」菜单）。
- 本产品的三栏结构里，**主角是右侧《备件调拨单》草稿**（工程师唯一要交出去的东西），
  左侧对话栏是配角，中间「待确认」细线是分隔符而非主角。
- 递交按钮是唯一主按钮（「递交调拨单」）；「导出」「打印」「刷新」一律次要。

---

## 8. 表格密度约定

表格是核查类产品的主界面（草稿条目表、证据面板、库存占用表）。

| 约定 | 规则 |
|------|------|
| 行高 | 标准 `36px`（`--table-row-height`）、紧凑 `32px`、可点击行 `44px`；表头 `40px` |
| 表头 | 粘性固定（`position: sticky`），不随内容滚动 |
| 行悬停 | 悬停高亮与选中态可区分（选中用左侧 2px `--primary` 状态条） |
| 数值列 | 右对齐 + `tabular-nums`；件号与回执号用等宽字体，超长截断加 `title` |
| 长文本 | 截断 + tooltip，禁止换行把行高撑开 |
| 超过 200 行 | 必须分页或虚拟滚动，不一次性渲染 |
| 空态 | 给文案 + 下一步动作（「当前没有待办工单」+「刷新工单队列」），不给空白页 |
| 状态表达 | 状态列同时给图标 + 中文标签 + 色，不靠颜色单独承载 |

---

## 9. 七态说明

每个交互元素都要有这七态，少一态等于没做完。

| 态 | 规则 | 示例（按钮 / 表格 / 面板） |
|----|------|--------------------------|
| 默认 | 主色实底 / hairline 描边 | 主按钮深青实底，次要按钮白底描边 |
| 悬停 | `--duration-2` 过渡，底色加深一档 | `--primary-hover` |
| 按下 | `translateY(1px)` + 阴影收紧 | 最低成本的「按下去有反应」 |
| 焦点可见 | `:focus-visible` 2px 焦点环 + 2px 偏移 | 键盘逐条勾选时必须看得见 |
| 禁用 | 降低对比 + `cursor: not-allowed` + 说明为何不可用 | 未勾选完时「递交」按钮禁用并提示还差几条 |
| 加载 | skeleton 或 spinner，超过 400ms 给反馈、超过 2s 给进度 | 取数在途时草稿表格显示骨架行 |
| 空与错 | 空态给下一步动作；错态给**可读原因 + 重试入口** | 「库存系统未维护占用量，该件需人工核对」+「重新取数」 |

**空 / 错文案不得使用研发黑话**：不写「null pointer」「未知错误」「请求失败」，
写「库存系统未维护占用量」「该件占用与库视图不一致，请库管核对」。

---

## 10. 图标规范

- 图标来自 **Lucide**（ISC 许可），抽取脚本 `node scripts/extract-icons.mjs`，
  产物在 `design-system/icons/*.svg`（41 个），清单与用途见 `design-system/icons/manifest.json`。
- 全部为**行内 SVG**：`stroke="currentColor"`，尺寸随字号走（14 / 16 / 20），
  `aria-hidden="true" focusable="false"`。
- **禁止 emoji 当图标**（机检扫描 emoji 命中必须为 0）。
- 图标与文字并排留 `--space-1`（4px）；图标不单独承载含义，必须配文字或 `title`。

---

## 11. 机检

```bash
node scripts/build-tokens.mjs     # 由 primitives + tokens 生成 theme.css
node scripts/check-tokens.mjs     # 机检：39 项，error 必须清零
```

`check-tokens.mjs` 覆盖：令牌三层结构、语义层裸值（必须 0）、`var()` 引用可解析、
业务样式层裸值（必须 0）、图标目录与 manifest 一一对应、项目内 emoji（必须 0）、
语义四色 / 字号阶梯 / 间距栅格 / 动效四档齐全、10 组前景背景对比度（正文 ≥ 4.5:1、
焦点环 ≥ 3:1）。

## 12. 与上游自动生成主题的差异

上游自动生成的主题为**暗色赛博皮肤**（页面底 `#0f172a`、荧光绿主色 `#16a34a`、
Playfair Display 衬线标题），与本产品「克制的中后台核查台」方向冲突，**未采用**，
已从仓库移除。本文件所述令牌为最终口径：浅底、深青主色、hairline 分层、
表格密度高、几乎不用大色块。
