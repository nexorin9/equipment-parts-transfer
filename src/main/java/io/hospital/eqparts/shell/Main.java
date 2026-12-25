package io.hospital.eqparts.shell;

import java.awt.Desktop;
import java.net.URI;
import java.nio.file.Path;

/**
 * 主入口（Task 12）：单进程拉起 **系统托盘 + 127.0.0.1 本机工作台 + 后台工单轮询**。
 *
 * <pre>
 * java -jar equipment-parts-transfer.jar [--port 8765] [--data-dir data]
 *                                        [--inbox inbox/wo] [--no-tray] [--smoke]
 * </pre>
 *
 * <ul>
 *   <li>{@code --port 0} 自动端口；默认 8765；</li>
 *   <li>{@code --smoke} 自检模式：启动 → 本机 curl 工作台首页 → 打印端口 → 退出
 *       （离线校验与打包体检用，Task 45）；</li>
 *   <li>收尾顺序：托盘提示 → 停轮询（等在途归零）→ 关存储（AppContext.close 纪律）。</li>
 * </ul>
 *
 * <p>凭据一律从环境变量读（$ITSM_* / $EQUIPMENT_* / $PARTS_* / $MODEL_* / $*_DB_*），
 * 本入口不碰任何密钥明文。
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        int port = 8765;
        Path dataDir = Path.of("data");
        Path inboxDir = Path.of("inbox", "wo");
        boolean noTray = false;
        boolean smoke = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--data-dir" -> dataDir = Path.of(args[++i]);
                case "--inbox" -> inboxDir = Path.of(args[++i]);
                case "--no-tray" -> noTray = true;
                case "--smoke" -> smoke = true;
                default -> {
                    System.err.println("未知参数：" + args[i]);
                    System.exit(2);
                }
            }
        }

        // 配置：config/application.properties 缺省 + 环境变量覆盖（凭据以环境变量为准）。
        java.util.Map<String, String> env =
                ConfigLoader.effectiveEnv(Path.of("config", "application.properties"));
        AppContext ctx = AppContext.production(dataDir, inboxDir, env);
        LocalHttpServer server = new LocalHttpServer(ctx);
        int actualPort;
        try {
            actualPort = server.start(port);
        } catch (java.net.BindException e) {
            System.err.println("端口 " + port + " 已被占用：请用 --port 换一个，"
                    + "或确认是否已经有一个工作台在跑");
            System.exit(3);
            return;
        }

        Runnable closeCtx = () -> {
            try {
                ctx.close();
            } catch (Exception ignored) {
                // 关闭钩子里不再抛错
            }
        };
        TrayController tray = noTray
                ? TrayController.tryStart(() -> {
                }, closeCtx)
                : TrayController.tryStart(() -> openBrowser(actualPort), closeCtx);

        // 托盘角标接真实轮询结果。
        ctx.poller.start(60_000);
        tray.updateBadgeFromPoll(ctx.poller.status());

        System.out.println("医学装备科备件调拨系统已启动");
        System.out.println("  工作台   http://127.0.0.1:" + actualPort + "（仅本机，不对外开端口）");
        System.out.println("  取数形态 " + ctx.dataSourceMode());
        System.out.println("  数据目录 " + dataDir.toAbsolutePath());
        System.out.println("  投递目录 " + inboxDir.toAbsolutePath());
        System.out.println("  托盘     " + (tray.isTrayAvailable() ? "已驻留" : "不可用（headless，工作台接管提醒）"));

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            tray.stop();
            closeCtx.run();
            server.stop();
        }, "eqparts-shutdown"));

        if (smoke) {
            // 自检：本机拉一次首页，确认服务真的在跑。
            int code = selfCheck(actualPort);
            tray.stop();
            closeCtx.run();
            server.stop();
            System.out.println("SMOKE " + (code == 200 ? "OK" : "FAIL") + " PORT=" + actualPort);
            System.exit(code == 200 ? 0 : 4);
            return;
        }

        // 常驻：主线程挂起直到关闭钩子。
        Thread.currentThread().join();
    }

    private static int selfCheck(int port) {
        try {
            java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
            java.net.http.HttpResponse<String> response = client.send(
                    java.net.http.HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + port + "/"))
                            .timeout(java.time.Duration.ofSeconds(5))
                            .GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            return response.statusCode();
        } catch (Exception e) {
            System.err.println("自检失败：" + e.getMessage());
            return 500;
        }
    }

    private static void openBrowser(int port) {
        try {
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().browse(URI.create("http://127.0.0.1:" + port + "/"));
            }
        } catch (Exception e) {
            System.err.println("打开浏览器失败（可手动访问 http://127.0.0.1:" + port + "/）："
                    + e.getMessage());
        }
    }

    private Main() {
    }
}