package io.hospital.eqparts.agent;

import io.hospital.eqparts.domain.ToolFamily;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 标准工具目录：spec.md §11 的 5 个院内工具 + 1 个本地草稿工具。
 *
 * <ul>
 *   <li>{@code read_asset}（READ）—— 读资产档案；</li>
 *   <li>{@code read_parts}（READ）—— 读库存与占用；</li>
 *   <li>{@code read_warranty}（READ）—— 读保修条款；</li>
 *   <li>{@code read_history_orders}（READ）—— 读历史结案工单；</li>
 *   <li>{@code submit_dispatch_request}（ACT）—— 写回 ITSM（唯一改变真实业务状态的工具，
 *       EDIT 模式 + 确认闸门双开才允许派发）；</li>
 *   <li>{@code save_draft}（MUTATE）—— 草稿落本机线程账（PLAN 模式的本地变更落点）。</li>
 * </ul>
 *
 * <p>处理实现以函数注入：Task 12 接真实适配器（HttpInterfaceAdapter / DbViewAdapter /
 * DispatchRequestClient），测试层接脱敏替身 —— 产品代码不绑定任何具体实现。
 */
public final class AgentTools {

    public static final String READ_ASSET = "read_asset";
    public static final String READ_PARTS = "read_parts";
    public static final String READ_WARRANTY = "read_warranty";
    public static final String READ_HISTORY = "read_history_orders";
    public static final String SUBMIT_DISPATCH = "submit_dispatch_request";
    public static final String SAVE_DRAFT = "save_draft";

    private AgentTools() {
    }

    public static ToolCatalog standard(
            Function<Map<String, Object>, ToolResult> readAsset,
            Function<Map<String, Object>, ToolResult> readParts,
            Function<Map<String, Object>, ToolResult> readWarranty,
            Function<Map<String, Object>, ToolResult> readHistory,
            Function<Map<String, Object>, ToolResult> submitDispatch,
            Function<Map<String, Object>, ToolResult> saveDraft) {
        ToolCatalog catalog = new ToolCatalog();
        // Task 28：入参 JSON Schema + 返回结构钉进注册表 —— 模型不得自造字段，
        // 畸形返回不当结论。件号/资产号格式用 pattern 固定。
        catalog.register(new ToolContract(READ_ASSET, ToolFamily.READ,
                ModeProfile.WritePolicy.NONE, "读资产档案（资产编号 → 机型/后缀/序列号/保修字段）",
                readAsset::apply,
                new ToolSchema.InputSchema(List.of("assetNo"),
                        Map.of("assetNo", ToolSchema.PropertySpec.codedString(
                                "^[A-Za-z0-9._-]+$", 64))),
                ToolSchema.ReturnShape.object("assetNo", "model", "serialNo")));
        catalog.register(new ToolContract(READ_PARTS, ToolFamily.READ,
                ModeProfile.WritePolicy.NONE, "读库存与占用（件号+库房 → 在库/占用/在途/库位）",
                readParts::apply,
                new ToolSchema.InputSchema(List.of("sku"),
                        Map.of("sku", ToolSchema.PropertySpec.codedString(
                                        "^[0-9A-Za-z-]+$", 32),
                                "warehouse", ToolSchema.PropertySpec.optionalString(64))),
                ToolSchema.ReturnShape.object("sku", "onHand", "reserved")));
        catalog.register(new ToolContract(READ_WARRANTY, ToolFamily.READ,
                ModeProfile.WritePolicy.NONE, "读保修条款（合同号 → 保修起止与承保厂商）",
                readWarranty::apply,
                new ToolSchema.InputSchema(List.of("assetNo"),
                        Map.of("assetNo", ToolSchema.PropertySpec.codedString(
                                "^[A-Za-z0-9._-]+$", 64))),
                // 保修是可选补全：返回须为对象，键可缺（缺了走「保修判不了」而非契约违例）。
                ToolSchema.ReturnShape.object()));
        catalog.register(new ToolContract(READ_HISTORY, ToolFamily.READ,
                ModeProfile.WritePolicy.NONE, "读历史结案工单（机型+件号 → 实际更换件号与取料库位）",
                readHistory::apply,
                new ToolSchema.InputSchema(List.of(),
                        Map.of("model", ToolSchema.PropertySpec.optionalString(32),
                                "sku", ToolSchema.PropertySpec.codedString("^[0-9A-Za-z-]+$", 32))),
                ToolSchema.ReturnShape.array()));
        catalog.register(new ToolContract(SAVE_DRAFT, ToolFamily.MUTATE,
                ModeProfile.WritePolicy.LOCAL_ONLY, "草稿落本机线程账（不外发）",
                saveDraft::apply,
                new ToolSchema.InputSchema(List.of("threadId", "draftJson"),
                        Map.of("threadId", ToolSchema.PropertySpec.codedString(
                                        "^TH-[A-Za-z0-9-]+$", 64),
                                "draftJson", ToolSchema.PropertySpec.longText(1_000_000))),
                ToolSchema.ReturnShape.object()));
        catalog.register(new ToolContract(SUBMIT_DISPATCH, ToolFamily.ACT,
                ModeProfile.WritePolicy.EXTERNAL, "写回 ITSM 调拨申请（唯一外发工具）",
                submitDispatch::apply,
                new ToolSchema.InputSchema(List.of("threadId", "woNo", "draftJson", "operator"),
                        Map.of("threadId", ToolSchema.PropertySpec.codedString(
                                        "^TH-[A-Za-z0-9-]+$", 64),
                                "woNo", ToolSchema.PropertySpec.string(64),
                                "draftJson", ToolSchema.PropertySpec.longText(1_000_000),
                                "operator", ToolSchema.PropertySpec.string(64))),
                ToolSchema.ReturnShape.object("receiptNo")));
        return catalog;
    }

    /**
     * 模型网关 tools 通道的工具声明（Task 32）：参数 schema 取自工具契约注册表
     * （Task 28 钉死的入参 schema）——模型不得自造字段。
     */
    public static List<io.hospital.eqparts.gateway.ModelGateway.ToolSpec> toolSpecs(
            ToolCatalog catalog) {
        List<io.hospital.eqparts.gateway.ModelGateway.ToolSpec> specs = new java.util.ArrayList<>();
        for (ToolContract t : catalog.all()) {
            specs.add(new io.hospital.eqparts.gateway.ModelGateway.ToolSpec(
                    t.name(), t.description(),
                    ToolSchema.toJsonSchemaString(t.inputSchema())));
        }
        return List.copyOf(specs);
    }
}