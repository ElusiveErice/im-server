package com.fanr.imserver.desktop;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ConfigurableApplicationContext;

import javax.imageio.ImageIO;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JSeparator;
import javax.swing.KeyStroke;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.border.EmptyBorder;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.SystemTray;
import java.awt.Toolkit;
import java.awt.TrayIcon;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ActionListener;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;

/**
 * 「双击就能用」的桌面模式。
 *
 * 为什么要有这个东西：跑 jar 得开终端敲命令，对"就想打开聊天"这个诉求来说太重了。
 * 打包成 exe 之后（见 packaging / pack-desktop.ps1），双击就是一个窗口都没有的后台服务，
 * 只在任务栏右下角留一个图标，右键能打开网页、复制手机要用的地址、看日志、退出。
 *
 * 三个要知道的点：
 * 1. 这个类是给打包版用的，开发时（IDEA / mvnw）走不到这里，行为完全不变。
 * 2. 打包版没有控制台窗口，所以日志必须落文件，否则出错时用户什么都看不到。
 * 3. 托盘图标不是窗口，它属于"系统托盘区"，所以进程退出只能靠右键菜单里的"退出"。
 */
public final class DesktopMode {

    /**
     * 打包版没有控制台，System.out 打出去就消失了。
     * 所以这里必须走 SLF4J，才会落到 %LOCALAPPDATA%\IMServer\logs\im.log 里。
     */
    private static final Logger log = LoggerFactory.getLogger(DesktopMode.class);

    /** 打包版固定用这个端口。application.yml 里也是 3000，两处要一致 */
    private static final int PORT = 3000;

    private static final String LOCAL_URL = "http://127.0.0.1:" + PORT + "/";

    private DesktopMode() {
    }

    // ============ 判定是不是桌面模式 ============

    /**
     * 打包时通过 --java-options "-Dim.desktop=true" 传进来；
     * 开发时想试也可以加命令行参数 --desktop。
     */
    public static boolean requested(String[] args) {
        if (Boolean.getBoolean("im.desktop")) {
            return true;
        }
        for (String a : args) {
            if ("--desktop".equals(a)) {
                return true;
            }
        }
        return false;
    }

    // ============ 日志文件 ============

    /**
     * 日志放 %LOCALAPPDATA%\IMServer\logs\im.log。
     *
     * 不放在 exe 同目录：Program Files 那种地方普通用户没写权限，
     * 而 LOCALAPPDATA 是 Windows 给"每个用户自己的程序数据"准备的位置，永远可写。
     */
    public static Path logFile() {
        String base = System.getenv("LOCALAPPDATA");
        Path dir;
        if (base != null && !base.isBlank()) {
            dir = Paths.get(base, "IMServer", "logs");
        } else {
            dir = Paths.get(System.getProperty("user.home"), ".imserver", "logs");
        }
        try {
            Files.createDirectories(dir);
        } catch (Exception ignored) {
            // 建不出来就让 Spring 自己报错，这里不吞掉真正的启动异常
        }
        return dir.resolve("im.log");
    }

    // ============ 单实例检测 ============

    /**
     * 判断 3000 端口上跑的是不是"我们自己的服务"。
     *
     * 为什么不用"端口能不能连上"来判断：那样别的程序占了 3000 也会被误认为已经启动。
     * 所以发一个 GET /api/ping，只有回 "pong" 才算数——这个接口是第一步就写好的探活口。
     */
    public static boolean alreadyRunning() {
        HttpURLConnection conn = null;
        try {
            URL url = URI.create("http://127.0.0.1:" + PORT + "/api/ping").toURL();
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(500);
            conn.setReadTimeout(800);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() != 200) {
                return false;
            }
            try (InputStream in = conn.getInputStream()) {
                return "pong".equals(new String(in.readAllBytes()).trim());
            }
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** 已经被启动过了：直接把聊天页面拉到浏览器，不再起第二个进程 */
    public static void openBrowser() {
        try {
            Desktop.getDesktop().browse(URI.create(LOCAL_URL));
        } catch (Exception ignored) {
            // 打不开浏览器也不该崩，用户在托盘里还能再点一次
        }
    }

    // ============ 启动失败提示 ============

    /**
     * 打包版没有控制台，启动失败时如果只往 stderr 打堆栈，用户会以为"点了没反应"。
     * 这里弹一个对话框，把最常见的原因直接翻译成人话。
     */
    public static void reportStartupFailure(Throwable error) {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
            // 用默认外观也一样能显示
        }

        String detail = rootMessage(error);
        String hint = "";
        if (detail.contains("Access denied") || detail.contains("Public Key Retrieval")) {
            hint = "数据库连接被拒绝，检查 application-local.yml 里的密码。";
        } else if (detail.contains("Communications link failure")
                || detail.contains("Connection refused")) {
            hint = "连不上 MySQL。先在服务里确认 MySQL80 已启动，端口 3306。";
        } else if (detail.contains("auth.secret") || detail.contains("IM_AUTH_SECRET")) {
            hint = "缺少签名密钥：exe 同目录下要放着 application-local.yml。";
        } else if (detail.contains("Address already in use") || detail.contains("Port 3000")) {
            hint = "3000 端口被别的程序占用了。";
        }

        String body = "IM 聊天服务没能启动。\n\n" + detail
                + (hint.isEmpty() ? "" : "\n\n" + hint)
                + "\n\n完整日志：" + logFile();
        JOptionPane.showMessageDialog(null, body, "启动失败", JOptionPane.ERROR_MESSAGE);
    }

    /** 把层层包裹的异常剥到最里面那一句，弹窗里放整段堆栈没人看得下去 */
    private static String rootMessage(Throwable error) {
        Throwable cur = error;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String msg = cur.getMessage();
        return msg == null || msg.isBlank() ? cur.getClass().getSimpleName() : msg;
    }

    // ============ 托盘 ============

    /**
     * 挂上托盘图标。Spring 已经起来了才调，所以菜单里的东西都是可用的。
     *
     * 关于菜单为什么用 Swing 而不是 TrayIcon 自带的 PopupMenu：
     * AWT 的 PopupMenu 在 Windows 上是原生 Win32 菜单，它的字体由系统菜单字体决定，
     * 而 Java 的 MenuItem.setFont() 对它不起作用（试过设微软雅黑、宋体，全都还是方块）。
     * 系统给的默认菜单字体 MS Sans Serif 没有汉字字形，中文就整片变成小方块。
     * JPopupMenu 是 Java2D 自己画的，字体完全可控，中文没问题——实测截图确认过。
     */
    public static void install(ConfigurableApplicationContext context) {
        if (!SystemTray.isSupported()) {
            // 远程桌面 / 无 GUI 的环境会走到这里：服务照跑，只是没有图标
            log.warn("[desktop] 当前系统不支持托盘，服务继续在后台运行：" + LOCAL_URL);
            return;
        }

        try {
            applySwingLook();
            SystemTray tray = SystemTray.getSystemTray();
            Image icon = loadTrayImage();
            String lan = lanAddress();

            SwingTrayMenu menu = new SwingTrayMenu(context, tray, lan);

            // 不再 setPopupMenu：右击弹出的是我们自己画的 Swing 菜单
            TrayIcon trayIcon = new TrayIcon(icon, "IM 聊天服务 · 运行中");
            trayIcon.setImageAutoSize(true);                  // 让图标适配系统的托盘尺寸
            trayIcon.addActionListener(e -> openBrowser());   // 双击图标 = 打开聊天页面

            // Windows 上"右键"在 mouseReleased 里判定；macOS 是 mousePressed，
            // 两个事件都判一次最省事，isPopupTrigger() 会自己区分平台
            trayIcon.addMouseListener(new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    menu.maybeShow(e);
                }

                @Override
                public void mouseReleased(MouseEvent e) {
                    menu.maybeShow(e);
                }
            });

            tray.add(trayIcon);

            // 调试用：加 -Dim.desktop.preview=true 启动，2 秒后菜单自己弹出来，
            // 方便截图核对样式，不用每次真的去点托盘
            if (Boolean.getBoolean("im.desktop.preview")) {
                // 延迟可调，便于先摆好鼠标位置再看效果
                int delay = Integer.getInteger("im.desktop.preview.delay", 2000);
                javax.swing.Timer preview = new javax.swing.Timer(delay, e -> menu.showAt(600, 400));
                preview.setRepeats(false);
                preview.start();
            }

            trayIcon.displayMessage("IM 聊天服务", "已启动，双击图标打开聊天页面", TrayIcon.MessageType.INFO);
            log.info("[desktop] 托盘图标已就绪，本机地址 {}，局域网地址 {}", LOCAL_URL, lan);
        } catch (Exception e) {
            // 托盘失败不影响聊天服务本身，记一笔就够
            log.error("[desktop] 托盘创建失败", e);
        }
    }

    /**
     * 托盘弹出菜单。
     *
     * 这里踩了两个坑，记录一下为什么最后是这么写的：
     * 1. TrayIcon 自带的 PopupMenu 是 AWT 原生 Win32 菜单，字体由系统菜单字体决定，
     *    MenuItem.setFont() 对它完全不生效——实测设成微软雅黑、宋体，中文照样全是方块。
     * 2. 换成 Swing 的 JPopupMenu 字体就正常了（Java2D 自绘，字体真的生效），
     *    但它挂在托盘上时不属于任何窗口，点别处不会自动关闭，会一直挂在屏幕上；
     *    挂全局 AWT 鼠标监听也没用——别的程序的点击根本不会进本进程。
     *
     * 所以最后用一个无边框 JDialog 当菜单面板：它能抢焦点，点到别处就失焦自动关，
     * 行为和真菜单一致，样式还完全自己说了算。
     */
    private static final class SwingTrayMenu {

        private static final Color BG = new Color(0xFA, 0xFA, 0xFA);
        private static final Color HOVER = new Color(0xE8, 0xF0, 0xFE);

        private final JDialog popup;
        private final JPanel rows = new JPanel();

        SwingTrayMenu(ConfigurableApplicationContext context, SystemTray tray, String lan) {
            popup = new JDialog();
            popup.setUndecorated(true);
            popup.setAlwaysOnTop(true);

            rows.setLayout(new BoxLayout(rows, BoxLayout.Y_AXIS));
            rows.setBackground(BG);
            rows.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(new Color(0xD0, 0xD0, 0xD0)),
                    new EmptyBorder(4, 0, 4, 0)));
            popup.setContentPane(rows);

            rows.add(row("IM 聊天服务 · 运行中", false, null));   // 标题行，灰掉、点了没反应
            rows.add(separator());
            rows.add(row("打开聊天页面", true, e -> openBrowser()));

            if (lan != null) {
                rows.add(row("复制手机地址（" + lan + "）", true, e -> copyToClipboard(lan)));
            }
            rows.add(separator());

            rows.add(row("查看日志", true, e -> openFile(logFile())));
            rows.add(row("退出", true, e -> {
                hide();
                shutdown(tray, context);
            }));

            // 点到别处、切到别的程序 → 失焦 → 自动收起。这是它比 JPopupMenu 强的地方
            popup.addWindowFocusListener(new WindowAdapter() {
                @Override
                public void windowLostFocus(WindowEvent e) {
                    hide();
                }
            });

            // Esc 也能关，和正常菜单的习惯一致
            popup.getRootPane().registerKeyboardAction(e -> hide(),
                    KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                    JComponent.WHEN_IN_FOCUSED_WINDOW);

            // 兜底：万一窗口没抢到焦点（比如系统不允许后台进程切前台），失焦事件就不会来了，
            // 菜单会一直挂在屏幕上。这里每 300ms 看一眼：只在"没焦点"时生效，
            // 鼠标离菜单超过 60 像素就收起。拿到焦点时完全交给 windowLostFocus，不干扰正常使用。
            guard = new Timer(300, e -> {
                if (!popup.isVisible()) {
                    outsideTicks = 0;
                    return;
                }
                // 刚弹出来的半秒内不判：位置可能还在调整，鼠标也可能正压在菜单边缘上
                if (System.currentTimeMillis() - shownAt < 700) {
                    return;
                }
                boolean outside;
                try {
                    Point pointer = MouseInfo.getPointerInfo().getLocation();
                    Rectangle area = new Rectangle(popup.getLocationOnScreen(), popup.getSize());
                    area.grow(80, 80);   // 托盘图标就贴在菜单边上，留够余量
                    outside = !area.contains(pointer);
                } catch (Exception ex) {
                    return;   // 拿不到坐标就这一轮跳过，下一轮再说
                }
                // 连续两次判定在外面才收，避免鼠标飞速划过时菜单凭空消失
                outsideTicks = outside ? outsideTicks + 1 : 0;
                if (outsideTicks >= 2) {
                    hide();
                }
            });
        }

        /** 只有右键（含 macOS 的 popup trigger）才弹菜单，左键留给"双击打开页面" */
        void maybeShow(MouseEvent e) {
            if (!e.isPopupTrigger()) {
                return;
            }
            showAt(e.getXOnScreen(), e.getYOnScreen());
        }

        /** 在屏幕坐标处弹出菜单 */
        void showAt(int x, int y) {
            popup.pack();
            Dimension size = popup.getSize();
            Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();

            // 托盘图标贴着屏幕右下角，菜单往下展开会出屏，所以默认往上翻
            int px = Math.max(0, Math.min(x, screen.width - size.width));
            int py = y - size.height;
            if (py < 0) {
                py = y;
            }
            popup.setLocation(px, py);
            popup.setVisible(true);
            popup.toFront();
            popup.requestFocus();
            shownAt = System.currentTimeMillis();
            outsideTicks = 0;
            guard.start();
        }

        private void hide() {
            guard.stop();
            if (popup.isVisible()) {
                popup.setVisible(false);
                log.debug("[desktop] 菜单已收起");
            }
        }

        /**
         * 兜底：万一窗口没抢到焦点（比如系统不允许后台进程切前台），失焦事件就不会来了，
         * 菜单会一直挂在屏幕上。所以每 300ms 看一次鼠标位置：离开菜单区域就收起。
         *
         * 注意这里不拿"窗口有没有焦点"当开关——Windows 有时不给后台进程前台权限，
         * 但 Java 这边 isFocused() 却认为拿到了焦点，用它判断会让兜底彻底失效。
         */
        private final Timer guard;

        /** 菜单最后一次弹出的时刻（毫秒），兜底逻辑靠它躲开刚弹出的那一小段时间 */
        private long shownAt;

        /** 连续几次检测到鼠标在菜单外面，攒够 2 次才收，防误关 */
        private int outsideTicks;

        /**
         * 一行菜单。
         *
         * enabled=false 用来做标题行：灰色、没有悬停效果、点了没反应。
         */
        private JComponent row(String text, boolean enabled, ActionListener action) {
            JLabel label = new JLabel(text);
            label.setFont(uiFont());
            label.setOpaque(true);
            label.setBackground(BG);
            label.setBorder(new EmptyBorder(7, 18, 7, 28));

            if (!enabled) {
                label.setForeground(new Color(0x88, 0x88, 0x88));
                label.setMaximumSize(new Dimension(Integer.MAX_VALUE, label.getPreferredSize().height));
                return label;
            }

            label.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            label.setMaximumSize(new Dimension(Integer.MAX_VALUE, label.getPreferredSize().height));
            label.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseEntered(MouseEvent e) {
                    label.setBackground(HOVER);
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    label.setBackground(BG);
                }

                @Override
                public void mouseClicked(MouseEvent e) {
                    hide();
                    action.actionPerformed(null);
                }
            });
            return label;
        }

        private JComponent separator() {
            JSeparator line = new JSeparator();
            line.setMaximumSize(new Dimension(Integer.MAX_VALUE, 1));
            line.setForeground(new Color(0xE0, 0xE0, 0xE0));
            line.setBackground(BG);
            return line;
        }
    }

    /**
     * Swing 的观感设置：先套系统外观（看起来像 Windows 自己的菜单），
     * 再把菜单字体统一成中文字体——Swing 是 Java2D 自绘，字体是真正生效的。
     */
    private static void applySwingLook() {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
            // 拿不到系统外观就用默认的，中文一样能显示
        }
        Font font = uiFont();
        for (String key : new String[]{"MenuItem.font", "PopupMenu.font", "Label.font", "ToolTip.font"}) {
            UIManager.put(key, font);
        }
    }

    private static void shutdown(SystemTray tray, ConfigurableApplicationContext context) {
        log.info("[desktop] 从托盘菜单退出，正在关闭服务");
        // 先关 Spring：让 HikariCP 归还连接、WebSocket 发关闭帧，再退进程
        try {
            context.close();
        } catch (Exception e) {
            // 关不掉也要让用户能退出去
            log.warn("[desktop] 关闭 Spring 时出错，直接退出", e);
        }
        for (TrayIcon t : tray.getTrayIcons()) {
            tray.remove(t);
        }
        System.exit(0);
    }

    private static Image loadTrayImage() throws Exception {
        try (InputStream in = DesktopMode.class.getResourceAsStream("/desktop/tray.png")) {
            if (in == null) {
                throw new IllegalStateException("找不到托盘图标资源 /desktop/tray.png");
            }
            return ImageIO.read(in);
        }
    }

    /**
     * 挑一个能显示中文的字体。
     *
     * 按"好不好看"排序：微软雅黑 UI > 微软雅黑 > 宋体 > 黑体，
     * 一个都没有就退回 Dialog（逻辑字体，能不能显示中文看系统，但比方块强）。
     */
    private static Font uiFont() {
        String[] candidates = {"Microsoft YaHei UI", "Microsoft YaHei", "SimSun", "SimHei"};
        Set<String> installed = new HashSet<>(Arrays.asList(
                GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
        for (String name : candidates) {
            if (installed.contains(name)) {
                return new Font(name, Font.PLAIN, 12);
            }
        }
        return new Font(Font.DIALOG, Font.PLAIN, 12);
    }

    // ============ 小工具 ============

    /**
     * 找本机的局域网 IPv4，给手机用。
     *
     * 规则：跳过回环、跳过没在跑的网卡，优先 192.168.x，其次 10.x 和 172.16-31.x。
     * 这样能躲开 VirtualBox 那种 192.168.56.x 的虚拟网卡——它排在真实网卡后面。
     */
    static String lanAddress() {
        String best = null;
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface nic : Collections.list(nics)) {
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                for (InetAddress addr : Collections.list(nic.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (ip.startsWith("192.168.")) {
                        return "http://" + ip + ":" + PORT + "/";
                    }
                    if (best == null && (ip.startsWith("10.") || ip.startsWith("172."))) {
                        best = "http://" + ip + ":" + PORT + "/";
                    }
                }
            }
        } catch (Exception ignored) {
            // 拿不到就算了，菜单里少一项而已
        }
        return best;
    }

    private static void copyToClipboard(String text) {
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard()
                    .setContents(new StringSelection(text), null);
        } catch (Exception ignored) {
            // 剪贴板被别的程序锁住时会抛，不影响服务
        }
    }

    private static void openFile(Path file) {
        try {
            Desktop.getDesktop().open(file.toFile());
        } catch (Exception e) {
            JOptionPane.showMessageDialog(null, "日志文件：\n" + file,
                    "打不开，手动去这个位置看", JOptionPane.INFORMATION_MESSAGE);
        }
    }
}