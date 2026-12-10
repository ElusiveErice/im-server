package com.fanr.imserver.desktop;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ConfigurableApplicationContext;

import javax.imageio.ImageIO;
import javax.swing.JOptionPane;
import javax.swing.UIManager;
import java.awt.Desktop;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.Image;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.SystemTray;
import java.awt.Toolkit;
import java.awt.TrayIcon;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ActionListener;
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
     */
    public static void install(ConfigurableApplicationContext context) {
        if (!SystemTray.isSupported()) {
            // 远程桌面 / 无 GUI 的环境会走到这里：服务照跑，只是没有图标
            log.warn("[desktop] 当前系统不支持托盘，服务继续在后台运行：" + LOCAL_URL);
            return;
        }

        try {
            SystemTray tray = SystemTray.getSystemTray();
            Image icon = loadTrayImage();

            PopupMenu menu = new PopupMenu();

            // 为什么要显式设字体：AWT 的菜单是原生 Win32 菜单，不设字体时它用
            // GetStockObject(DEFAULT_GUI_FONT) 拿到的 MS Sans Serif——那是 Win95 时代的
            // 点阵字体，根本没有中文字形，于是所有中文都渲染成小方块（豆腐块）。
            // 换成 TrueType 中文字体，Windows 才会走字体链接正常显示。
            Font menuFont = uiFont();
            menu.setFont(menuFont);

            MenuItem title = addItem(menu, menuFont, "IM 聊天服务 · 运行中", null);
            title.setEnabled(false);   // 当标题用，点了没反应
            menu.addSeparator();

            addItem(menu, menuFont, "打开聊天页面", e -> openBrowser());

            String lan = lanAddress();
            if (lan != null) {
                addItem(menu, menuFont, "复制手机地址（" + lan + "）", e -> copyToClipboard(lan));
            }
            menu.addSeparator();

            addItem(menu, menuFont, "查看日志", e -> openFile(logFile()));
            addItem(menu, menuFont, "退出", e -> shutdown(tray, context));

            TrayIcon trayIcon = new TrayIcon(icon, "IM 聊天服务 · 运行中", menu);
            trayIcon.setImageAutoSize(true);          // 让图标适配系统的托盘尺寸
            trayIcon.addActionListener(e -> openBrowser());   // 双击图标 = 打开聊天页面
            tray.add(trayIcon);

            trayIcon.displayMessage("IM 聊天服务", "已启动，双击图标打开聊天页面", TrayIcon.MessageType.INFO);
            log.info("[desktop] 托盘图标已就绪，本机地址 {}，局域网地址 {}", LOCAL_URL, lan);
        } catch (Exception e) {
            // 托盘失败不影响聊天服务本身，记一笔就够
            log.error("[desktop] 托盘创建失败", e);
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

    /**
     * 加一条菜单项。
     *
     * 统一走这个方法是为了不漏掉 setFont——漏一条，那一条就是方块。
     */
    private static MenuItem addItem(PopupMenu menu, Font font, String text, ActionListener action) {
        MenuItem item = new MenuItem(text);
        item.setFont(font);
        if (action != null) {
            item.addActionListener(action);
        }
        menu.add(item);
        return item;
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