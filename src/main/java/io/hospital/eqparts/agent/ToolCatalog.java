package io.hospital.eqparts.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具目录：登记 + 自检 + 按模式派发（spec.md §11：catalog.byName / catalog.dispatch 语义）。
 *
 * <p>注册表自检（启动时）：工具名唯一、family 与写策略齐全、处理实现非空 ——
 * 任何一项不合直接抛错，不留「看起来注册了其实不能用」的工具。
 *
 * <p>派发纪律：越权（模式白名单外）与未知工具都返回**可读拒绝原因**，不抛异常栈；
 * 处理实现抛出的运行时异常记为「一次可恢复失败」（{@link ToolResult#failed}），
 * 由调用方（AgentLoop）把对应结论标「未取到」，不中断整轮。
 */
public final class ToolCatalog {

    private final Map<String, ToolContract> tools = new LinkedHashMap<>();

    public void register(ToolContract contract) {
        selfCheckOne(contract);
        if (tools.containsKey(contract.name())) {
            throw new IllegalStateException("工具名重复注册：" + contract.name());
        }
        tools.put(contract.name(), contract);
    }

    public ToolContract byName(String name) {
        ToolContract t = tools.get(name);
        if (t == null) {
            throw new IllegalArgumentException("未知工具：" + name);
        }
        return t;
    }

    public List<ToolContract> all() {
        return List.copyOf(tools.values());
    }

    public int size() {
        return tools.size();
    }

    /** 全表自检：名字唯一、家族与写策略齐全、处理实现非空、schema 可编译。返回问题清单（空 = 通过）。 */
    public List<String> selfCheck() {
        List<String> problems = new ArrayList<>();
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (ToolContract t : tools.values()) {
            if (t.name() == null || t.name().isBlank()) {
                problems.add("存在空工具名");
            }
            if (t.family() == null) {
                problems.add(t.name() + " 缺少家族声明");
            }
            if (t.writePolicy() == null) {
                problems.add(t.name() + " 缺少写策略声明");
            }
            if (t.handler() == null) {
                problems.add(t.name() + " 缺少处理实现");
            }
            // Task 28：schema 可编译（required ⊆ properties、类型已知、pattern 合法）。
            if (t.inputSchema() != null) {
                t.inputSchema().check().forEach(p -> problems.add(t.name() + " 入参 schema：" + p));
            }
            if (t.returnShape() != null) {
                t.returnShape().check().forEach(p -> problems.add(t.name() + " 返回结构：" + p));
            }
            seen.merge(t.name(), 1, Integer::sum);
        }
        seen.forEach((name, count) -> {
            if (count > 1) {
                problems.add("工具名重复：" + name);
            }
        });
        return problems;
    }

    private void selfCheckOne(ToolContract t) {
        List<String> problems = new ArrayList<>();
        if (t.name() == null || t.name().isBlank()) {
            problems.add("工具名为空");
        }
        if (t.family() == null) {
            problems.add(t.name() + " 家族为空");
        }
        if (t.writePolicy() == null) {
            problems.add(t.name() + " 写策略为空");
        }
        if (t.handler() == null) {
            problems.add(t.name() + " 处理实现为空");
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("工具注册自检失败：" + String.join("；", problems));
        }
    }

    /**
     * 按模式派发：白名单外 → 可读拒绝；未知工具 → 可读拒绝；
     * 入参不合契约 → 可读拒绝（Task 28：模型不得自造字段）；
     * 返回不合契约 → 契约违例走降级（不当结论）；实现抛错 → 可恢复失败。
     */
    public ToolResult dispatch(String name, Map<String, Object> args, ModeProfile profile) {
        ToolContract contract = tools.get(name);
        if (contract == null) {
            return ToolResult.rejected("未知工具：" + name + "，请核对工具目录注册表");
        }
        if (!profile.allows(contract.family())) {
            return ToolResult.rejected(profile.rejectionReason(name, contract.family()));
        }
        // 入参校验（Task 28）：类型 / 必填 / 枚举 / 长度 / 件号与资产号格式。
        String argProblem = ToolSchema.validate(contract.inputSchema(), args);
        if (argProblem != null) {
            return ToolResult.rejected("工具 " + name + " 入参校验未过：" + argProblem);
        }
        try {
            ToolResult result = contract.handler().execute(args == null ? Map.of() : args);
            if (result == null) {
                return ToolResult.failed("工具 " + name + " 返回了空结果");
            }
            // 返回结构校验（Task 28）：不合契约 → 记违例走降级，不把畸形数据当结论。
            if (result.ok()) {
                String returnProblem =
                        ToolSchema.validateReturn(contract.returnShape(), result.output());
                if (returnProblem != null) {
                    return ToolResult.contractViolation("工具 " + name + " 契约违例：" + returnProblem);
                }
            }
            return result;
        } catch (io.hospital.eqparts.adapters.HttpProblem problem) {
            // 统一错误形状原样带出：失败分级器按 slug 分级（Task 26）。
            return ToolResult.failed(problem);
        } catch (RuntimeException e) {
            // 一次可恢复失败：记原因，不吞栈，由 AgentLoop 标「未取到」。
            String detail = e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage());
            return ToolResult.failed("工具 " + name + " 失败 · " + detail);
        }
    }
}