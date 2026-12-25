package io.hospital.eqparts.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.domain.SourceRef;
import io.hospital.eqparts.gateway.ModelCallAudit;
import io.hospital.eqparts.gateway.ModelGateway;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 语义桥接（Task 10，spec.md §8：模型相对规则/检索/传统 ML 的必要增益）。
 *
 * <p>模型只出**候选**：报错码 ↔ 部件 ↔ 可换 SKU 的跨文档语义归并。
 * 两条通道（$MODEL_TOOL_MODE）：
 * <ol>
 *   <li>tools 通道：函数调用 {@code suggest_alternatives}，args =
 *       {candidates:[{sku, confidence, reason, evidenceRefs[]}]}；</li>
 *   <li>json 通道：结构化 JSON 输出 + 本地 schema 校验。</li>
 * </ol>
 *
 * <p>引用回核：模型给的每条 evidenceRef 必须回指到检索域的具体段落
 * （{@link EvidenceProjector}），回指不上 → 丢弃并标「出处不可核」；
 * 确定性结论的引用由代码生成，不受模型影响。
 *
 * <p>降级：模型不可达 / 重试耗尽 / schema 不符 → **确定性通道**
 * （检索域命中 + SKU 抽取 + 库存与保修字段），语义归并字段标
 * {@code unavailable}，窗口顶部明示「语义归因不可用，仅列候选 SKU，请人工选型」。
 */
public final class SemanticBridge {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern SKU_PATTERN = Pattern.compile("\\b\\d{5,8}\\b");

    /** 模型通道语义状态。 */
    public static final String SEMANTIC_MODEL = "model";
    public static final String SEMANTIC_UNAVAILABLE = "unavailable";

    public static final String DEGRADED_BANNER =
            "语义归因不可用，仅列候选 SKU，请人工选型";

    public record ModelCandidate(
            String sku,
            double confidence,
            String reason,
            List<SourceRef> evidenceRefs,
            String semanticState) {
    }

    public record BridgeResult(
            List<ModelCandidate> candidates,
            boolean degraded,
            String banner,
            List<SourceRef> unverifiableRefs,
            ModelGateway.ModelCallResult callResult) {
    }

    private final ModelGateway gateway;
    private final ModelCallAudit audit;

    public SemanticBridge(ModelGateway gateway, ModelCallAudit audit) {
        this.gateway = gateway;
        this.audit = audit;
    }

    /**
     * 就一个备件问题给出候选。question 是工程师的原话（如「泵管备件现在什么情况」），
     * index 是检索域，threadId 进审计。
     */
    public BridgeResult askCandidates(String threadId, String question, KnowledgeIndex index) {
        // 1) 确定性检索先跑（无论模型通不通都要有底）。
        List<KnowledgeIndex.SearchHit> hits = index.search(question, 8);

        // 2) 模型通道（Task 32：auto 模式首次调用做能力探测并落盘；
        //    探测表明 tools 不支持 → 切 json 备选通道）。
        List<ModelGateway.ChatMessage> messages = List.of(
                ModelGateway.ChatMessage.system(SYSTEM_PROMPT),
                ModelGateway.ChatMessage.user(question));
        List<ModelGateway.ToolSpec> tools = List.of(new ModelGateway.ToolSpec(
                "suggest_alternatives",
                "给出可换候选件号与依据；每条依据必须回指检索域段落",
                ARGUMENTS_SCHEMA));
        if ("auto".equals(gateway.config().toolMode())) {
            ModelGateway.CapabilityProbe probe = gateway.probeCapability();
            if (!probe.toolsSupported()) {
                tools = List.of(); // json 通道
            }
        }
        ModelGateway.ModelCallResult result = gateway.chat(messages,
                tools,
                JSON_SCHEMA_HINT,
                SemanticBridge::validateCandidatesSchema);
        audit.record(result, gateway.config(), threadId);

        if (result.degraded() || !result.ok()) {
            return deterministic(threadId, question, hits, result);
        }

        // 3) 解析模型候选（tools 通道取 arguments，json 通道取 content）。
        String payload = null;
        if (!result.toolCalls().isEmpty()) {
            payload = result.toolCalls().get(0).argumentsJson();
        } else if (result.content() != null) {
            payload = result.content();
        }
        List<ModelCandidate> parsed = parseCandidates(payload, index);
        if (parsed == null) {
            // schema 不符：网关已重试过一次仍失败 → 降级。
            return deterministic(threadId, question, hits, result);
        }
        return new BridgeResult(parsed, false, "", List.of(), result);
    }

    private static final String SYSTEM_PROMPT = """
            你是医学装备科备件调拨系统的语义协办。只输出候选件号与依据，不输出诊断或治疗建议。
            每条依据（evidenceRef）必须能在给定检索域段落里回指到具体行；回指不上的依据不要写。
            """;

    private static final String ARGUMENTS_SCHEMA = """
            {"type":"object","properties":{"candidates":{"type":"array","items":{"type":"object","properties":{"sku":{"type":"string"},"confidence":{"type":"number"},"reason":{"type":"string"},"evidenceRefs":{"type":"array","items":{"type":"object","properties":{"sourceFile":{"type":"string"},"row":{"type":"integer"},"field":{"type":"string"},"rawValue":{"type":"string"}}}},"required":["sku","reason"]}}},"required":["candidates"]}
            """;

    private static final String JSON_SCHEMA_HINT = """
            只输出 JSON：{"candidates":[{"sku":"件号","confidence":0.0-1.0,"reason":"依据",
            "evidenceRefs":[{"sourceFile":"文件","row":行号,"field":"字段","rawValue":"原值"}]}]}
            """;

    /**
     * schema 校验（网关重试的判据）：candidates 必须是非空数组，
     * 每项必有 sku 与 reason；不过 → 网关重试一次 → 仍不过降级。
     */
    static boolean validateCandidatesSchema(String payload) {
        if (payload == null || payload.isBlank()) {
            return false;
        }
        try {
            JsonNode root = MAPPER.readTree(payload);
            JsonNode candidates = root.get("candidates");
            if (candidates == null || !candidates.isArray() || candidates.isEmpty()) {
                return false;
            }
            for (JsonNode c : candidates) {
                if (!c.hasNonNull("sku") || !c.hasNonNull("reason")) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 解析 + schema 校验 + 引用回核；结构不符返回 null。 */
    private List<ModelCandidate> parseCandidates(String payload, KnowledgeIndex index) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            JsonNode root = MAPPER.readTree(payload);
            JsonNode candidates = root.get("candidates");
            if (candidates == null || !candidates.isArray() || candidates.isEmpty()) {
                return null;
            }
            List<ModelCandidate> result = new ArrayList<>();
            for (JsonNode c : candidates) {
                if (!c.hasNonNull("sku") || !c.hasNonNull("reason")) {
                    return null; // 必填字段缺失 = schema 不符
                }
                double confidence = c.hasNonNull("confidence") ? c.get("confidence").asDouble() : 0.5;
                List<SourceRef> refs = new ArrayList<>();
                JsonNode refArray = c.get("evidenceRefs");
                if (refArray != null && refArray.isArray()) {
                    for (JsonNode r : refArray) {
                        if (!r.hasNonNull("sourceFile")) {
                            continue;
                        }
                        refs.add(new SourceRef(
                                r.get("sourceFile").asText(),
                                r.hasNonNull("sheet") ? r.get("sheet").asText() : null,
                                r.hasNonNull("row") ? r.get("row").asInt() : 0,
                                r.hasNonNull("field") ? r.get("field").asText() : "",
                                r.hasNonNull("rawValue") ? r.get("rawValue").asText() : ""));
                    }
                }
                // 引用回核：回指不上的丢弃（确定性侧的引用不受影响）。
                EvidenceProjector.ProjectionResult projected =
                        EvidenceProjector.project(refs, index);
                result.add(new ModelCandidate(
                        c.get("sku").asText(), confidence, c.get("reason").asText(),
                        projected.verified(), SEMANTIC_MODEL));
            }
            return result;
        } catch (Exception e) {
            return null;
        }
    }

    /** 确定性降级通道：检索命中段落里抽 SKU，语义字段标 unavailable。 */
    private BridgeResult deterministic(String threadId, String question,
                                       List<KnowledgeIndex.SearchHit> hits,
                                       ModelGateway.ModelCallResult callResult) {
        List<ModelCandidate> candidates = new ArrayList<>();
        List<SourceRef> refs = new ArrayList<>();
        for (KnowledgeIndex.SearchHit hit : hits) {
            DocumentSegment seg = hit.segment();
            Matcher m = SKU_PATTERN.matcher(seg.text());
            while (m.find()) {
                String sku = m.group();
                boolean exists = candidates.stream().anyMatch(c -> c.sku().equals(sku));
                if (exists) {
                    continue;
                }
                SourceRef ref = new SourceRef(seg.sourceFile(), seg.locator(),
                        seg.lineStart(), "原文片段",
                        seg.text().length() > 60 ? seg.text().substring(0, 60) : seg.text());
                candidates.add(new ModelCandidate(sku, 0.3,
                        "确定性通道：检索域命中段落抽取（语义归因不可用）",
                        List.of(ref), SEMANTIC_UNAVAILABLE));
                refs.add(ref);
            }
        }
        // Task 33：降级影响的结论条数计入审计（与 degradedCount 对照）。
        audit.recordDegradedImpact(candidates.size());
        return new BridgeResult(candidates, true, DEGRADED_BANNER, List.of(), callResult);
    }
}