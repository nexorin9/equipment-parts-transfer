package io.hospital.eqparts.binding;

import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.DemandRequest;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.ReasonCode;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.domain.TextNormalizer;
import io.hospital.eqparts.domain.Verdict;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 绑定判定引擎 —— 本项目的核心差异化模块。
 *
 * <p>它把「工单要什么」和「库房有什么」两个来源摆在一起逐条判，判不出就是判不出：
 * <ul>
 *   <li>R1 资产 ↔ 工单绑定：资产编号全等 **且** 序列号一致，任一不符即拒判
 *       （依据：spec.md §6 R1，医保局 2 号令第（三）项）；</li>
 *   <li>R2 备件 ↔ 机型绑定：机型全等 **且** 后缀一致，后缀缺失即拒判
 *       （依据：spec.md §6 R2，国卫医发〔2018〕8 号查对制度第 1 条）；</li>
 *   <li>R5 可用量：在库 − 占用；占用缺失即拒判，不把在库当可用
 *       （口径为经验推断，见 spec.md §13 待确认清单）。</li>
 * </ul>
 *
 * <p>每条结论都带出处（文件 + 行号 + 字段 + 原值），缺字段点名，脏值点名，
 * 没有任何一条路径走「静默兜底」。
 */
public final class BindingEngine {

    /** 保修归属口径尚无官方依据，结论一律标来源与置信度，不自动写回（spec.md §13）。 */
    public static final String WARRANTY_BASIS = "经验推断 · 待医学装备科核定（spec.md §13）";

    private final String requestFile;
    private final AlternativeMatrix matrix;
    /** 三源占用读数（sku → 各路读数）；空 = 不做三源核对（Task 19）。 */
    private final Map<String, List<StockConflictChecker.StockReading>> stockSources;

    public BindingEngine(String requestFile) {
        this(requestFile, null, null);
    }

    public BindingEngine(String requestFile, AlternativeMatrix matrix) {
        this(requestFile, matrix, null);
    }

    /**
     * @param matrix       替代件兼容矩阵（可空）
     * @param stockSources 三源占用读数（可空 = 不核对）
     */
    public BindingEngine(String requestFile, AlternativeMatrix matrix,
                         Map<String, List<StockConflictChecker.StockReading>> stockSources) {
        this.requestFile = requestFile;
        this.matrix = matrix;
        this.stockSources = stockSources;
    }

    public List<Conclusion> evaluate(DemandRequest request, List<PartsSnapshot> snapshots) {
        return evaluateWithDecisions(request, snapshots).conclusions();
    }

    /**
     * 判定 + 库存决策（Task 20）：每个件有且仅有一个决策结论
     * （{@link TransitDecider.Decision}，带依据字段与出处）。
     */
    public EvaluationResult evaluateWithDecisions(DemandRequest request, List<PartsSnapshot> snapshots) {
        List<Conclusion> conclusions = new ArrayList<>();
        Map<String, TransitDecider.Result> decisions = new LinkedHashMap<>();
        for (DemandRequest.DemandItem item : request.items()) {
            Conclusion c = evaluateItem(request, item, snapshots);
            conclusions.add(c);
            decisions.put(item.sku(), stockDecisionFor(request, item, snapshots, c));
        }
        return new EvaluationResult(conclusions, decisions);
    }

    public record EvaluationResult(List<Conclusion> conclusions,
                                   Map<String, TransitDecider.Result> decisions) {
    }

    /** 单件库存决策：绑定/字段/数据质量/库存拒判 → 不适用；其余按 TransitDecider 计算。 */
    private TransitDecider.Result stockDecisionFor(DemandRequest request,
                                                   DemandRequest.DemandItem item,
                                                   List<PartsSnapshot> snapshots, Conclusion c) {
        switch (c.reason()) {
            case SKU_NOT_FOUND, AMBIGUOUS_SKU, SKU_LEADING_ZERO_LOST,
                 ASSET_MISMATCH, SERIAL_MISMATCH, WO_MISMATCH, MODEL_SUFFIX_MISMATCH,
                 MISSING_ON_HAND, RESERVED_MISSING, DIRTY_ON_HAND,
                 STOCK_CONFLICT, DIRTY_RESERVED, NOT_FETCHED:
                return TransitDecider.Result.notApplicable(c.reason().zh() + "，库存决策不适用");
            default:
                break;
        }
        String demandSku = TextNormalizer.normalize(item.sku());
        SkuMatcher.Match match = SkuMatcher.match(demandSku, snapshots);
        if (!match.found() || match.hit() == null) {
            return TransitDecider.Result.notApplicable("没有命中库存行");
        }
        return TransitDecider.computeStockDecision(match.hit(), item.qty(),
                parseDate(request.faultDate()));
    }

    private Conclusion evaluateItem(
            DemandRequest request, DemandRequest.DemandItem item, List<PartsSnapshot> snapshots) {
        String demandSku = TextNormalizer.normalize(item.sku());
        SkuMatcher.Match match = SkuMatcher.match(demandSku, snapshots);
        SourceRef requestRef = SourceRef.jsonField(requestFile, "需求件号", demandSku);

        switch (match.kind()) {
            case NONE:
                return Conclusion.rejected(demandSku, item.qty(), ReasonCode.SKU_NOT_FOUND,
                        "导出表里没有件号 " + demandSku + " 的库存行",
                        List.of(), List.of(), List.of(requestRef));

            case AMBIGUOUS:
                List<SourceRef> candidateRefs = new ArrayList<>();
                List<String> candidates = new ArrayList<>();
                PartsSnapshot missingFieldRow = null;
                for (PartsSnapshot c : match.candidates()) {
                    candidates.add("第 " + c.sourceRef().row() + " 行（" + c.location()
                            + "·后缀 " + c.suffix() + "·在库 "
                            + (c.onHand() == null ? "缺" : c.onHand()) + "）");
                    candidateRefs.add(c.sourceRef());
                    if (missingFieldRow == null
                            && (c.onHand() == null || c.reserved() == null)) {
                        missingFieldRow = c;
                    }
                }
                // 多码并存优先级：缺字段优先于歧义（RejectTaxonomy.PRIORITY），
                // 同一条件下只报首要原因；候选明细进 detail 与出处，不丢。
                if (missingFieldRow != null) {
                    boolean onHandMissing = missingFieldRow.onHand() == null;
                    ReasonCode fieldCode = onHandMissing
                            ? ReasonCode.MISSING_ON_HAND : ReasonCode.RESERVED_MISSING;
                    String fieldName = onHandMissing ? "onHand" : "reserved";
                    return Conclusion.rejected(demandSku, item.qty(), fieldCode,
                            "候选第 " + missingFieldRow.sourceRef().row() + " 行缺 " + fieldName
                                    + "（缺字段优先于歧义）；且件号 " + demandSku + " 命中多行，"
                                    + "补齐字段后请人工选型：" + String.join("；", candidates),
                            List.of(fieldName), List.of(),
                            mergeRefs(List.of(requestRef), candidateRefs));
                }
                // binding v9：等价件去重合并 + 候选全序排序（仅写法异名合并；
                // 同写法不同库位/批次是独立库存行，地点信息保留给工程师选型）。
                List<EquivalentMerger.MergedGroup> groups = EquivalentMerger.mergeAndSort(
                        match.candidates(), evidenceBySkuFor(demandSku),
                        c -> warrantyStateOf(request.faultDate(), c));
                List<String> candidateDescs = new ArrayList<>();
                for (EquivalentMerger.MergedGroup g : groups) {
                    List<String> rowsDesc = new ArrayList<>();
                    for (PartsSnapshot r : g.rows()) {
                        rowsDesc.add("第 " + r.sourceRef().row() + " 行（" + r.location()
                                + "·后缀 " + r.suffix() + "·在库 "
                                + (r.onHand() == null ? "缺" : r.onHand()) + "）");
                    }
                    candidateDescs.add("候选 " + g.representativeSku() + " ["
                            + String.join("；", rowsDesc) + "] 排序理由：" + g.sortReason());
                }
                return Conclusion.unresolved(demandSku, item.qty(), ReasonCode.AMBIGUOUS_SKU,
                        "件号 " + demandSku + " 命中 " + match.candidates().size() + " 行，"
                                + "去重合并后 " + groups.size() + " 个候选："
                                + String.join("；", candidateDescs) + "，请人工选型（同输入同序）",
                        List.of(), List.of(), mergeRefs(List.of(requestRef), candidateRefs));

            case EXACT_BUT_DIRTY:
                PartsSnapshot dirtyRow = match.hit();
                String dirtyRaw = dirtyRow.sourceRef().rawValue();
                return Conclusion.rejected(demandSku, item.qty(), ReasonCode.SKU_LEADING_ZERO_LOST,
                        "导出第 " + dirtyRow.sourceRef().row() + " 行的件号是 " + dirtyRaw
                                + "，需求件号 " + demandSku + " 的前导零被 Excel 当数字吃掉了",
                        List.of(), List.of("sku"),
                        List.of(requestRef, dirtyRow.sourceRef()));

            case EXACT:
            case PREFIX:
            default:
                return bind(request, item, demandSku, match.hit());
        }
    }

    /** 三源核对在场时的佐证来源数（排序键第一档）；不在场返回 null（默认 1 路）。 */
    private Map<String, Integer> evidenceBySkuFor(String sku) {
        if (stockSources == null) {
            return null;
        }
        List<StockConflictChecker.StockReading> readings = stockSources.get(sku);
        if (readings == null || readings.isEmpty()) {
            return null;
        }
        return Map.of(sku, readings.size());
    }

    /** 候选排序用的保修档位：保内 / 保外 / null（判不了）。 */
    private String warrantyStateOf(String faultDate, PartsSnapshot row) {
        Warranty w = evaluateWarranty(faultDate, row);
        return switch (w.state()) {
            case IN_WARRANTY -> "保内";
            case OUT_OF_WARRANTY -> "保外";
            case UNDETERMINED -> null;
        };
    }

    /** R1 / R2 绑定 + R5 可用量判定。 */
    private Conclusion bind(
            DemandRequest request, DemandRequest.DemandItem item, String demandSku, PartsSnapshot row) {
        SourceRef rowRef = row.sourceRef();

        if (!TextNormalizer.sameValue(row.assetNo(), request.assetNo())) {
            return Conclusion.rejected(demandSku, item.qty(), ReasonCode.ASSET_MISMATCH,
                    "第 " + rowRef.row() + " 行的资产编号是 " + row.assetNo() + "，工单上的资产编号是 " + request.assetNo(),
                    List.of(), List.of(), List.of(rowRef.at("资产编号", row.assetNo())));
        }
        if (!TextNormalizer.sameValue(row.serialNo(), request.serialNo())) {
            return Conclusion.rejected(demandSku, item.qty(), ReasonCode.SERIAL_MISMATCH,
                    "第 " + rowRef.row() + " 行的序列号是 " + row.serialNo() + "，工单上的序列号是 " + request.serialNo(),
                    List.of(), List.of(), List.of(rowRef.at("序列号", row.serialNo())));
        }
        // R1 扩展：库存行归属的工单号必须与本工单一致，不得跨工单调拨
        // （spec.md §2：woNo 与 assetNo 不匹配 → 拒判；金标准 GOLD-N05）。
        if (!TextNormalizer.sameValue(row.woNo(), request.woNo())) {
            return Conclusion.rejected(demandSku, item.qty(), ReasonCode.WO_MISMATCH,
                    "第 " + rowRef.row() + " 行的工单号是 " + row.woNo() + "，本工单是 " + request.woNo()
                            + "，该库存行不属于本工单",
                    List.of(), List.of(), List.of(rowRef.at("工单号", row.woNo())));
        }
        // R2：机型 ↔ 后缀绑定（SuffixResolver 统一解析；后缀缺失不得按机型前缀放行）。
        SuffixResolver.Result binding = SuffixResolver.resolve(request.model(), request.suffix(), row);
        if (binding.resolution() != SuffixResolver.Resolution.MATCH) {
            return Conclusion.rejected(demandSku, item.qty(), ReasonCode.MODEL_SUFFIX_MISMATCH,
                    binding.detail(), binding.missingFields(), List.of(),
                    List.of(rowRef.at("机型", row.model()), rowRef.at("后缀", row.suffix())));
        }

        // 数量字段缺失要一次说全：在库与占用的缺失都点出来，不让后一个被前一个盖住。
        List<String> missingCounts = new ArrayList<>();
        if (row.onHand() == null) {
            missingCounts.add("onHand");
        }
        if (row.reserved() == null) {
            missingCounts.add("reserved");
        }
        if (!missingCounts.isEmpty()) {
            boolean onHandMissing = row.onHand() == null;
            ReasonCode reason = onHandMissing
                    ? ReasonCode.MISSING_ON_HAND
                    : ReasonCode.RESERVED_MISSING;
            String detail = onHandMissing
                    ? "第 " + rowRef.row() + " 行没有在库量"
                    : "第 " + rowRef.row() + " 行没有占用量，库存系统未维护占用量，不能把在库 "
                            + row.onHand() + " 件当可用";
            if (missingCounts.size() > 1) {
                detail = detail + "，两个数量列都没维护";
            }
            return Conclusion.rejected(demandSku, item.qty(), reason, detail,
                    missingCounts, List.of(),
                    List.of(rowRef.at("在库量", row.onHand() == null ? null : String.valueOf(row.onHand())),
                            rowRef.at("已占用", row.reserved() == null ? null : String.valueOf(row.reserved()))));
        }
        if (row.onHand() < 0) {
            return Conclusion.rejected(demandSku, item.qty(), ReasonCode.DIRTY_ON_HAND,
                    "第 " + rowRef.row() + " 行的在库量是负数 " + row.onHand(),
                    List.of(), List.of("onHand"), List.of(rowRef.at("在库量", String.valueOf(row.onHand()))));
        }

        // binding v5：三源占用交叉核对 —— 权威源冲突或脏占用先拒判，不进可递交清单。
        Conclusion conflict = checkStockConflict(request, item, demandSku, row);
        if (conflict != null) {
            return conflict;
        }

        int available = row.onHand() - row.reserved();
        if (available < item.qty()) {
            // binding v3：库存不够 → 先查替代件兼容矩阵（有证据才判兼容，没有就走数量拒判）。
            Conclusion alternative = judgeAlternative(request, item, demandSku, row, available);
            if (alternative != null) {
                return alternative;
            }
            // binding v6：在途决策 —— 现取 / 等在途 / 需替代件 / ETA 非法。
            TransitDecider.Result td = TransitDecider.decideInsufficient(
                    row.onHand(), available, item.qty(), row.inTransitEta(),
                    parseDate(request.faultDate()), row);
            List<SourceRef> qtyRefs = mergeRefs(
                    List.of(rowRef.at("在库量", String.valueOf(row.onHand())),
                            rowRef.at("已占用", String.valueOf(row.reserved()))),
                    td.refs());
            switch (td.decision()) {
                case ETA_INVALID:
                    return Conclusion.unresolved(demandSku, item.qty(), ReasonCode.ETA_INVALID,
                            td.detail(), List.of("inTransitEta"), List.of(), qtyRefs);
                case NEED_SUBSTITUTE:
                    return Conclusion.unresolved(demandSku, item.qty(), ReasonCode.NEED_SUBSTITUTE,
                            td.detail(), List.of(), List.of(), qtyRefs);
                case WAIT_IN_TRANSIT:
                    return Conclusion.unresolved(demandSku, item.qty(), ReasonCode.WAIT_IN_TRANSIT,
                            td.detail(), List.of(), List.of(), qtyRefs);
                default:
                    // STOCK_REJECT：firm 拒判（在库但被占满/不够，且无在途）。
                    if (available <= 0) {
                        return Conclusion.rejected(demandSku, item.qty(), ReasonCode.NO_AVAILABLE_QTY,
                                "第 " + rowRef.row() + " 行在库 " + row.onHand() + " 件，已占用 " + row.reserved() + " 件，可用为零",
                                List.of(), List.of(), List.of(rowRef.at("在库量", String.valueOf(row.onHand())),
                                        rowRef.at("已占用", String.valueOf(row.reserved()))));
                    }
                    return Conclusion.rejected(demandSku, item.qty(), ReasonCode.INSUFFICIENT_QTY,
                            "第 " + rowRef.row() + " 行可用 " + available + " 件，不够这一单要的 " + item.qty() + " 件",
                            List.of(), List.of(), List.of(rowRef.at("在库量", String.valueOf(row.onHand())),
                                    rowRef.at("已占用", String.valueOf(row.reserved()))));
            }
        }

        // 保修归属（R4）：口径待核定，判不出就不进写回清单。
        Warranty warranty = evaluateWarranty(request.faultDate(), row);
        if (warranty.state() == WarrantyState.UNDETERMINED) {
            return Conclusion.unresolved(demandSku, item.qty(), ReasonCode.WARRANTY_RANGE_MISSING,
                    warranty.detail(), warranty.missingFields(), List.of(), warranty.refs());
        }

        List<SourceRef> refs = new ArrayList<>();
        refs.add(rowRef.at("备件料号", row.sku()));
        refs.add(rowRef.at("在库量", String.valueOf(row.onHand())));
        refs.add(rowRef.at("已占用", String.valueOf(row.reserved())));
        refs.add(rowRef.at("库位", row.location()));
        if (!isBlank(row.inTransitEta())) {
            refs.add(rowRef.at("在途到货", row.inTransitEta()));
        }
        refs.add(rowRef.at("保修起", row.warrantyFrom()));
        refs.add(rowRef.at("保修止", row.warrantyTo()));
        refs.add(rowRef.at("合同号", row.contractNo()));
        refs.add(SourceRef.jsonField(requestFile, "资产编号", request.assetNo()));
        refs.add(SourceRef.jsonField(requestFile, "序列号", request.serialNo()));

        String detail = row.location() + " 在库 " + row.onHand() + " 件、占用 " + row.reserved()
                + " 件、可用 " + available + " 件；" + warranty.detail();
        return Conclusion.accepted(demandSku, item.qty(), detail, refs, available,
                warranty.state().zh(), WARRANTY_BASIS + " · 置信度：" + warranty.confidence(),
                row.inTransitEta(), row.location());
    }

    public enum WarrantyState {
        IN_WARRANTY("保内"),
        OUT_OF_WARRANTY("保外"),
        UNDETERMINED("保修判不了");

        private final String zh;

        WarrantyState(String zh) {
            this.zh = zh;
        }

        public String zh() {
            return zh;
        }
    }

    /**
     * 替代件路径（binding v3）：库存不够且矩阵里有该原件的候选 → 出兼容结论。
     * COMPATIBLE → ACCEPT（标「待人工选型」，不自动写回）；INCOMPATIBLE → REJECT；
     * UNVERIFIED/UNRESOLVED → UNRESOLVED 并列候选。矩阵为空返回 null（走数量拒判）。
     */
    private Conclusion judgeAlternative(DemandRequest request, DemandRequest.DemandItem item,
                                        String demandSku, PartsSnapshot row, int available) {
        if (matrix == null) {
            return null;
        }
        AlternativeMatrix.Judgment alt = matrix.judgeBest(demandSku, parseDate(request.faultDate()));
        if (alt == null) {
            return null;
        }
        List<SourceRef> refs = new ArrayList<>(alt.evidenceRefs());
        refs.add(row.sourceRef().at("在库量", String.valueOf(row.onHand())));
        refs.add(row.sourceRef().at("已占用", String.valueOf(row.reserved())));
        String stockNote = "第 " + row.sourceRef().row() + " 行在库 " + row.onHand()
                + " 件、占用 " + row.reserved() + " 件、可用 " + available + " 件";
        switch (alt.compatibility()) {
            case COMPATIBLE: {
                Warranty warranty = evaluateWarranty(request.faultDate(), row);
                if (warranty.state() == WarrantyState.UNDETERMINED) {
                    return Conclusion.unresolved(demandSku, item.qty(),
                            ReasonCode.WARRANTY_RANGE_MISSING,
                            warranty.detail() + "；另替代件 " + alt.candidate().sku()
                                    + " 需人工选型", warranty.missingFields(), List.of(), warranty.refs());
                }
                return Conclusion.accepted(demandSku, item.qty(),
                        stockNote + "；" + alt.detail(), refs, null,
                        warranty.state().zh(),
                        WARRANTY_BASIS + " · 置信度：" + warranty.confidence(),
                        row.inTransitEta(), row.location());
            }
            case INCOMPATIBLE:
                return Conclusion.rejected(demandSku, item.qty(), ReasonCode.INCOMPATIBLE,
                        stockNote + "；" + alt.detail(), List.of(), List.of(), refs);
            default:
                return Conclusion.unresolved(demandSku, item.qty(), ReasonCode.UNVERIFIED_COMPAT,
                        stockNote + "；" + alt.detail(), List.of(), List.of(), refs);
        }
    }

    /**
     * 三源占用交叉核对（Task 19）：有读数才核。
     * 权威源（api/dbView）脏 → REJECT DIRTY_RESERVED「库存占用异常，请库管核对」；
     * 仅补充源（file）脏 → UNRESOLVED 并列待人工；权威两源冲突 → UNRESOLVED
     * STOCK_CONFLICT 并列两套数字与来源定位；三源一致 → null（继续正常判定）。
     */
    private Conclusion checkStockConflict(DemandRequest request, DemandRequest.DemandItem item,
                                          String demandSku, PartsSnapshot row) {
        if (stockSources == null || stockSources.isEmpty()) {
            return null;
        }
        List<StockConflictChecker.StockReading> readings = stockSources.get(demandSku);
        if (readings == null || readings.isEmpty()) {
            return null;
        }
        StockConflictChecker.ConflictReport report =
                StockConflictChecker.compare(demandSku, request.assetNo(), readings);

        List<SourceRef> refs = new ArrayList<>();
        for (StockConflictChecker.StockReading r : readings) {
            refs.add(SourceRef.jsonField("stock:" + r.source(), r.locator(),
                    "onHand=" + r.onHand() + " reserved=" + r.reserved()
                            + " @" + (r.retrievedAt() == null ? "?" : r.retrievedAt())));
        }
        refs.add(row.sourceRef());

        if (report.dirty()) {
            boolean authoritativeDirty = "api".equals(report.dirtySource())
                    || "dbView".equals(report.dirtySource());
            if (authoritativeDirty || readings.size() == 1) {
                return Conclusion.rejected(demandSku, item.qty(), ReasonCode.DIRTY_RESERVED,
                        "库存占用异常，请库管核对：" + String.join("；", report.diffs()),
                        List.of(), List.of("reserved", "onHand"), refs);
            }
            return Conclusion.unresolved(demandSku, item.qty(), ReasonCode.STOCK_CONFLICT,
                    "补充源有脏占用，与权威源并列待人工核对：" + String.join("；", report.diffs()),
                    List.of(), List.of("reserved", "onHand"), refs);
        }
        if (!report.consistent()) {
            return Conclusion.unresolved(demandSku, item.qty(), ReasonCode.STOCK_CONFLICT,
                    "三源占用冲突，请库管/信息科核对哪路权威：" + String.join("；", report.diffs()),
                    List.of(), List.of(), refs);
        }
        return null;
    }

    private record Warranty(WarrantyState state, String detail, List<String> missingFields,
                            List<SourceRef> refs, String confidence) {
    }

    /**
     * 保修归属判定委托 {@link WarrantyEvaluator}（Task 18 三档 + 置信度）。
     * 档位映射：临界归入保内（verdict 级状态不变，临界标记进 detail 与置信度），
     * 判不了 → UNDETERMINED（拒判并点名缺字段）。
     */
    private Warranty evaluateWarranty(String faultDate, PartsSnapshot row) {
        WarrantyEvaluator.Result r = WarrantyEvaluator.evaluate(faultDate, row, null, null);
        WarrantyState state = switch (r.tier()) {
            case IN_WARRANTY, CRITICAL -> WarrantyState.IN_WARRANTY;
            case OUT_OF_WARRANTY -> WarrantyState.OUT_OF_WARRANTY;
            case UNDETERMINED -> WarrantyState.UNDETERMINED;
        };
        return new Warranty(state, r.detail(), r.missingFields(), r.refs(), r.confidence());
    }

    private LocalDate parseDate(String raw) {
        if (isBlank(raw)) {
            return null;
        }
        String t = raw.trim();
        if (t.contains(" ")) {
            t = t.split(" ")[0];
        }
        try {
            return LocalDate.parse(t);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private List<SourceRef> mergeRefs(List<SourceRef> a, List<SourceRef> b) {
        List<SourceRef> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    /** 供上层统计用：本轮判定里出现的结论类别。 */
    public static Verdict verdictOf(Conclusion c) {
        return c.verdict();
    }
}
