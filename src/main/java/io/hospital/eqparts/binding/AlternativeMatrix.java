package io.hospital.eqparts.binding;

import io.hospital.eqparts.domain.SourceRef;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 替代件兼容矩阵（Task 17，binding v3，spec.md §6 R3）。
 *
 * <p>同型号不同后缀、国产替代件、跨品牌兼容件在院内常以备件目录备注与历年换件记录
 * 的形式存在。本矩阵把「兼容」从人工记忆变成**可核对的证据矩阵**：
 * 没有证据就不判兼容。
 *
 * <p>判定算子（口径见 spec.md §6 R3 与 §13 待确认清单）：
 * <ul>
 *   <li>有**厂商兼容声明**（MANIFEST_DECLARATION，声明级·强）且在有效年限内 → COMPATIBLE；</li>
 *   <li>或 **≥ 2 次历史实际换件**（HISTORICAL_SWAP，历史换件级·中）且无反例且在有效年限内
 *       → COMPATIBLE；</li>
 *   <li>仅 1 次历史换件 / 仅目录备注（CATALOG_NOTE，备注级·弱）→ UNVERIFIED；</li>
 *   <li>出现过**装不上或返修**（反例）→ 降级 INCOMPATIBLE 并附反例定位；</li>
 *   <li>证据超出有效年限（5 年）→ UNVERIFIED 并标「历史参考 · 需核实」；</li>
 *   <li>无任何证据 → UNRESOLVED，处置建议「需人工选型」。</li>
 * </ul>
 *
 * <p>兼容结论必须带 evidenceRefs（来源 + 行号或单号）；按 spec.md §13，
 * 替代件兼容口径无官方依据，结论一律标「待人工选型」，不自动写回。
 */
public final class AlternativeMatrix {

    /** 证据类型与强度等级。 */
    public enum EvidenceType {
        /** 厂商兼容声明（声明级 · 强）。 */
        MANIFEST_DECLARATION("厂商兼容声明", "声明级·强"),
        /** 历史实际换件记录（历史换件级 · 中）。 */
        HISTORICAL_SWAP("历史实际换件", "历史换件级·中"),
        /** 备件目录备注（备注级 · 弱，不构成兼容证据）。 */
        CATALOG_NOTE("目录备注", "备注级·弱");

        private final String zh;
        private final String strength;

        EvidenceType(String zh, String strength) {
            this.zh = zh;
            this.strength = strength;
        }

        public String zh() {
            return zh;
        }

        public String strength() {
            return strength;
        }
    }

    /** 一条证据：来源类型 / 来源定位 / 强度等级 / 记录时间 / 是否反例。 */
    public record Evidence(
            EvidenceType type,
            String locator,
            LocalDate recordDate,
            boolean counterExample,
            String counterRef) {

        public String strength() {
            return type.strength();
        }

        public SourceRef toSourceRef() {
            return SourceRef.jsonField(locator == null ? "替代件证据" : locator,
                    type.zh(), counterExample ? "反例：" + (counterRef == null ? "" : counterRef) : "兼容证据");
        }
    }

    /** 一个候选替代件：件号 + 对应的原件号 + 证据条目。 */
    public record Candidate(String sku, String forSku, List<Evidence> evidences) {

        public Candidate {
            if (evidences == null) {
                evidences = List.of();
            }
        }
    }

    public enum Compatibility {
        COMPATIBLE("兼容（证据充分）"),
        UNVERIFIED("兼容未验证（证据不足）"),
        INCOMPATIBLE("不兼容（有反例）"),
        UNRESOLVED("无证据判不了");

        private final String zh;

        Compatibility(String zh) {
            this.zh = zh;
        }

        public String zh() {
            return zh;
        }
    }

    public record Judgment(
            Candidate candidate,
            Compatibility compatibility,
            String detail,
            List<SourceRef> evidenceRefs,
            String handlingHint,
            boolean expired) {
    }

    /** 证据有效年限：历史换件与厂商声明超过 5 年即「历史参考 · 需核实」。 */
    public static final int EVIDENCE_VALID_YEARS = 5;

    private final List<Candidate> candidates = new ArrayList<>();

    public AlternativeMatrix add(Candidate candidate) {
        candidates.add(candidate);
        return this;
    }

    public List<Candidate> all() {
        return List.copyOf(candidates);
    }

    /** 取某原件号的全部候选替代件。 */
    public List<Candidate> candidatesFor(String forSku) {
        List<Candidate> hit = new ArrayList<>();
        for (Candidate c : candidates) {
            if (c.forSku() != null && c.forSku().equals(forSku)) {
                hit.add(c);
            }
        }
        return hit;
    }

    /**
     * 对单个候选做兼容判定。asOf 取故障日（缺失则取当天）。
     */
    public Judgment judge(Candidate candidate, LocalDate asOf) {
        LocalDate reference = asOf == null ? LocalDate.now() : asOf;
        List<SourceRef> refs = new ArrayList<>();
        for (Evidence e : candidate.evidences()) {
            refs.add(e.toSourceRef());
        }

        // 1) 反例优先：装不上 / 返修 → 降级 INCOMPATIBLE 并附反例定位。
        for (Evidence e : candidate.evidences()) {
            if (e.counterExample()) {
                String counterWhere = e.counterRef() == null || e.counterRef().isBlank()
                        ? (e.locator() == null ? "历史记录" : e.locator())
                        : e.counterRef();
                return new Judgment(candidate, Compatibility.INCOMPATIBLE,
                        "替代件 " + candidate.sku() + " 出现过装不上或返修（反例定位：" + counterWhere
                                + "），不得作为兼容替代件使用",
                        refs, "请备件管理员重新选型；本替代件不再推荐", false);
            }
        }

        // 2) 证据有效期检查。
        boolean anyExpired = false;
        for (Evidence e : candidate.evidences()) {
            if (e.recordDate() != null
                    && ChronoUnit.YEARS.between(e.recordDate(), reference) > EVIDENCE_VALID_YEARS) {
                anyExpired = true;
            }
        }

        long declarations = candidate.evidences().stream()
                .filter(e -> e.type() == EvidenceType.MANIFEST_DECLARATION).count();
        long swaps = candidate.evidences().stream()
                .filter(e -> e.type() == EvidenceType.HISTORICAL_SWAP).count();
        long notes = candidate.evidences().stream()
                .filter(e -> e.type() == EvidenceType.CATALOG_NOTE).count();

        // 3) 厂商声明（强证据）且在年限内 → COMPATIBLE。
        if (declarations > 0 && !anyExpired) {
            return new Judgment(candidate, Compatibility.COMPATIBLE,
                    "替代件 " + candidate.sku() + " 有厂商兼容声明（" + declarations + " 条，"
                            + EvidenceType.MANIFEST_DECLARATION.strength() + "），判兼容；"
                            + "按 spec.md §13 仍标「待人工选型」，不自动写回",
                    refs, "需人工选型确认后进入草稿，不自动写回；保外费用另需二次确认", false);
        }

        // 4) ≥2 次历史实际换件且无反例且在年限内 → COMPATIBLE。
        if (swaps >= 2 && !anyExpired) {
            return new Judgment(candidate, Compatibility.COMPATIBLE,
                    "替代件 " + candidate.sku() + " 有 " + swaps + " 次历史实际换件记录且无反例（"
                            + EvidenceType.HISTORICAL_SWAP.strength() + "），判兼容；仍标「待人工选型」",
                    refs, "需人工选型确认后进入草稿，不自动写回", false);
        }

        // 5) 其余一律 UNVERIFIED / UNRESOLVED —— 不猜。
        if (candidate.evidences().isEmpty()) {
            return new Judgment(candidate, Compatibility.UNRESOLVED,
                    "替代件 " + candidate.sku() + " 没有任何兼容证据，判不了",
                    refs, "需人工选型：请备件管理员核对厂商目录或历年换件记录", false);
        }
        if (anyExpired) {
            return new Judgment(candidate, Compatibility.UNVERIFIED,
                    "替代件 " + candidate.sku() + " 的证据超出有效年限（" + EVIDENCE_VALID_YEARS + " 年），"
                            + "标「历史参考 · 需核实」，不判兼容",
                    refs, "需人工选型：先核实现有兼容口径是否仍有效", true);
        }
        if (swaps == 1) {
            return new Judgment(candidate, Compatibility.UNVERIFIED,
                    "替代件 " + candidate.sku() + " 仅 1 次历史换件记录，证据不足（需 ≥ 2 次且无反例）",
                    refs, "需人工选型", false);
        }
        if (notes > 0) {
            return new Judgment(candidate, Compatibility.UNVERIFIED,
                    "替代件 " + candidate.sku() + " 仅有目录备注（" + EvidenceType.CATALOG_NOTE.strength()
                            + "），备注不构成兼容证据",
                    refs, "需人工选型：请备件管理员向厂商核实兼容性", false);
        }
        return new Judgment(candidate, Compatibility.UNVERIFIED,
                "替代件 " + candidate.sku() + " 证据不足", refs, "需人工选型", false);
    }

    /**
     * 多候选仲裁：有 COMPATIBLE → 取第一个兼容候选；否则有 INCOMPATIBLE → 拒绝并点名；
     * 其余 → UNVERIFIED 并列候选。
     */
    public Judgment judgeBest(String forSku, LocalDate asOf) {
        List<Candidate> list = candidatesFor(forSku);
        if (list.isEmpty()) {
            return null;
        }
        Judgment compatible = null;
        Judgment incompatible = null;
        List<Judgment> all = new ArrayList<>();
        for (Candidate c : list) {
            Judgment j = judge(c, asOf);
            all.add(j);
            if (j.compatibility() == Compatibility.COMPATIBLE && compatible == null) {
                compatible = j;
            }
            if (j.compatibility() == Compatibility.INCOMPATIBLE && incompatible == null) {
                incompatible = j;
            }
        }
        if (compatible != null) {
            return compatible;
        }
        if (incompatible != null) {
            return incompatible;
        }
        // 全部 UNVERIFIED / UNRESOLVED：并列展示。
        StringBuilder detail = new StringBuilder("原件 " + forSku + " 的替代件候选证据均不足：");
        for (Judgment j : all) {
            detail.append(j.candidate().sku()).append("（").append(j.compatibility().zh()).append("）；");
        }
        return new Judgment(list.get(0), Compatibility.UNVERIFIED,
                detail.substring(0, detail.length() - 1) + " 需人工选型",
                all.stream().flatMap(j -> j.evidenceRefs().stream()).toList(),
                "需人工选型：请备件管理员核对厂商目录或历年换件记录", false);
    }

    // ------------------------------------------------------------------
    // 历史换件记录检索（Task 17 步骤 3）：按机型 + 后缀 + 故障现象关键词
    // 取历史结案工单里的实际更换件号与取料库位，转成候选证据。
    // Task 31 会在 KnowledgeIndex 上落完整召回；此处是判定算子的证据入口。
    // ------------------------------------------------------------------

    /** 一条历史结案工单的换件记录。 */
    public record PastSwapOrder(
            String woNo,
            String closedAt,
            String model,
            String suffix,
            String phenomenon,
            String swappedSku,
            String pickLocation,
            boolean counterExample) {
    }

    /**
     * 从历史结案工单构造矩阵：机型全等且后缀一致、故障现象含关键词的记录，
     * 按实际更换件号分组生成 HISTORICAL_SWAP 证据（locator = 单号 + 结案日 + 取料库位）。
     */
    public static AlternativeMatrix fromHistory(
            String demandSku, String model, String suffix, String phenomenonKeyword,
            List<PastSwapOrder> orders) {
        AlternativeMatrix matrix = new AlternativeMatrix();
        if (orders == null) {
            return matrix;
        }
        Map<String, List<Evidence>> grouped = new LinkedHashMap<>();
        for (PastSwapOrder o : orders) {
            if (o.model() == null || !o.model().equals(model)) {
                continue;
            }
            if (suffix != null && !suffix.isBlank()
                    && (o.suffix() == null || !o.suffix().equals(suffix))) {
                continue;
            }
            if (phenomenonKeyword != null && !phenomenonKeyword.isBlank()
                    && (o.phenomenon() == null || !o.phenomenon().contains(phenomenonKeyword))) {
                continue;
            }
            LocalDate closed = null;
            if (o.closedAt() != null && !o.closedAt().isBlank()) {
                try {
                    closed = LocalDate.parse(o.closedAt());
                } catch (Exception ignored) {
                    // 结案日期非法 → 无日期证据（判定算子按最弱处理）
                }
            }
            String locator = o.woNo() + " 结案 " + (o.closedAt() == null ? "?" : o.closedAt())
                    + " 取料 " + (o.pickLocation() == null ? "?" : o.pickLocation());
            grouped.computeIfAbsent(o.swappedSku(), k -> new ArrayList<>())
                    .add(new Evidence(EvidenceType.HISTORICAL_SWAP, locator, closed,
                            o.counterExample(), o.counterExample() ? locator : null));
        }
        for (Map.Entry<String, List<Evidence>> e : grouped.entrySet()) {
            matrix.add(new Candidate(e.getKey(), demandSku, List.copyOf(e.getValue())));
        }
        return matrix;
    }
}