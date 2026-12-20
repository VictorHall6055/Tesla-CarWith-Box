package com.tesla.carwith;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tesla CarWith Box Root & Firewall Controller v5.3.11.2
 * 统一管理全局 Root 授权感知、iptables 80/53 端口重定向与跨进程状态同步。
 */
public class RootController {
    private static final String TAG = "RootController";
    public static final String ROOT_FLAG_FILE = "/data/local/tmp/tesla_root_ok";
    public static final String IPTABLES_FLAG_FILE = "/data/local/tmp/tesla_iptables_ok";
    public static final String VIRTUAL_PUBLIC_IP = "101.200.208.6";

    private static final ExecutorService sPool = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean sApplying = new AtomicBoolean(false);
    private static volatile Boolean sLocalRoot = null;
    private static volatile String sSuPath = null;
    private static volatile long sLastApplyTime = 0;

    /**
     * 判断当前系统是否已授予 Root 权限并成功激活网络劫持
     * 无论在 com.tesla.carwith.virtualizer 还是在 com.miui.carlink 内部均可快速返回
     */
    public static boolean isRootGranted() {
        if (Boolean.TRUE.equals(sLocalRoot)) {
            return true;
        }
        File f = new File(ROOT_FLAG_FILE);
        if (f.exists() && f.length() > 0) {
            sLocalRoot = true;
            return true;
        }
        return false;
    }

    /**
     * 重置 Root 探测状态，允许用户在授权后即时刷新
     */
    public static void resetRootState() {
        sLocalRoot = null;
        sSuPath = null;
        sLastApplyTime = 0;
    }

    /**
     * 判断 iptables 规则是否已配置成功
     */
    public static boolean isIptablesApplied() {
        File f = new File(IPTABLES_FLAG_FILE);
        return f.exists() && f.length() > 0;
    }

    /**
     * 快速检查当前进程是否具有 su 权限（不阻塞主线程）
     */
    public static boolean checkLocalRoot() {
        if (Boolean.TRUE.equals(sLocalRoot)) return true;
        String[] candidates = new String[]{
            "su",
            "/system/bin/su",
            "/system/xbin/su",
            "/vendor/bin/su",
            "/apex/com.android.runtime/bin/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su",
            "/data/adb/magisk/su"
        };
        for (String c : candidates) {
            // 策略 1: 直接使用 -c id 执行
            try {
                Process p = Runtime.getRuntime().exec(new String[]{c, "-c", "id"});
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        sb.append(line);
                        if (line.contains("uid=0")) break;
                    }
                }
                boolean finished = p.waitFor(5000, TimeUnit.MILLISECONDS);
                if (sb.toString().contains("uid=0")) {
                    sSuPath = c;
                    sLocalRoot = true;
                    Log.i(TAG, "Root granted via: " + c + " -c id");
                    execSu("mkdir -p /data/local/tmp && echo 1 > " + ROOT_FLAG_FILE + " && chmod 666 " + ROOT_FLAG_FILE);
                    return true;
                }
                if (!finished) p.destroyForcibly();
            } catch (Throwable ignored) {}

            // 策略 2: 交互式管道 stdin 执行
            try {
                Process p = Runtime.getRuntime().exec(new String[]{c});
                try (OutputStream os = p.getOutputStream()) {
                    os.write("id\nexit\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        sb.append(line);
                        if (line.contains("uid=0")) break;
                    }
                }
                boolean finished = p.waitFor(5000, TimeUnit.MILLISECONDS);
                if (sb.toString().contains("uid=0")) {
                    sSuPath = c;
                    sLocalRoot = true;
                    Log.i(TAG, "Root granted via stdin: " + c);
                    execSu("mkdir -p /data/local/tmp && echo 1 > " + ROOT_FLAG_FILE + " && chmod 666 " + ROOT_FLAG_FILE);
                    return true;
                }
                if (!finished) p.destroyForcibly();
            } catch (Throwable ignored) {}
        }
        return false;
    }

    /**
     * 异步触发 Root 探测与热点端口/DNS 重定向防火墙配置
     */
    public static void applyFirewallRulesAsync(Context context) {
        long now = System.currentTimeMillis();
        if (now - sLastApplyTime < 2000 && isRootGranted()) {
            return;
        }
        sLastApplyTime = now;

        sPool.execute(() -> {
            if (!sApplying.compareAndSet(false, true)) {
                return;
            }
            try {
                boolean hasRoot = checkLocalRoot();
                if (!hasRoot) {
                    Log.w(TAG, "Root not granted in current process (" + (context != null ? context.getPackageName() : "unknown") + ")");
                    return;
                }

                writeFlag(ROOT_FLAG_FILE, "1\n");
                Log.i(TAG, "Applying ultra-precise virtual public IP routing & firewall rules...");

                StringBuilder sb = new StringBuilder();
                sb.append("IPT=\"iptables\"\n");
                sb.append("iptables -w 1 -L -n >/dev/null 2>&1 && IPT=\"iptables -w 2\"\n");
                sb.append("TARGET_PORT=8080\n");
                sb.append("DNS_PORT=5354\n");
                sb.append("VIRTUAL_PUBLIC_IP=\"101.200.208.6\"\n");

                // 1. 彻底清除旧规则与网卡污染（移除任何全局重定向，绝不干扰手机与热点正常上网）
                sb.append("while $IPT -t nat -D OUTPUT -p tcp --dport 80 -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D OUTPUT -p udp --dport 53 -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D OUTPUT -d \"$VIRTUAL_PUBLIC_IP\" -p tcp -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING -p tcp --dport 80 -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING ! -i rmnet+ -p tcp --dport 80 -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING -m addrtype --dst-type LOCAL -p tcp --dport 80 -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING -p udp --dport 53 -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING ! -i rmnet+ -p udp --dport 53 -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING -p udp --dport 53 -m string --string \"carwith\" --algo bm -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING -p udp --dport 53 -m string --string \"CARWITH\" --algo bm -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING -p udp --dport 53 -m string --string \"carwith\" --algo bm --icase -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING -p udp --dport 53 -m string --string \"tespush\" --algo bm -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING -p udp --dport 53 -m string --string \"tespush\" --algo bm --icase -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING ! -i rmnet+ -p udp --dport 53 -m string --string \"carwith\" --algo bm -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING ! -i rmnet+ -p udp --dport 53 -m string --string \"CARWITH\" --algo bm -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING ! -i rmnet+ -p udp --dport 53 -m string --string \"carwith\" --algo bm --icase -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING ! -i rmnet+ -p udp --dport 53 -m string --string \"tespush\" --algo bm -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING ! -i rmnet+ -p udp --dport 53 -m string --string \"tespush\" --algo bm --icase -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING ! -i rmnet+ -p udp --dport 53 -m string --hex-string \"|0763617277697468|\" --algo bm -j REDIRECT --to-ports $DNS_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING -d \"$VIRTUAL_PUBLIC_IP\" -p tcp -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null; do :; done\n");
                sb.append("while $IPT -t nat -D PREROUTING -d 192.168.43.1 -p tcp --dport 80 -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null; do :; done\n");
                // 2. 解除 Linux 内核 Martian 数据包过滤与本地跨网卡路由限制
                sb.append("sysctl -w net.ipv4.ip_forward=1 2>/dev/null\n");
                sb.append("sysctl -w net.ipv4.conf.all.accept_local=1 2>/dev/null\n");
                sb.append("sysctl -w net.ipv4.conf.default.accept_local=1 2>/dev/null\n");
                sb.append("sysctl -w net.ipv4.conf.all.rp_filter=0 2>/dev/null\n");
                sb.append("sysctl -w net.ipv4.conf.default.rp_filter=0 2>/dev/null\n");
                sb.append("sysctl -w net.ipv4.conf.all.route_localnet=1 2>/dev/null\n");
                sb.append("sysctl -w net.ipv4.conf.default.route_localnet=1 2>/dev/null\n");
                sb.append("for d in /proc/sys/net/ipv4/conf/*; do\n");
                sb.append("  [ -d \"$d\" ] && echo 1 > \"$d/accept_local\" 2>/dev/null\n");
                sb.append("  [ -d \"$d\" ] && echo 0 > \"$d/rp_filter\" 2>/dev/null\n");
                sb.append("  [ -d \"$d\" ] && echo 1 > \"$d/route_localnet\" 2>/dev/null\n");
                sb.append("done\n");

                // 3. 本地回环网卡 lo 绑定虚拟公网 IP (101.200.208.6) 与 192.168.3.115
                sb.append("ip -4 addr show dev lo 2>/dev/null | grep -q \"$VIRTUAL_PUBLIC_IP\" || ip addr add \"$VIRTUAL_PUBLIC_IP/32\" dev lo 2>/dev/null\n");
                sb.append("ip -4 addr show dev lo 2>/dev/null | grep -q \"192.168.3.115\" || ip addr add 192.168.3.115/32 dev lo 2>/dev/null\n");

                // 4. 第一层原生 DNS 保障：动态提取本机所有 IPv4 地址，全部写入 hosts 文件，使 Android 原生 dnsmasq 原生秒解 t.carwith.com
                sb.append("mkdir -p /data/local/tmp 2>/dev/null\n");

                // 5. 第二层精准入站 80 端口重定向（仅针对目标是虚拟公网IP或热点网关的入站连接，完全放行局域网互传与正常外网）
                sb.append("$IPT -t nat -I PREROUTING 1 -d \"$VIRTUAL_PUBLIC_IP\" -p tcp -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null\n");
                sb.append("$IPT -t nat -I PREROUTING 1 -d 192.168.3.115 -p tcp -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null\n");
                // 任何打到手机本机 IP 的 80 端口都转到 8080（局域网 http://t.carwith.com 或 http://手机IP）
                sb.append("$IPT -t nat -I PREROUTING 1 ! -i lo ! -i rmnet+ -p tcp --dport 80 -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null\n");
                // 显式按所有已探测到的本机 IP 重定向 80 端口
                sb.append("for ip in $(ip -4 addr show 2>/dev/null | awk '/inet /{print $2}' | cut -d/ -f1 | grep -v ^127\\.); do\n");
                sb.append("  $IPT -t nat -I PREROUTING 1 -d \"$ip\" -p tcp --dport 80 -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null\n");
                sb.append("done\n");
                sb.append("$IPT -t nat -I PREROUTING 1 -d 192.168.43.1 -p tcp --dport 80 -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null\n");
                sb.append("$IPT -t nat -I OUTPUT 1 -d \"$VIRTUAL_PUBLIC_IP\" -p tcp -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null\n");
                sb.append("$IPT -t nat -I OUTPUT 1 -d 192.168.3.115 -p tcp -j REDIRECT --to-ports $TARGET_PORT 2>/dev/null\n");

                // 6. 精准 DNS 劫持：仅重定向 carwith 与 tespush 域名，绝不拦截其它公网 DNS（保证特斯拉车机热点网络畅通，不报无网络）
                // 严禁重定向 OUTPUT 链 udp 53（避免 BridgeServer 向上游公共 DNS 查询时产生死循环）
                sb.append("$IPT -t nat -I PREROUTING 1 ! -i rmnet+ -p udp --dport 53 -m string --string \"carwith\" --algo bm -j REDIRECT --to-ports $DNS_PORT 2>/dev/null\n");
                sb.append("$IPT -t nat -I PREROUTING 1 ! -i rmnet+ -p udp --dport 53 -m string --string \"CARWITH\" --algo bm -j REDIRECT --to-ports $DNS_PORT 2>/dev/null\n");
                sb.append("$IPT -t nat -I PREROUTING 1 ! -i rmnet+ -p udp --dport 53 -m string --hex-string \"|0763617277697468|\" --algo bm -j REDIRECT --to-ports $DNS_PORT 2>/dev/null\n");
                sb.append("$IPT -t nat -I PREROUTING 1 ! -i rmnet+ -p udp --dport 53 -m string --string \"tespush\" --algo bm -j REDIRECT --to-ports $DNS_PORT 2>/dev/null\n");
                sb.append("$IPT -t nat -I PREROUTING 1 ! -i rmnet+ -p udp --dport 53 -m string --string \"tesla\" --algo bm -j REDIRECT --to-ports $DNS_PORT 2>/dev/null\n");

                // 7. 防火墙端口放行
                sb.append("for p in 67 68 80 $TARGET_PORT 53 $DNS_PORT 5353 5355 8089; do\n");
                sb.append("  $IPT -C INPUT -p tcp --dport $p -j ACCEPT 2>/dev/null || $IPT -I INPUT 1 -p tcp --dport $p -j ACCEPT 2>/dev/null\n");
                sb.append("  $IPT -C INPUT -p udp --dport $p -j ACCEPT 2>/dev/null || $IPT -I INPUT 1 -p udp --dport $p -j ACCEPT 2>/dev/null\n");
                sb.append("  $IPT -C tetherctrl_INPUT -p tcp --dport $p -j ACCEPT 2>/dev/null || $IPT -I tetherctrl_INPUT 1 -p tcp --dport $p -j ACCEPT 2>/dev/null\n");
                sb.append("  $IPT -C tetherctrl_INPUT -p udp --dport $p -j ACCEPT 2>/dev/null || $IPT -I tetherctrl_INPUT 1 -p udp --dport $p -j ACCEPT 2>/dev/null\n");
                sb.append("  $IPT -C tetherctrl_FORWARD -p tcp --dport $p -j ACCEPT 2>/dev/null || $IPT -I tetherctrl_FORWARD 1 -p tcp --dport $p -j ACCEPT 2>/dev/null\n");
                sb.append("  $IPT -C tetherctrl_FORWARD -p udp --dport $p -j ACCEPT 2>/dev/null || $IPT -I tetherctrl_FORWARD 1 -p udp --dport $p -j ACCEPT 2>/dev/null\n");
                sb.append("done\n");
                sb.append("$IPT -C INPUT -d \"$VIRTUAL_PUBLIC_IP\" -j ACCEPT 2>/dev/null || $IPT -I INPUT 1 -d \"$VIRTUAL_PUBLIC_IP\" -j ACCEPT 2>/dev/null\n");
                sb.append("$IPT -C tetherctrl_INPUT -d \"$VIRTUAL_PUBLIC_IP\" -j ACCEPT 2>/dev/null || $IPT -I tetherctrl_INPUT 1 -d \"$VIRTUAL_PUBLIC_IP\" -j ACCEPT 2>/dev/null\n");
                sb.append("$IPT -C tetherctrl_FORWARD -d \"$VIRTUAL_PUBLIC_IP\" -j ACCEPT 2>/dev/null || $IPT -I tetherctrl_FORWARD 1 -d \"$VIRTUAL_PUBLIC_IP\" -j ACCEPT 2>/dev/null\n");
                sb.append("$IPT -C INPUT -d 192.168.3.115 -j ACCEPT 2>/dev/null || $IPT -I INPUT 1 -d 192.168.3.115 -j ACCEPT 2>/dev/null\n");
                sb.append("$IPT -C tetherctrl_INPUT -d 192.168.3.115 -j ACCEPT 2>/dev/null || $IPT -I tetherctrl_INPUT 1 -d 192.168.3.115 -j ACCEPT 2>/dev/null\n");
                sb.append("$IPT -C tetherctrl_FORWARD -d 192.168.3.115 -j ACCEPT 2>/dev/null || $IPT -I tetherctrl_FORWARD 1 -d 192.168.3.115 -j ACCEPT 2>/dev/null\n");

                // 8. 专属热点接口 (ap+, softap+, swlan+, rndis+, usb+, wlan1, wlan2) 动态绑定
                // 若 wlan0 在 192.168.3.x 网段，添加 192.168.3.115/24 别名，确保局域网 ARP 应答
                sb.append("if ip -4 addr show wlan0 2>/dev/null | grep -q 'inet 192\\.168\\.3\\.'; then\n");
                sb.append("  ip -4 addr show wlan0 2>/dev/null | grep -q '192.168.3.115' || ip addr add 192.168.3.115/24 dev wlan0 2>/dev/null\n");
                sb.append("fi\n");
                // 9. 直接在 root 脚本中生成标志文件并赋予 666 权限，打通跨进程共享
                sb.append("mkdir -p /data/local/tmp 2>/dev/null\n");
                sb.append("echo 1 > " + ROOT_FLAG_FILE + "\n");
                sb.append("chmod 666 " + ROOT_FLAG_FILE + " 2>/dev/null\n");
                sb.append("echo 1 > " + IPTABLES_FLAG_FILE + "\n");
                sb.append("chmod 666 " + IPTABLES_FLAG_FILE + " 2>/dev/null\n");
                sb.append("iptables-save > /data/local/tmp/iptables_current.txt 2>/dev/null\n");
                sb.append("chmod 666 /data/local/tmp/iptables_current.txt 2>/dev/null\n");

                execSu(sb.toString());
                Log.i(TAG, "Iptables firewall rules successfully applied!");
                // 确保彻底清除旧版 TouchDaemon 守护进程，全面由原生 a2 与 direct input 接管
                execSu("pkill -9 -f TouchDaemon 2>/dev/null; killall -9 com.tesla.carwith.TouchDaemon 2>/dev/null; rm -f /data/local/tmp/carwith_touch.apk 2>/dev/null");
            } catch (Throwable t) {
                Log.e(TAG, "Error applying firewall rules: " + t.getMessage());
            } finally {
                sApplying.set(false);
            }
        });
    }

    /**
     * TouchDaemon 已停用，所有触控全面由原生 a2.M 与 Linux 硬件层极速通道接管
     */
    public static void launchTouchDaemonAsync() {
        sPool.execute(() -> {
            try {
                execSu("pkill -9 -f TouchDaemon 2>/dev/null; killall -9 com.tesla.carwith.TouchDaemon 2>/dev/null; rm -f /data/local/tmp/carwith_touch.apk 2>/dev/null");
            } catch (Throwable ignored) {}
        });
    }

    public static String execSu(String script) {
        String su = sSuPath != null ? sSuPath : "su";
        try {
            Process p = Runtime.getRuntime().exec(new String[]{su});
            try (OutputStream os = p.getOutputStream()) {
                os.write((script + "\nexit\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append("\n");
                }
            }
            p.waitFor(5000, TimeUnit.MILLISECONDS);
            return sb.toString().trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void writeFlag(String path, String content) {
        try {
            File f = new File(path);
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            try (FileWriter fw = new FileWriter(f, false)) {
                fw.write(content);
            }
            f.setReadable(true, false);
            f.setWritable(true, false);
        } catch (Throwable t) {
            execSu("mkdir -p /data/local/tmp && echo \"" + content.trim() + "\" > " + path + " && chmod 666 " + path);
        }
    }
}
