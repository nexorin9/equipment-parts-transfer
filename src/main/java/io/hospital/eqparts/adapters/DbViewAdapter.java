package io.hospital.eqparts.adapters;

import io.hospital.eqparts.domain.PartsSnapshot;
import io.hospital.eqparts.domain.SourceRef;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 只读库视图形态的取数适配器（spec.md §2：资产台账视图 + 库存占用视图，
 * 凭据 {@code $EQUIPMENT_DB_*} / {@code $PARTS_DB_*} 只读账号）。
 *
 * <p>视图名与列名都不统一（HIS / ERP 常在不同实例甚至不同 schema）：
 * 视图名可配（{@code $EQUIPMENT_VIEW} / {@code $PARTS_VIEW}），
 * 列名到内部字段走别名映射表（大小写不敏感）；必填字段映射未命中 →
 * 报「字段已改名 / 缺列」并列出缺哪个字段与视图现有列，绝不静默丢字段。
 *
 * <p>只读保证：所有语句都是 {@code SELECT}（含探列名的 {@code WHERE 1=0}），
 * 连接标记只读，不开写事务、绝不调 executeUpdate。
 *
 * <p>失败路径（统一 slug，见 {@link ProblemSlugs}）：视图不存在 → source.not-found；
 * 缺列 → source.missing-column；只读账号无权限 → source.unauthorized；
 * 连不上实例 → source.unavailable；查询超时 → source.timeout；其他 → db.query-failed。
 * 连接串中的口令由环境变量注入，绝不写进代码或日志（toString 掩码）。
 */
public final class DbViewAdapter {

    /** 生产用 DriverManager；测试可注入替身验证权限/超时/连接失败的映射（替身只在测试层）。 */
    public interface ConnectionOpener {
        Connection open(String url, String user, String password) throws SQLException;
    }

    public static final ConnectionOpener DRIVER_MANAGER =
            (url, user, password) -> DriverManager.getConnection(url, user, password);

    /**
     * 配置（toString 掩码口令：任何日志路径都不许出现明文）。
     * Task 36：连接超时与查询超时**分别设置**（$DB_CONNECT_TIMEOUT_MS /
     * $DB_QUERY_TIMEOUT_MS）——连接挂起与慢查询是两种故障，处置文案不同。
     */
    public record DbConfig(
            String equipmentUrl,
            String equipmentUser,
            String equipmentPassword,
            String partsUrl,
            String partsUser,
            String partsPassword,
            String equipmentView,
            String partsView,
            int queryTimeoutMs,
            int connectTimeoutMs) {

        /** 旧式 9 参配置（连接超时取默认 3000ms）。 */
        public DbConfig(String equipmentUrl, String equipmentUser, String equipmentPassword,
                        String partsUrl, String partsUser, String partsPassword,
                        String equipmentView, String partsView, int queryTimeoutMs) {
            this(equipmentUrl, equipmentUser, equipmentPassword, partsUrl, partsUser,
                    partsPassword, equipmentView, partsView, queryTimeoutMs, 3000);
        }

        public static DbConfig fromEnvironment() {
            return fromEnvironment(System.getenv());
        }

        public static DbConfig fromEnvironment(Map<String, String> env) {
            return new DbConfig(
                    env.getOrDefault("EQUIPMENT_DB_URL", ""),
                    env.getOrDefault("EQUIPMENT_DB_USER", ""),
                    env.getOrDefault("EQUIPMENT_DB_PASSWORD", ""),
                    env.getOrDefault("PARTS_DB_URL", ""),
                    env.getOrDefault("PARTS_DB_USER", ""),
                    env.getOrDefault("PARTS_DB_PASSWORD", ""),
                    env.getOrDefault("EQUIPMENT_VIEW", "EQUIPMENT_LEDGER"),
                    env.getOrDefault("PARTS_VIEW", "STOCK_OCCUPANCY"),
                    parseIntOr(env.get("DB_QUERY_TIMEOUT_MS"), 5000),
                    parseIntOr(env.get("DB_CONNECT_TIMEOUT_MS"), 3000));
        }

        /**
         * 生产接线用：DriverManager 连接属性（loginTimeout = 连接超时秒数）。
         * 查询超时走 PreparedStatement.setQueryTimeout（readView 已设）。
         */
        public java.util.Properties connectionProperties() {
            java.util.Properties props = new java.util.Properties();
            props.setProperty("loginTimeout",
                    String.valueOf(Math.max(1, connectTimeoutMs / 1000)));
            return props;
        }

        @Override
        public String toString() {
            return "DbConfig[equipmentUrl=" + equipmentUrl
                    + ", equipmentUser=" + equipmentUser
                    + ", equipmentPassword=(已掩码)"
                    + ", partsUrl=" + partsUrl
                    + ", partsUser=" + partsUser
                    + ", partsPassword=(已掩码)"
                    + ", equipmentView=" + equipmentView
                    + ", partsView=" + partsView
                    + ", queryTimeoutMs=" + queryTimeoutMs
                    + ", connectTimeoutMs=" + connectTimeoutMs + "]";
        }
    }

    /** 内部字段 → 可接受的数据库列名（大写，比对时大小写不敏感）。 */
    static final Map<String, List<String>> COLUMN_ALIASES = columnAliases();

    private static Map<String, List<String>> columnAliases() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("woNo", List.of("WO_NO", "WONUM", "WORK_ORDER_NO", "WORKORDER_NO"));
        m.put("assetNo", List.of("ASSET_NO", "ASSETNO", "EQ_NO", "EQUIPMENT_NO"));
        m.put("model", List.of("MODEL", "MODEL_NO", "DEVICE_MODEL", "EQUIP_MODEL"));
        m.put("suffix", List.of("SUFFIX", "SUFFIX_VER", "MODEL_SUFFIX"));
        m.put("serialNo", List.of("SERIAL_NO", "SERIALNO", "SN"));
        m.put("sku", List.of("SKU", "PART_NO", "PARTS_NO", "MATERIAL_NO"));
        m.put("onHand", List.of("ON_HAND", "ONHAND", "QTY_ON_HAND", "STOCK_QTY", "QTY"));
        m.put("reserved", List.of("RESERVED", "RESERVED_QTY", "OCCUPIED_QTY", "ALLOCATED_QTY"));
        m.put("inTransitEta", List.of("IN_TRANSIT_ETA", "ETA", "TRANSIT_ETA", "IN_TRANSIT"));
        m.put("location", List.of("LOCATION", "LOCATION_NAME", "WAREHOUSE_LOC", "BIN"));
        m.put("warehouseId", List.of("WAREHOUSE_ID", "WAREHOUSE", "WH_ID"));
        m.put("warrantyFrom", List.of("WARRANTY_FROM", "WARRANTY_START", "WARRANTY_DATE_FROM"));
        m.put("warrantyTo", List.of("WARRANTY_TO", "WARRANTY_END", "WARRANTY_DATE_TO"));
        m.put("vendor", List.of("VENDOR", "VENDOR_NAME", "SUPPLIER"));
        m.put("contractNo", List.of("CONTRACT_NO", "CONTRACTNO", "CONTRACT"));
        return m;
    }

    /** 资产视图必填列（内部字段名）；库存视图必填列。 */
    static final List<String> EQUIPMENT_REQUIRED = List.of("assetNo", "model", "suffix", "serialNo");
    static final List<String> PARTS_REQUIRED = List.of("sku");

    private final DbConfig config;
    private final ConnectionOpener opener;
    /**
     * 列改名映射表（Task 36，配置化）：数据库实际列名 → 内部字段名。
     * 例：{"EQUIP_CODE": "assetNo", "STOCK_QTY": "onHand"}。
     * 与内置 COLUMN_ALIASES 合并解析；映射未命中 → 报「字段已改名」并列出
     * 新旧列名，绝不静默丢字段。
     */
    private final Map<String, String> columnRenames;

    public DbViewAdapter(DbConfig config) {
        this(config, DRIVER_MANAGER, null);
    }

    /** 测试可注入 ConnectionOpener 替身（验证权限/超时/连接失败映射）；生产走 DriverManager。 */
    public DbViewAdapter(DbConfig config, ConnectionOpener opener) {
        this(config, opener, null);
    }

    /**
     * @param columnRenames 列改名映射（实际列名 → 内部字段名）；null = 仅内置别名
     */
    public DbViewAdapter(DbConfig config, Map<String, String> columnRenames) {
        this(config, DRIVER_MANAGER, columnRenames);
    }

    public DbViewAdapter(DbConfig config, ConnectionOpener opener, Map<String, String> columnRenames) {
        this.config = config;
        this.opener = opener;
        this.columnRenames = columnRenames == null ? Map.of() : Map.copyOf(columnRenames);
    }

    /** 拉一个 (woNo, assetNo, sku, warehouse) 的完整快照：资产视图 + 库存视图合并。 */
    public PartsSnapshot fetchSnapshot(String woNo, String assetNo, String sku, String warehouse) {
        requireConfigured();
        Map<String, Object> equipment = readAssetRow(assetNo);
        String wh = warehouse == null || warehouse.isBlank() ? null : warehouse;
        Map<String, Object> parts = readPartsRow(sku, wh);

        String location = parts.get("location") != null ? String.valueOf(parts.get("location"))
                : equipment.get("location") == null ? null : String.valueOf(equipment.get("location"));
        SourceRef anchor = new SourceRef("JDBC " + config.equipmentView(), config.partsView(),
                0, "备件料号", sku);
        return new PartsSnapshot(
                woNo,
                str(equipment.get("assetNo")),
                str(equipment.get("model")),
                str(equipment.get("suffix")),
                str(equipment.get("serialNo")),
                str(parts.get("sku")),
                integer(parts.get("onHand")),
                integer(parts.get("reserved")),
                str(parts.get("inTransitEta")),
                location == null || location.isEmpty() ? null : location,
                str(equipment.get("warrantyFrom")),
                str(equipment.get("warrantyTo")),
                str(equipment.get("vendor")),
                str(equipment.get("contractNo")),
                anchor);
    }

    private void requireConfigured() {
        if (blank(config.equipmentUrl()) || blank(config.partsUrl())) {
            throw HttpProblem.of(ProblemSlugs.SOURCE_NOT_FOUND, "数据库地址未配置",
                    "EQUIPMENT_DB_URL / PARTS_DB_URL 至少一个为空",
                    "请信息科在环境变量或启动器配置里补齐只读库地址");
        }
    }

    /** 工具粒度：只读资产台账视图（read_asset 工具用）。 */
    public Map<String, Object> readAssetRow(String assetNo) {
        requireConfigured();
        return readView(config.equipmentUrl(), config.equipmentUser(), config.equipmentPassword(),
                config.equipmentView(), EQUIPMENT_REQUIRED, "assetNo", assetNo, null, null);
    }

    /** 工具粒度：只读库存占用视图（read_parts 工具用）；warehouse 为 null 不过滤。 */
    public Map<String, Object> readPartsRow(String sku, String warehouse) {
        requireConfigured();
        return readView(config.partsUrl(), config.partsUser(), config.partsPassword(),
                config.partsView(), PARTS_REQUIRED, "sku", sku,
                warehouse == null ? null : "warehouseId", warehouse);
    }

    /**
     * 读一个视图：单连接内先 {@code WHERE 1=0} 探列名（视图不存在 → source.not-found），
     * 别名映射命中内部字段；必填字段未命中 → source.missing-column；再按定位列取数。
     * 所有语句都是 SELECT。
     *
     * @param locateField     定位用的内部字段（assetNo / sku）
     * @param filterField     可选附加过滤的内部字段（warehouseId），null 表示不过滤
     * @param filterValue     附加过滤的值
     */
    private Map<String, Object> readView(String url, String user, String password, String view,
                                         List<String> requiredFields,
                                         String locateField, String locateValue,
                                         String filterField, String filterValue) {
        try (Connection conn = opener.open(url, user, password)) {
            markReadOnly(conn);

            // 1) 探列名：SELECT * FROM view WHERE 1=0
            Map<String, String> columnByField = new LinkedHashMap<>();
            List<String> actualColumns = new ArrayList<>();
            try (PreparedStatement probe = conn.prepareStatement(probeSql(view))) {
                probe.setQueryTimeout(config.queryTimeoutMs());
                try (ResultSet rs = probe.executeQuery()) {
                    ResultSetMetaData md = rs.getMetaData();
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                        actualColumns.add(md.getColumnLabel(i).toUpperCase(Locale.ROOT));
                    }
                }
            }
            for (Map.Entry<String, List<String>> e : COLUMN_ALIASES.entrySet()) {
                for (String alias : e.getValue()) {
                    if (actualColumns.contains(alias)) {
                        columnByField.put(e.getKey(), alias);
                        break;
                    }
                }
            }
            // 列改名映射命中（Task 36）：实际列名 → 内部字段名。
            for (Map.Entry<String, String> e : columnRenames.entrySet()) {
                String actual = e.getKey().toUpperCase(Locale.ROOT);
                if (actualColumns.contains(actual)) {
                    columnByField.putIfAbsent(e.getValue(), actual);
                }
            }

            List<String> missing = requiredFields.stream()
                    .filter(f -> !columnByField.containsKey(f)).toList();
            if (!missing.isEmpty()) {
                throw HttpProblem.of(ProblemSlugs.SOURCE_MISSING_COLUMN,
                        "视图 " + view + " 缺列（字段已改名？）",
                        "缺少：" + String.join("、", missing)
                                + "；视图现有列：" + String.join("、", actualColumns),
                        "请对照映射表确认新旧列名，或让信息科核对视图版本");
            }

            // 2) 取数：SELECT * FROM view WHERE locate = ? [AND filter = ?]
            String locateColumn = columnByField.get(locateField);
            String filterColumn = filterField == null ? null : columnByField.get(filterField);
            try (PreparedStatement ps = conn.prepareStatement(
                    selectSql(view, locateColumn, filterColumn))) {
                ps.setQueryTimeout(config.queryTimeoutMs());
                ps.setString(1, locateValue);
                if (filterColumn != null) {
                    ps.setString(2, filterValue);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw HttpProblem.of(ProblemSlugs.SOURCE_NOT_FOUND,
                                "视图 " + view + " 里没有 " + locateField + " = " + locateValue,
                                "查询返回 0 行",
                                "请核对编号是否正确，或让库管/信息科核对视图数据");
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (Map.Entry<String, String> e : columnByField.entrySet()) {
                        row.put(e.getKey(), rs.getObject(e.getValue()));
                    }
                    return row;
                }
            }
        } catch (SQLException e) {
            throw mapSql(e, view);
        }
    }

    /**
     * SQL 构建（Task 36 提取为可单测的静态方法）：探列名与取数都只构建 SELECT。
     * 视图名支持 schema 限定（如 {@code HISDB.dbo.EQUIPMENT_LEDGER}）——
     * 跨 schema / 跨实例映射在视图名与 URL 两层配置。
     */
    public static String probeSql(String view) {
        return "SELECT * FROM " + view + " WHERE 1=0";
    }

    public static String selectSql(String view, String locateColumn,
                                   String filterColumn) {
        StringBuilder sql = new StringBuilder("SELECT * FROM ").append(view)
                .append(" WHERE ").append(locateColumn).append(" = ?");
        if (filterColumn != null) {
            sql.append(" AND ").append(filterColumn).append(" = ?");
        }
        return sql.toString();
    }

    private void markReadOnly(Connection conn) {
        try {
            conn.setReadOnly(true);
        } catch (SQLException ignored) {
            // 部分驱动不支持只读标记；语句层已保证只有 SELECT。
        }
    }

    private HttpProblem mapSql(SQLException e, String view) {
        String state = e.getSQLState() == null ? "" : e.getSQLState();
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        String detail = "视图 " + view + "：" + e.getMessage();
        if (state.equals("42S02") || msg.contains("no such table") || msg.contains("table not found")
                || msg.contains("does not exist")) {
            return HttpProblem.of(ProblemSlugs.SOURCE_NOT_FOUND, "视图不存在", detail,
                    "请信息科核对视图名（$EQUIPMENT_VIEW / $PARTS_VIEW）与 schema");
        }
        if (state.equals("42S22") || msg.contains("no such column") || msg.contains("invalid column")) {
            return HttpProblem.of(ProblemSlugs.SOURCE_MISSING_COLUMN, "视图缺列（字段已改名？）", detail,
                    "请对照映射表确认新旧列名");
        }
        if (state.equals("42501") || state.equals("28000") || msg.contains("permission")
                || msg.contains("access denied") || msg.contains("privilege")) {
            return HttpProblem.of(ProblemSlugs.SOURCE_UNAUTHORIZED, "只读账号无权限", detail,
                    "请向 DBA 申请该视图的只读权限（SELECT），不要申请写权限");
        }
        if (msg.contains("timeout") || msg.contains("timed out")) {
            return HttpProblem.of(ProblemSlugs.SOURCE_TIMEOUT, "数据库查询超时", detail,
                    "请稍后重试；持续超时请信息科查库负载与网络");
        }
        if (msg.contains("not a database") || msg.contains("malformed") || msg.contains("file is not")
                || msg.contains("encrypted")) {
            return HttpProblem.of(ProblemSlugs.SOURCE_CORRUPT, "数据库文件损坏或不可识别", detail,
                    "请让信息科核对数据文件完整性与加密状态");
        }
        if (state.startsWith("08") || msg.contains("connection") || msg.contains("connect")
                || msg.contains("refused")) {
            return HttpProblem.of(ProblemSlugs.SOURCE_UNAVAILABLE, "连不上数据库实例", detail,
                    "请检查网络与实例是否可达，以及 $*_DB_URL 配置");
        }
        return HttpProblem.of(ProblemSlugs.DB_QUERY_FAILED, "数据库查询失败", detail,
                "请把 SQLState 与错误信息报给信息科");
    }

    private static String str(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v);
        return s.isEmpty() ? null : s;
    }

    private static Integer integer(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.valueOf(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static int parseIntOr(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}