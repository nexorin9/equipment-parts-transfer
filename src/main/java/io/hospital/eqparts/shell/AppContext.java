package io.hospital.eqparts.shell;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hospital.eqparts.adapters.DbViewAdapter;
import io.hospital.eqparts.adapters.FileDeliveryAdapter;
import io.hospital.eqparts.adapters.HttpInterfaceAdapter;
import io.hospital.eqparts.adapters.HttpProblem;
import io.hospital.eqparts.adapters.ProblemSlugs;
import io.hospital.eqparts.agent.AgentTools;
import io.hospital.eqparts.agent.ToolCatalog;
import io.hospital.eqparts.agent.ToolResult;
import io.hospital.eqparts.audit.IdempotencyStore;
import io.hospital.eqparts.audit.LocalStore;
import io.hospital.eqparts.audit.SqliteThreadRepository;
import io.hospital.eqparts.binding.SubmitGateEvaluator.ItemConfirmation;
import io.hospital.eqparts.domain.DispatchDraft;
import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.Verdict;
import io.hospital.eqparts.knowledge.KnowledgeIndex;
import io.hospital.eqparts.writeback.DispatchRequest;
import io.hospital.eqparts.writeback.DispatchRequestClient;
import io.hospital.eqparts.writeback.PendingNotifier;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 应用上下文（Task 12）：单进程里把存储、判定内核、工具目录、写回客户端、
 * 轮询器与检索域索引装配到一起。HTTP 服务 / 托盘 / CLI 都只认这个上下文。
 *
 * <p>取数形态选择（spec.md §9：三形态并存，以院内实际可得的那一种为准）：
 * <ol>
 *   <li>$EQUIPMENT_API_BASE_URL + $PARTS_API_BASE_URL 配齐 → 正式接口形态；</li>
 *   <li>否则 $EQUIPMENT_DB_URL + $PARTS_DB_URL 配齐 → 只读库视图形态；</li>
 *   <li>否则 → 文件投递形态（inbox/wo/ 最新一份导出）。</li>
 * </ol>
 * 写回工具一律接真实 {@link DispatchRequestClient}（$ITSM_* 凭据）；
 * 测试可注入工具目录替身（脱敏替身只在测试层）。
 */
public final class AppContext implements AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public final LocalStore store;
    public final SqliteThreadRepository repo;
    public final IdempotencyStore idempotency;
    public final KnowledgeIndex index = new KnowledgeIndex();
    public final ToolCatalog catalog;
    public final DispatchRequestClient writeback;
    public final WorkOrderPoller poller;
    public final Path inboxDir;
    /** 外发调用计数（闸门未过恒 0，可断言）。production 装配时由写回桥注入同一实例。 */
    public AtomicInteger externalCalls = new AtomicInteger();

    /** 每线程的逐条确认记录（谁 / 何时 / 勾了哪条 / 保外成本确认）。 */
    public final Map<String, Map<String, ItemConfirmation>> confirmations = new ConcurrentHashMap<>();
    /** 正在跑一轮的线程（工作台加载态：真实请求在途）。 */
    public final Set<String> busyThreads = ConcurrentHashMap.newKeySet();
    /** 最近线程序（窗口默认展示最近一个）。 */
    public final List<String> recentThreadOrder = new ArrayList<>();

    private final String dataSourceMode;

    public AppContext(LocalStore store, ToolCatalog catalog,
                      DispatchRequestClient writeback, WorkOrderPoller poller,
                      Path inboxDir, String dataSourceMode) {
        this.store = store;
        this.repo = new SqliteThreadRepository(store);
        this.idempotency = new IdempotencyStore(store);
        this.catalog = catalog;
        this.writeback = writeback;
        this.poller = poller;
        this.inboxDir = inboxDir;
        this.dataSourceMode = dataSourceMode;
    }

    /** 生产装配：按环境变量选形态；写回客户端与轮询器读 $ITSM_*。
     *  env 为 ConfigLoader 合并后的有效配置（properties 缺省 + 环境变量覆盖）。 */
    public static AppContext production(Path dataDir, Path inboxDir, Map<String, String> env)
            throws Exception {
        Files.createDirectories(dataDir);
        LocalStore store = LocalStore.open(dataDir.resolve("eqparts.sqlite"));
        SqliteThreadRepository repo = new SqliteThreadRepository(store);
        IdempotencyStore idempotency = new IdempotencyStore(store);

        String eqBase = env.getOrDefault("EQUIPMENT_API_BASE_URL", "");
        String partsBase = env.getOrDefault("PARTS_API_BASE_URL", "");
        String eqDb = env.getOrDefault("EQUIPMENT_DB_URL", "");
        String partsDb = env.getOrDefault("PARTS_DB_URL", "");

        DispatchRequestClient writeback = new DispatchRequestClient(
                DispatchRequestClient.ClientConfig.fromEnvironment(env),
                idempotency,
                PendingNotifier.NOOP,
                (type, payload) -> repo.appendEvent("SYSTEM", type, payload),
                java.net.http.HttpClient.newHttpClient());

        // 写回工具桥：从草稿 JSON 还原调拨单 → 真实客户端递交 → 外发计数。
        AtomicInteger extCalls = new AtomicInteger();
        Function<Map<String, Object>, ToolResult> submitBridge = args -> {
            String draftJson = (String) args.get("draftJson");
            String threadId = (String) args.get("threadId");
            String operator = (String) args.getOrDefault("operator", "窗口用户");
            DispatchDraft draft;
            try {
                draft = MAPPER.readValue(draftJson, DispatchDraft.class);
            } catch (Exception e) {
                return ToolResult.failed("草稿反序列化失败：" + e.getMessage());
            }
            List<DispatchRequest.Item> items = draft.conclusions().stream()
                    .filter(c -> c.verdict() == Verdict.ACCEPT)
                    .map(c -> new DispatchRequest.Item(c.sku(), c.demandQty(),
                            c.location(), c.warrantyState(), c.evidenceRefs()))
                    .toList();
            if (items.isEmpty()) {
                return ToolResult.failed("没有已确认的条目，递交单为空");
            }
            DispatchRequestClient.SubmitResult r = writeback.submit(
                    new DispatchRequest(draft.woNo(), draft.assetNo(), items, "窗口递交"),
                    "DRAFT-" + draft.draftNo() + "-v1", operator);
            extCalls.incrementAndGet();
            if (r.ok()) {
                return ToolResult.ok(Map.of(
                        "receiptNo", r.receiptNo(),
                        "acceptedAt", r.acceptedAt() == null ? "" : r.acceptedAt(),
                        "state", r.state()));
            }
            return ToolResult.failed(r.failureDetail() == null ? "写回失败" : r.failureDetail());
        };

        ToolCatalog catalog;
        String mode;
        if (!eqBase.isBlank() && !partsBase.isBlank()) {
            mode = "http";
            catalog = httpCatalog(new HttpInterfaceAdapter(
                    HttpInterfaceAdapter.HttpConfig.fromEnvironment(env)), submitBridge);
        } else if (!eqDb.isBlank() && !partsDb.isBlank()) {
            mode = "db";
            catalog = dbCatalog(new DbViewAdapter(DbViewAdapter.DbConfig.fromEnvironment(env)),
                    submitBridge);
        } else {
            mode = "file";
            catalog = fileCatalog(new FileDeliveryAdapter(), inboxDir, submitBridge);
        }

        WorkOrderPoller poller = new WorkOrderPoller(
                env.getOrDefault("ITSM_API_BASE_URL", ""),
                env.getOrDefault("ITSM_API_TOKEN", ""));
        AppContext ctx = new AppContext(store, catalog, writeback, poller, inboxDir, mode);
        ctx.externalCalls = extCalls;
        return ctx;
    }

    private static ToolCatalog httpCatalog(HttpInterfaceAdapter http,
                                           Function<Map<String, Object>, ToolResult> submitBridge) {
        return AgentTools.standard(
                args -> ToolResult.ok(http.readAsset((String) args.get("assetNo"))),
                args -> ToolResult.ok(http.readParts((String) args.get("sku"),
                        (String) args.getOrDefault("warehouse", ""))),
                args -> ToolResult.ok(Map.of("clauses", "保修条款以资产档案与合同为准")),
                args -> ToolResult.ok(List.of()),
                submitBridge,
                args -> ToolResult.ok(Map.of("saved", true)));
    }

    private static ToolCatalog dbCatalog(DbViewAdapter db,
                                         Function<Map<String, Object>, ToolResult> submitBridge) {
        return AgentTools.standard(
                args -> ToolResult.ok(db.readAssetRow((String) args.get("assetNo"))),
                args -> ToolResult.ok(db.readPartsRow((String) args.get("sku"),
                        (String) args.getOrDefault("warehouse", ""))),
                args -> ToolResult.ok(Map.of("clauses", "保修条款以资产档案与合同为准")),
                args -> ToolResult.ok(List.of()),
                submitBridge,
                args -> ToolResult.ok(Map.of("saved", true)));
    }

    /** 文件形态：inbox/wo/ 最新一份导出当取数面；资产/库存行都从导出里找。 */
    private static ToolCatalog fileCatalog(FileDeliveryAdapter fileAdapter, Path inboxDir,
                                           Function<Map<String, Object>, ToolResult> submitBridge) {
        return AgentTools.standard(
                args -> {
                    List<PartsSnapshot> rows = readLatest(fileAdapter, inboxDir);
                    String assetNo = (String) args.get("assetNo");
                    // 资产字段是机器级的：导出里保修/合同列未必每行都填，
                    // 跨同一资产的所有行取「首个非空值」合并，避免选中缺保修的行就误判。
                    Map<String, Object> row = new LinkedHashMap<>();
                    boolean found = false;
                    for (PartsSnapshot r : rows) {
                        if (assetNo == null || !assetNo.equals(r.assetNo())) {
                            continue;
                        }
                        found = true;
                        putIfAbsent(row, "assetNo", r.assetNo());
                        putIfAbsent(row, "model", r.model());
                        putIfAbsent(row, "suffix", r.suffix());
                        putIfAbsent(row, "serialNo", r.serialNo());
                        putIfAbsent(row, "warrantyFrom", r.warrantyFrom());
                        putIfAbsent(row, "warrantyTo", r.warrantyTo());
                        putIfAbsent(row, "vendor", r.vendor());
                        putIfAbsent(row, "contractNo", r.contractNo());
                        putIfAbsent(row, "location", r.location());
                    }
                    if (!found) {
                        throw HttpProblem.of(ProblemSlugs.SOURCE_NOT_FOUND,
                                "导出里没有这个资产", "assetNo=" + assetNo,
                                "请让库管确认导出覆盖本工单设备");
                    }
                    return ToolResult.ok(row);
                },
                args -> {
                    List<PartsSnapshot> rows = readLatest(fileAdapter, inboxDir);
                    String sku = (String) args.get("sku");
                    for (PartsSnapshot r : rows) {
                        if (sku != null && sku.trim().equals(String.valueOf(r.sku()).trim())) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            row.put("sku", r.sku());
                            row.put("onHand", r.onHand());
                            row.put("reserved", r.reserved());
                            row.put("inTransitEta", r.inTransitEta());
                            row.put("location", r.location());
                            return ToolResult.ok(row);
                        }
                    }
                    throw HttpProblem.of(ProblemSlugs.SOURCE_NOT_FOUND,
                            "导出里没有这个件号", "sku=" + sku,
                            "请让库管确认导出覆盖范围");
                },
                args -> ToolResult.ok(Map.of("clauses", "保修条款以导出表保修列为准")),
                args -> ToolResult.ok(List.of()),
                submitBridge,
                args -> ToolResult.ok(Map.of("saved", true)));
    }

    private static void putIfAbsent(Map<String, Object> row, String field, Object value) {
        if (!row.containsKey(field) && value != null && !String.valueOf(value).isBlank()) {
            row.put(field, value);
        }
    }

    private static List<PartsSnapshot> readLatest(FileDeliveryAdapter adapter, Path inboxDir) {
        if (inboxDir == null || !Files.isDirectory(inboxDir)) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_NOT_FOUND,
                    "投递目录不存在", String.valueOf(inboxDir),
                    "请库管把备件导出投递到 inbox/wo/ 目录");
        }
        Path latest;
        try (var stream = Files.list(inboxDir)) {
            latest = stream.filter(p -> {
                String n = p.getFileName().toString().toLowerCase();
                return n.endsWith(".xlsx") || n.endsWith(".xls") || n.endsWith(".csv");
            }).max(Comparator.comparingLong(p -> p.toFile().lastModified()))
                    .orElse(null);
        } catch (Exception e) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_CORRUPT,
                    "投递目录读不了", e.getMessage(), "请检查 inbox/wo/ 目录权限");
        }
        if (latest == null) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_EMPTY,
                    "投递目录里还没有导出文件", String.valueOf(inboxDir),
                    "请库管投递一份备件库存导出（xlsx / csv）");
        }
        return adapter.read(latest);
    }

    public String dataSourceMode() {
        return dataSourceMode;
    }

    /** 某线程的当前确认记录。 */
    public List<ItemConfirmation> confirmationsOf(String threadId) {
        Map<String, ItemConfirmation> bySku = confirmations.get(threadId);
        return bySku == null ? List.of() : new ArrayList<>(bySku.values());
    }

    public void recordConfirmation(String threadId, ItemConfirmation confirmation) {
        confirmations.computeIfAbsent(threadId, k -> new ConcurrentHashMap<>())
                .put(confirmation.sku(), confirmation);
    }

    public synchronized void noteThread(String threadId) {
        recentThreadOrder.remove(threadId);
        recentThreadOrder.add(threadId);
        if (recentThreadOrder.size() > 20) {
            recentThreadOrder.remove(0);
        }
    }

    @Override
    public void close() throws Exception {
        // 收尾顺序：先停轮询（等在途归零），再关存储。
        poller.stop();
        store.close();
    }
}