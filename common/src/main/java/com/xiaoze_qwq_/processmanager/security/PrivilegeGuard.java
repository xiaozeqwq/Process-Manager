package com.xiaoze_qwq_.processmanager.security;

import com.xiaoze_qwq_.processmanager.ProcessManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 进程权限防护（Privilege Guard）。
 *
 * <p>当服务器以高权限身份运行（Linux/macOS 的 root、Windows 的具管理员权限令牌）时，spawn 出去的受管进程
 * 会继承同等高权限，构成严重风险。本类的策略：</p>
 * <ul>
 *   <li>检测当前 JVM 是否以高权限运行。</li>
 *   <li>高权限且未确认 → 拒绝启动受管进程（失败关闭）。</li>
 *   <li>已确认（confirm）→ 尝试将受管进程降权到配置的低权限用户再启动；
 *       若该系统不支持降权或探测失败，则拒绝启动，且该 confirm 视为无效。</li>
 * </ul>
 *
 * <p>Windows 无法通过标准 Java 在 spawn 时安全剥离管理员令牌，故降权恒不可用，confirm 恒无效。</p>
 */
public final class PrivilegeGuard {

    private PrivilegeGuard() {
    }

    /** 合法低权限用户名：仅字母数字与 . _ -，且不以这些符号开头；拒绝任何 shell 元字符。 */
    private static final java.util.regex.Pattern VALID_USER =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_][A-Za-z0-9_.-]{0,31}$");

    /** 目标用户名是否合法（用于防止命令/参数注入）。 */
    public static boolean isValidUser(String user) {
        if (user == null) return false;
        String u = user.trim();
        if (u.equals("0") || u.equalsIgnoreCase("root")) return false;
        return VALID_USER.matcher(u).matches();
    }

    /** 评估结果。allowed=false 时调用方必须拒绝启动；若 dropPrefix 非空，则启动时需前置该命令段完成降权。 */
    public record Evaluation(boolean allowed, boolean elevated, boolean dropping,
                             List<String> dropPrefix, String reason) {
        static Evaluation allow(boolean elevated, boolean dropping, List<String> prefix, String reason) {
            return new Evaluation(true, elevated, dropping, prefix == null ? List.of() : prefix, reason);
        }

        static Evaluation block(boolean elevated, String reason) {
            return new Evaluation(false, elevated, false, List.of(), reason);
        }
    }

    /** 当前 JVM 是否以高权限运行（Linux/macOS root，或 Windows 已提权的管理员）。 */
    public static boolean isElevated() {
        if (isWindows()) {
            return isWindowsElevated();
        }
        return currentUid() == 0;
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** 该平台是否支持在 spawn 时降权。 */
    public static boolean dropSupported() {
        return !isWindows() && (hasCommand("runuser") || hasCommand("sudo") || hasCommand("su"));
    }

    /**
     * 评估是否允许启动受管进程。默认（未确认）时高权限直接拦截。
     *
     * @param confirmed   操作员是否已通过 console 指令确认“允许以高权限运行并尝试降权”。
     * @param targetUser  confirm 时指定的低权限用户。
     */
    public static Evaluation evaluate(boolean confirmed, String targetUser) {
        boolean elevated = isElevated();
        if (!elevated) {
            return Evaluation.allow(false, false, List.of(), "not elevated");
        }
        if (!confirmed) {
            return Evaluation.block(true,
                    "server is running with elevated privileges; refusing to start managed process");
        }
        if (!dropSupported()) {
            return Evaluation.block(true,
                    "elevated privileges and no privilege-drop mechanism available on this platform; confirm is ineffective");
        }
        String user = targetUser == null ? "" : targetUser.trim();
        if (user.isEmpty()) {
            return Evaluation.block(true, "no low-privilege user configured; confirm is ineffective");
        }
        if (!probeDrop(user)) {
            return Evaluation.block(true,
                    "privilege drop to user '" + user + "' is not feasible; confirm is ineffective");
        }
        List<String> prefix = buildDropPrefix(user);
        return Evaluation.allow(true, true, prefix,
                "elevated; will drop to low-privilege user '" + user + "'");
    }

    /** 校验目标用户可用于降权：必须是已存在的非 root 用户，且当前进程能切换到它。 */
    public static boolean probeDrop(String user) {
        if (!isValidUser(user)) {
            return false;
        }
        List<String> prefix = buildDropPrefix(user.trim());
        if (prefix.isEmpty()) return false;
        try {
            List<String> cmd = new ArrayList<>(prefix);
            cmd.add("id");
            cmd.add("-u");
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            boolean done = p.waitFor(5, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                return false;
            }
            if (p.exitValue() != 0) return false;
            String out = readAll(p);
            String uid = out.trim();
            // 必须是数字且非 0（root）
            return uid.matches("\\d+") && !uid.equals("0");
        } catch (Exception e) {
            return false;
        }
    }

    /** 构造在目标用户下执行命令的前缀（其后追加真实命令与参数）。 */
    public static List<String> buildDropPrefix(String user) {
        if (!isValidUser(user) || isWindows()) return List.of();
        String u = user.trim();
        List<String> prefix = new ArrayList<>();
        if (hasCommand("runuser")) {
            prefix.add("runuser");
            prefix.add("-u");
            prefix.add(u);
            prefix.add("--");
            return prefix;
        }
        if (hasCommand("sudo")) {
            prefix.add("sudo");
            prefix.add("-n");   // 非交互：无免密配置则直接失败，避免挂起
            prefix.add("-u");
            prefix.add(u);
            prefix.add("--");
            return prefix;
        }
        if (hasCommand("su")) {
            prefix.add("su");
            prefix.add("-s");
            prefix.add("/bin/sh");
            prefix.add(u);
            prefix.add("-c");
            // 注意：su -c 需要单个字符串命令；这里用占位，实际拼接在 applyToCommand 处理
            return prefix;
        }
        return List.of();
    }

    /**
     * 将降权前缀应用到实际命令列表。对 su 这种需要单一命令行字符串的实现做特殊拼接。
     */
    public static List<String> applyToCommand(String targetUser, List<String> command) {
        List<String> prefix = buildDropPrefix(targetUser);
        if (prefix.isEmpty()) return command;
        List<String> result = new ArrayList<>(prefix);
        if (prefix.get(0).equals("su")) {
            // su -s /bin/sh <user> -c "<cmd>"
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < command.size(); i++) {
                if (i > 0) sb.append(' ');
                sb.append(shellQuote(command.get(i)));
            }
            result.add(sb.toString());
            return result;
        }
        result.addAll(command);
        return result;
    }

    public static String describeElevation() {
        if (isWindows()) {
            return isWindowsElevated() ? "Windows administrator (elevated)" : "standard user";
        }
        long uid = currentUid();
        return uid == 0 ? "root (uid 0)" : "uid " + uid;
    }

    // ==================== 内部实现 ====================

    private static long currentUid() {
        try {
            Process p = new ProcessBuilder("id", "-u").redirectErrorStream(true).start();
            boolean done = p.waitFor(3, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                return -1;
            }
            String out = readAll(p).trim();
            return out.matches("\\d+") ? Long.parseLong(out) : -1;
        } catch (Exception e) {
            // 无法判定时按非高权限处理，避免误伤普通部署
            return -1;
        }
    }

    private static boolean isWindowsElevated() {
        // `net session` 仅在具备管理员权限令牌时返回 0。
        try {
            Process p = new ProcessBuilder("net", "session").redirectErrorStream(true).start();
            boolean done = p.waitFor(5, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** 命令可用性缓存：避免每次 evaluate/probe 都 spawn `which` 子进程。 */
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> COMMAND_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean hasCommand(String name) {
        if (name == null || name.isEmpty()) return false;
        return COMMAND_CACHE.computeIfAbsent(name, PrivilegeGuard::probeCommand);
    }

    private static boolean probeCommand(String name) {
        try {
            Process p = new ProcessBuilder(isWindows() ? "where" : "which", name)
                    .redirectErrorStream(true).start();
            boolean done = p.waitFor(3, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String readAll(Process p) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private static String shellQuote(String s) {
        if (s == null || s.isEmpty()) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** 记录统一的安全告警日志（供调用方复用）。 */
    public static void logBlocked(String instanceId, String reason) {
        ProcessManager.LOGGER.error("[SECURITY] instance {} blocked by privilege guard: {}", instanceId, reason);
    }
}
