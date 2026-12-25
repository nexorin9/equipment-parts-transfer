package io.hospital.eqparts.shell;

import java.awt.AWTException;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.image.BufferedImage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 托盘控制器（Task 12，spec.md §9 桌面常驻形态）。
 *
 * <p>菜单：打开工作台 / 待办工单数角标 / 待递交提示 / 退出。
 * **角标数字来自真实轮询结果**（{@link #updateBadgeFromPoll}），不是画出来的。
 *
 * <p>无托盘环境（headless / 远程会话）不崩溃：托盘图标可缺省，
 * 角标与提示状态仍被跟踪（工作台与日志接管提醒职责）。
 */
public final class TrayController {

    private final SystemTray tray;
    private final TrayIcon icon;
    private final MenuItem badgeItem;
    private final MenuItem pendingItem;
    private final AtomicInteger pendingCount = new AtomicInteger();
    private final AtomicReference<String> lastPendingNotice = new AtomicReference<>();
    private final boolean trayAvailable;

    private TrayController(SystemTray tray, TrayIcon icon, MenuItem badgeItem,
                           MenuItem pendingItem, boolean trayAvailable) {
        this.tray = tray;
        this.icon = icon;
        this.badgeItem = badgeItem;
        this.pendingItem = pendingItem;
        this.trayAvailable = trayAvailable;
    }

    /**
     * 尝试拉起托盘。headless 或系统不支持时返回「无图标但状态可跟踪」的实例。
     *
     * @param openWorkbench 打开工作台回调
     * @param exit          退出回调
     */
    public static TrayController tryStart(Runnable openWorkbench, Runnable exit) {
        boolean supported = !GraphicsEnvironment.isHeadless() && SystemTray.isSupported();
        if (!supported) {
            return new TrayController(null, null, null, null, false);
        }
        try {
            SystemTray sysTray = SystemTray.getSystemTray();
            PopupMenu menu = new PopupMenu();
            MenuItem openItem = new MenuItem("打开工作台");
            openItem.addActionListener(e -> openWorkbench.run());
            MenuItem badge = new MenuItem("待办工单 0 件");
            MenuItem pending = new MenuItem("暂无待递交");
            MenuItem exitItem = new MenuItem("退出");
            exitItem.addActionListener(e -> exit.run());
            menu.add(openItem);
            menu.add(badge);
            menu.add(pending);
            menu.add(exitItem);
            TrayIcon trayIcon = new TrayIcon(makeIconImage(), "医学装备科备件调拨系统", menu);
            trayIcon.setImageAutoSize(true);
            trayIcon.addActionListener(e -> openWorkbench.run());
            sysTray.add(trayIcon);
            return new TrayController(sysTray, trayIcon, badge, pending, true);
        } catch (AWTException e) {
            return new TrayController(null, null, null, null, false);
        }
    }

    /** 角标数字来自真实轮询结果。 */
    public void updateBadgeFromPoll(WorkOrderPoller.PollStatus status) {
        int count = status.ok() ? status.orders().size() : pendingCount.get();
        pendingCount.set(count);
        String label = count > 0 ? ("待办工单 " + count + " 件") : "暂无待办工单";
        if (badgeItem != null) {
            badgeItem.setLabel(label);
        }
        // TrayIcon 的 tooltip 在构造时固定；角标变化用菜单项与气泡提示承载。
    }

    /** 待补发提示（写回失败达重试上限时由 PendingNotifier 接线调用）。 */
    public void notifyPendingWriteback(int count, String lastError) {
        String notice = "待补发 " + count + " 条：" + (lastError == null ? "" : lastError);
        lastPendingNotice.set(notice);
        if (pendingItem != null) {
            pendingItem.setLabel(notice);
        }
        if (icon != null) {
            icon.displayMessage("备件调拨系统", notice, TrayIcon.MessageType.WARNING);
        }
    }

    public int pendingCount() {
        return pendingCount.get();
    }

    public String lastNotice() {
        return lastPendingNotice.get();
    }

    public boolean isTrayAvailable() {
        return trayAvailable;
    }

    public void stop() {
        if (tray != null && icon != null) {
            tray.remove(icon);
        }
    }

    /**
     * 运行时画一个 32×32 的托盘图标（医疗十字 + 底色，无 emoji、无外部资源依赖）。
     */
    static Image makeIconImage() {
        BufferedImage img = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(6, 118, 71)); // 语义色「可用」同款深绿（design-system 令牌口径）
        g.fillRoundRect(2, 2, 28, 28, 8, 8);
        g.setColor(Color.WHITE);
        g.fillRect(13, 7, 6, 18);
        g.fillRect(7, 13, 18, 6);
        g.dispose();
        return img;
    }
}