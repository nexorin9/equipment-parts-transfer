package io.hospital.eqparts.binding;

import io.hospital.eqparts.domain.Conclusion;
import io.hospital.eqparts.domain.Verdict;

import java.util.ArrayList;
import java.util.List;

/**
 * 保修口径与写回清单的联动（Task 18，spec.md §13 待确认清单）。
 *
 * <p>保修区间口径属**经验推断 · 待医学装备科书面核定**。核定前：
 * <ul>
 *   <li>可写回清单（autoWritable）**恒空** —— 任何保修结论都不自动写回；</li>
 *   <li>全部结论只进人工确认清单（manualConfirmation）—— 工程师逐条勾选、
 *       保外条目另需成本二次确认（CONFIRMED_COST，SubmitGateEvaluator 守住）。</li>
 * </ul>
 * 核定后（criteriaConfirmed=true）：保内/临界条目可进可写回清单，
 * **保外条目永远不进**（花钱必须人工二次确认，与口径核定无关）。
 */
public final class WarrantyPolicy {

    private final boolean criteriaConfirmed;

    public WarrantyPolicy(boolean criteriaConfirmed) {
        this.criteriaConfirmed = criteriaConfirmed;
    }

    /** 可自动写回的条目（口径未核定时恒空）。 */
    public List<Conclusion> autoWritable(List<Conclusion> conclusions) {
        List<Conclusion> writable = new ArrayList<>();
        if (!criteriaConfirmed) {
            return writable;
        }
        for (Conclusion c : conclusions) {
            if (c.verdict() != Verdict.ACCEPT) {
                continue;
            }
            // 保外永远人工二次确认，不进自动写回。
            if ("保外".equals(c.warrantyState())) {
                continue;
            }
            writable.add(c);
        }
        return writable;
    }

    /** 只进人工确认清单的条目（口径未核定时 = 全部结论）。 */
    public List<Conclusion> manualConfirmation(List<Conclusion> conclusions) {
        List<Conclusion> manual = new ArrayList<>();
        for (Conclusion c : conclusions) {
            if (!autoWritable(conclusions).contains(c)) {
                manual.add(c);
            }
        }
        return manual;
    }

    public boolean isCriteriaConfirmed() {
        return criteriaConfirmed;
    }

    /** 给窗口/报告的一句话说明。 */
    public String explanation() {
        return criteriaConfirmed
                ? "保修口径已核定：保内/临界条目可写回；保外条目仍需成本二次确认"
                : "保修口径属经验推断 · 待医学装备科核定：全部保修结论只进人工确认清单，不自动写回（spec.md §13）";
    }
}