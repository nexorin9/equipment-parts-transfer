package io.hospital.eqparts.binding;

import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.TextNormalizer;

import java.util.List;

/**
 * R2 机型 ↔ 后缀绑定解析（判定内核 v1，spec.md §6 R2）。
 *
 * <p>查对制度要求设备设施运行必须是可核对事实源：机型全等**且**后缀一致才算绑定；
 * 后缀缺失不得按机型前缀放行（spec.md §2：后缀缺失 → 无法绑定，拒判）。
 * 归一只处理写法差异（全角/空格），不改变业务含义。
 */
public final class SuffixResolver {

    public enum Resolution {
        /** 机型全等且后缀一致。 */
        MATCH,
        /** 机型不符。 */
        MODEL_MISMATCH,
        /** 同型号不同后缀 —— 不可直接换件。 */
        SUFFIX_MISMATCH,
        /** 任一侧后缀缺失 —— 无法确认绑定。 */
        SUFFIX_MISSING
    }

    public record Result(Resolution resolution, String detail, List<String> missingFields) {
    }

    private SuffixResolver() {
    }

    public static Result resolve(String requestModel, String requestSuffix, PartsSnapshot row) {
        int r = row.sourceRef() == null ? 0 : row.sourceRef().row();
        String where = r > 0 ? ("第 " + r + " 行") : "库存行";

        if (!TextNormalizer.sameValue(row.model(), requestModel)) {
            return new Result(Resolution.MODEL_MISMATCH,
                    where + "的机型是 " + row.model() + "，工单上的机型是 " + requestModel,
                    List.of());
        }
        boolean rowMissing = isBlank(row.suffix());
        boolean reqMissing = isBlank(requestSuffix);
        if (rowMissing || reqMissing) {
            return new Result(Resolution.SUFFIX_MISSING,
                    where + "后缀缺失（工单后缀：" + (reqMissing ? "（缺）" : requestSuffix)
                            + "，库存后缀：" + (rowMissing ? "（缺）" : row.suffix())
                            + "），无法确认绑定，不得按机型前缀放行",
                    List.of("suffix"));
        }
        if (!TextNormalizer.sameValue(row.suffix(), requestSuffix)) {
            return new Result(Resolution.SUFFIX_MISMATCH,
                    where + "的后缀是 " + row.suffix() + "，工单上的后缀是 " + requestSuffix
                            + "，同型号不同后缀不可直接换件",
                    List.of());
        }
        return new Result(Resolution.MATCH, "机型与后缀一致", List.of());
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}