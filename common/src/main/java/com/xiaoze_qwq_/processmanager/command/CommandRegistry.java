package com.xiaoze_qwq_.processmanager.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.xiaoze_qwq_.processmanager.*;
import com.xiaoze_qwq_.processmanager.config.Config;
import com.xiaoze_qwq_.processmanager.crypto.SecureChars;
import com.xiaoze_qwq_.processmanager.network.CookieGrantPacket;
import com.xiaoze_qwq_.processmanager.network.OpenStatusScreenPacket;
import com.xiaoze_qwq_.processmanager.security.PrivilegeGuard;
import com.xiaoze_qwq_.processmanager.ssh.SshServerHost;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry;
import org.apache.sshd.common.config.keys.KeyUtils;

import java.security.PublicKey;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public class CommandRegistry {

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        var base = Commands.literal("pm")
                .requires(src -> src.hasPermission(0) && !isCommandBlock(src));

        base.then(Commands.literal("verify")
                .then(Commands.argument("password", StringArgumentType.greedyString())
                        .executes(CommandRegistry::executeVerify)));

        base.then(Commands.literal("reload").executes(CommandRegistry::executeReload));

        base.then(Commands.literal("set")
                .then(Commands.literal("password")
                        .then(Commands.argument("password", StringArgumentType.greedyString())
                                .executes(CommandRegistry::executeSetPassword))
                        .then(Commands.literal("confirm")
                                .then(Commands.argument("password", StringArgumentType.greedyString())
                                        .executes(CommandRegistry::executeSetPasswordConfirm)))));

        base.then(Commands.literal("unset")
                .then(Commands.literal("password")
                        .executes(CommandRegistry::executeUnsetPassword)));

        base.then(Commands.literal("status").executes(CommandRegistry::executeStatusOverview));

        var authNode = Commands.literal("auth")
                .then(Commands.literal("list").executes(CommandRegistry::executeAuthList))
                .then(Commands.literal("grant")
                        .then(Commands.argument("player", StringArgumentType.word())
                                .then(Commands.argument("duration", StringArgumentType.word())
                                        .executes(CommandRegistry::executeAuthGrant))))
                .then(Commands.literal("grantuuid")
                        .then(Commands.argument("uuid", StringArgumentType.word())
                                .then(Commands.argument("duration", StringArgumentType.word())
                                        .executes(CommandRegistry::executeAuthGrantUuid))))
                .then(Commands.literal("revoke")
                        .then(Commands.argument("target", StringArgumentType.word())
                                .executes(CommandRegistry::executeAuthRevoke)));
        base.then(authNode);

        var instanceNode = Commands.argument("instance", StringArgumentType.word())
                .suggests((ctx, builder) -> {
                    // 仅对已授权者暴露实例名，避免未授权玩家枚举实例。
                    if (!requireAuthorized(ctx.getSource())) return builder.buildFuture();
                    for (ProcessInstance inst : InstanceManager.getInstance().getAllInstances()) {
                        builder.suggest(inst.getId());
                        builder.suggest(inst.getConfig().name);
                    }
                    return builder.buildFuture();
                })
                .executes(ctx -> executeInstanceHelp(ctx, getInstanceId(ctx)))
                .then(Commands.literal("start").executes(ctx -> executeStart(ctx, getInstanceId(ctx))))
                .then(Commands.literal("stop").executes(ctx -> executeStop(ctx, getInstanceId(ctx))))
                .then(Commands.literal("restart").executes(ctx -> executeRestart(ctx, getInstanceId(ctx))))
                .then(Commands.literal("forcestop").executes(ctx -> executeForceStop(ctx, getInstanceId(ctx))))
                .then(Commands.literal("status").executes(ctx -> executeStatus(ctx, getInstanceId(ctx))))
                .then(Commands.literal("set")
                        .then(Commands.literal("history")
                                .then(Commands.argument("lines", IntegerArgumentType.integer(1, 10000))
                                        .executes(ctx -> executeSetHistory(ctx, getInstanceId(ctx)))))
                        .then(Commands.literal("exitcode")
                                .then(Commands.argument("code", IntegerArgumentType.integer(0, 255))
                                        .executes(ctx -> executeSetExitCode(ctx, getInstanceId(ctx)))))
                        .then(Commands.literal("autorestart")
                                .then(Commands.literal("enable").executes(ctx -> executeSetAutoRestart(ctx, getInstanceId(ctx), true)))
                                .then(Commands.literal("disable").executes(ctx -> executeSetAutoRestart(ctx, getInstanceId(ctx), false))))
                        .then(Commands.literal("help").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.translatable("pm.set.help.title"), false);
                            return 1;
                        })))
                .then(Commands.literal("ssh")
                        .executes(ctx -> executeSshStatus(ctx, getInstanceId(ctx)))
                        .then(Commands.literal("enable").executes(ctx -> executeSshEnable(ctx, getInstanceId(ctx))))
                        .then(Commands.literal("disable").executes(ctx -> executeSshDisable(ctx, getInstanceId(ctx))))
                        .then(Commands.literal("setpassword")
                                .then(Commands.argument("password", StringArgumentType.greedyString())
                                        .executes(ctx -> executeSshSetPassword(ctx, getInstanceId(ctx)))))
                        .then(Commands.literal("auth")
                                .then(Commands.literal("password").executes(ctx -> executeSshSetAuthMode(
                                        ctx, getInstanceId(ctx), Config.SSH_AUTH_PASSWORD)))
                                .then(Commands.literal("publickey").executes(ctx -> executeSshSetAuthMode(
                                        ctx, getInstanceId(ctx), Config.SSH_AUTH_PUBLICKEY))))
                        .then(Commands.literal("keys").executes(ctx -> executeSshListKeys(ctx, getInstanceId(ctx))))
                        .then(Commands.literal("addkey")
                                .then(Commands.argument("key", StringArgumentType.greedyString())
                                        .executes(ctx -> executeSshAddKey(ctx, getInstanceId(ctx)))))
                        .then(Commands.literal("delkey")
                                .then(Commands.argument("index", IntegerArgumentType.integer(1))
                                        .executes(ctx -> executeSshDeleteKey(ctx, getInstanceId(ctx)))))
                        .then(Commands.literal("default")
                                .executes(ctx -> executeSshShowDefault(ctx, getInstanceId(ctx)))
                                .then(Commands.literal("set")
                                        .executes(ctx -> executeSshSetDefault(ctx, getInstanceId(ctx))))
                                .then(Commands.literal("clear")
                                        .executes(ctx -> executeSshClearDefault(ctx)))))
                .then(Commands.literal("integrity")
                        .executes(ctx -> executeIntegrityStatus(ctx, getInstanceId(ctx)))
                        .then(Commands.literal("trust")
                                .executes(ctx -> executeIntegrityTrustPrompt(ctx, getInstanceId(ctx)))
                                .then(Commands.literal("confirm")
                                        .executes(ctx -> executeIntegrityTrustConfirm(ctx, getInstanceId(ctx))))))
                .then(Commands.literal("privilege")
                        .executes(ctx -> executePrivilegeStatus(ctx, getInstanceId(ctx)))
                        .then(Commands.literal("confirm")
                                .then(Commands.argument("user", StringArgumentType.word())
                                        .executes(ctx -> executePrivilegeConfirm(ctx, getInstanceId(ctx),
                                                StringArgumentType.getString(ctx, "user")))))
                        .then(Commands.literal("revoke")
                                .executes(ctx -> executePrivilegeRevoke(ctx, getInstanceId(ctx)))));

        base.then(instanceNode);

        var menuNode = Commands.literal("menu")
                .executes(CommandRegistry::executeMenuStatus)
                .then(Commands.literal("status").executes(CommandRegistry::executeMenuStatus))
                .then(Commands.literal("setpassword")
                        .then(Commands.argument("password", StringArgumentType.greedyString())
                                .executes(CommandRegistry::executeMenuSetPassword)))
                .then(Commands.literal("clearpassword")
                        .executes(CommandRegistry::executeMenuClearPassword));
        base.then(menuNode);

        var hashNode = Commands.literal("hash")
                .executes(CommandRegistry::executeHashList)
                .then(Commands.literal("list").executes(CommandRegistry::executeHashList))
                .then(Commands.literal("set")
                        .then(Commands.argument("algorithm", StringArgumentType.word())
                                .executes(CommandRegistry::executeHashSet)));
        base.then(hashNode);
        base.executes(ctx -> {
            ctx.getSource().sendSuccess(() -> Component.translatable("pm.help.title"), false);
            return 1;
        });
        dispatcher.register(base);
    }

    private static boolean isCommandBlock(CommandSourceStack src) {
        return src.source instanceof net.minecraft.world.level.BaseCommandBlock;
    }

    private static String getInstanceId(CommandContext<CommandSourceStack> ctx) {
        // 原样返回实例参数（编号或名称），由 resolveInstance 统一解析
        return StringArgumentType.getString(ctx, "instance");
    }

    private static boolean isConsole(CommandSourceStack src) { return src.getEntity() == null; }

    /**
     * 授权校验：控制台（含 RCON/函数文件）直接放行；玩家必须已通过 /pm verify。
     * 本项目不实现细粒度权限位——授权即拥有全部 /pm 操作权限，故不接收 perm 参数。
     */
    private static boolean requireAuthorized(CommandSourceStack src) {
        if (isConsole(src)) return true;
        ServerPlayer player = src.getPlayer();
        if (player == null) return false;
        return SessionManager.getInstance().isAuthorized(player);
    }

    private static int executeVerify(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (isConsole(src)) {
            src.sendSuccess(() -> Component.translatable("pm.verify.console_info"), false);
            return 1;
        }
        ServerPlayer player = src.getPlayer();
        if (player == null) return 0;
        UUID uuid = player.getUUID();
        if (!Config.hasPassword()) {
            src.sendFailure(Component.translatable("pm.error.no_password"));
            return 0;
        }
        // 密码会作为命令参数明文进入日志：log-commands=true 时拒绝，避免密码泄露到服务器日志。
        if (ProcessManager.isLogCommandsEnabled()) {
            src.sendFailure(Component.translatable("pm.set.password.log_commands_warning"));
            return 0;
        }
        long remaining = Config.getVerifyLockRemaining(uuid);
        if (remaining > 0) {
            src.sendFailure(Component.translatable("pm.error.verify_locked", remaining / 1000));
            return 0;
        }
        char[] pwd = StringArgumentType.getString(ctx, "password").toCharArray();
        CompletableFuture.supplyAsync(() -> Config.verifyPasswordWithLock(uuid, pwd), Config.HASH_EXECUTOR)
                .whenComplete((ok, err) -> {
                    SecureChars.wipe(pwd);
                    if (err != null) {
                        ProcessManager.LOGGER.warn("Password verification failed unexpectedly", err);
                        ProcessManager.executeOnServerThread(() ->
                                src.sendFailure(Component.translatable("pm.error.wrong_password")));
                        return;
                    }
                    ProcessManager.executeOnServerThread(() -> {
                        if (ok) {
                            SessionManager mgr = SessionManager.getInstance();
                            mgr.grant(player, SessionManager.defaultDurationMs());
                            // 撤销旧令牌（5 秒内仍可用旧令牌换新），并签发新令牌下发给客户端
                            mgr.revokeCookiesFor(uuid);
                            try {
                                SessionManager.GrantedCookie granted = mgr.grantCookie(
                                        uuid,
                                        player.getGameProfile().getName(),
                                        SessionManager.serverAddressOf(player.getServer()),
                                        "",
                                        SessionManager.defaultDurationMs());
                                ProcessManager.sendToPlayer(player, new CookieGrantPacket(granted.token(), granted.expiresAt()));
                                src.sendSuccess(() -> Component.translatable("pm.verify.success"), false);
                            } catch (RuntimeException ex) {
                                ProcessManager.LOGGER.error("[SECURITY] Cookie issuance failed (fail-closed); "
                                        + "session granted without persistent token", ex);
                                src.sendSuccess(() -> Component.translatable("pm.verify.success"), false);
                            }
                        } else {
                            long lockRemaining = Config.getVerifyLockRemaining(uuid);
                            if (lockRemaining > 0) {
                                src.sendFailure(Component.translatable("pm.error.verify_locked", lockRemaining / 1000));
                            } else {
                                src.sendFailure(Component.translatable("pm.error.wrong_password"));
                            }
                        }
                    });
                });
        return 1;
    }

    private static int executeSetPassword(CommandContext<CommandSourceStack> ctx) {
        var src = ctx.getSource();
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.set.password.console_only"));
            return 0;
        }
        String pwd = StringArgumentType.getString(ctx, "password");
        String invalid = validatePmPassword(pwd);
        if (invalid != null) {
            src.sendFailure(Component.translatable(invalid));
            return 0;
        }
        if (ProcessManager.isLogCommandsEnabled()) {
            src.sendFailure(Component.translatable("pm.set.password.log_commands_warning"));
            return 0;
        }
        char[] pw = pwd.toCharArray();
        try {
            Config.setPassword(pw);
        } finally {
            SecureChars.wipe(pw);
        }
        ProcessManager.applyPasswordChange();
        src.sendSuccess(() -> Component.translatable("pm.set.password.success"), false);
        return 1;
    }

    private static int executeSetPasswordConfirm(CommandContext<CommandSourceStack> ctx) {
        var src = ctx.getSource();
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.set.password.console_only"));
            return 0;
        }
        String pwd = StringArgumentType.getString(ctx, "password");
        String invalid = validatePmPassword(pwd);
        if (invalid != null) {
            src.sendFailure(Component.translatable(invalid));
            return 0;
        }
        if (ProcessManager.isLogCommandsEnabled()) {
            ProcessManager.LOGGER.warn("Password was set via /pm set password confirm while log-commands=true. "
                    + "The password will be written to the server log. Consider setting log-commands=false.");
        }
        char[] pw = pwd.toCharArray();
        try {
            Config.setPassword(pw);
        } finally {
            SecureChars.wipe(pw);
        }
        ProcessManager.applyPasswordChange();
        src.sendSuccess(() -> Component.translatable("pm.set.password.success"), false);
        return 1;
    }

    /** 校验 PM 主密码规则；合法返回 null，否则返回错误文案键。 */
    private static String validatePmPassword(String pwd) {
        if (pwd == null || pwd.isEmpty()) return "pm.set.password.empty";
        if (pwd.length() < Config.MIN_PASSWORD_LENGTH || pwd.length() > Config.MAX_PASSWORD_LENGTH) {
            return "pm.set.password.invalid_length";
        }
        if (!pwd.equals(pwd.trim())) return "pm.set.password.blank_edges";
        for (int i = 0; i < pwd.length(); i++) {
            if (Character.isWhitespace(pwd.charAt(i))) return "pm.set.password.contains_whitespace";
        }
        return null;
    }

    /** 字符数组是否不含任何空白（SSH/菜单密码策略，避免生成 String 判空白）。 */
    private static boolean hasNoWhitespace(char[] chars) {
        for (char c : chars) {
            if (Character.isWhitespace(c)) return false;
        }
        return true;
    }

    private static int executeUnsetPassword(CommandContext<CommandSourceStack> ctx) {
        var src = ctx.getSource();
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.set.password.console_only"));
            return 0;
        }
        Config.clearPassword();
        ProcessManager.applyPasswordChange();
        src.sendSuccess(() -> Component.translatable("pm.unset.password.success"), false);
        return 1;
    }

    // ==================== /pm <instance> set ...（敏感配置写入，要求授权 + 控制台） ====================
    private static int executeSetHistory(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.common.console_only_console"));
            return 0;
        }
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        String iid = inst.getId();
        int lines = IntegerArgumentType.getInteger(ctx, "lines");
        Config.setInstanceField(iid, "historyLimit", lines);
        inst.getConfig().historyLimit = lines;
        inst.resizeBuffer(lines);
        src.sendSuccess(() -> Component.translatable("pm.set.history.value", lines), false);
        return 1;
    }

    private static int executeSetExitCode(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.common.console_only_console"));
            return 0;
        }
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        String iid = inst.getId();
        int code = IntegerArgumentType.getInteger(ctx, "code");
        Config.setInstanceField(iid, "exitCode", code);
        inst.getConfig().exitCode = code;
        src.sendSuccess(() -> Component.translatable("pm.set.exitcode.value", code), false);
        return 1;
    }

    private static int executeSetAutoRestart(CommandContext<CommandSourceStack> ctx, String id, boolean enabled)
            throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.common.console_only_console"));
            return 0;
        }
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        String iid = inst.getId();
        Config.setInstanceField(iid, "autoRestart", enabled);
        inst.getConfig().autoRestart = enabled;
        src.sendSuccess(() -> Component.translatable(enabled ? "pm.set.autorestart.on" : "pm.set.autorestart.off"), false);
        return 1;
    }

    private static int executeStatusOverview(CommandContext<CommandSourceStack> ctx) {
        var src = ctx.getSource();
        if (isConsole(src)) {
            src.sendSuccess(() -> Component.translatable("pm.status.overview.header"), false);
            final String pwdState = Config.hasPassword() ? "SET" : "NOT SET";
            src.sendSuccess(() -> Component.translatable("pm.status.overview.password", pwdState), false);
            src.sendSuccess(() -> Component.translatable("pm.status.overview.verify",
                    Config.getVerifyMaxAttempts(), Config.getVerifyLockoutSeconds()), false);
            src.sendSuccess(() -> Component.translatable("pm.status.overview.instances"), false);
            for (ProcessInstance inst : InstanceManager.getInstance().getAllInstances()) {
                final String status = inst.getStatusMonitor() != null
                        ? inst.getStatusMonitor().getFormattedStatus() : "n/a";
                src.sendSuccess(() -> Component.translatable("pm.status.overview.instance_line",
                        inst.getId(), String.valueOf(inst.getConfig().name),
                        inst.isRunning(), inst.getPid(), status), false);
            }
            src.sendSuccess(() -> Component.translatable("pm.status.overview.authorized"), false);
            for (var cookie : SessionManager.getInstance().listCookies()) {
                src.sendSuccess(() -> Component.translatable("pm.status.overview.authorized_line",
                        cookie.username(), cookie.uuid().toString(), cookie.expiresAt(),
                        Math.max(0, cookie.remainingMs()) / 1000, cookie.ip()), false);
            }
        } else {
            ServerPlayer player = src.getPlayer();
            if (player == null) return 0;
            boolean authorized = SessionManager.getInstance().isAuthorized(player);
            if (authorized) {
                var cookie = SessionManager.getInstance().getCookie(player.getUUID());
                long remaining = cookie != null ? Math.max(0, cookie.remainingMs()) / 1000 : 0;
                src.sendSuccess(() -> Component.translatable("pm.status.player_authorized", remaining), false);
            } else {
                src.sendFailure(Component.translatable("pm.status.player_unauthorized"));
            }
        }
        return 1;
    }

    private static int executeAuthList(CommandContext<CommandSourceStack> ctx) {
        var src = ctx.getSource();
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.auth.console_only"));
            return 0;
        }
        var cookies = SessionManager.getInstance().listCookies();
        if (cookies.isEmpty()) {
            src.sendSuccess(() -> Component.translatable("pm.auth.list.none"), false);
            return 1;
        }
        for (var cookie : cookies) {
            src.sendSuccess(() -> Component.translatable("pm.status.overview.authorized_line",
                    cookie.username(), cookie.uuid().toString(), cookie.expiresAt(),
                    Math.max(0, cookie.remainingMs()) / 1000, cookie.ip()), false);
        }
        return 1;
    }

    private static int executeAuthGrant(CommandContext<CommandSourceStack> ctx) {
        var src = ctx.getSource();
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.auth.console_only"));
            return 0;
        }
        String name = StringArgumentType.getString(ctx, "player");
        long durationMs = parseDuration(StringArgumentType.getString(ctx, "duration"));
        if (durationMs < 0) {
            src.sendFailure(Component.translatable("pm.auth.invalid_duration"));
            return 0;
        }
        ServerPlayer player = src.getServer().getPlayerList().getPlayerByName(name);
        if (player == null) {
            src.sendFailure(Component.translatable("pm.auth.player_not_found", name));
            return 0;
        }
        SessionManager.getInstance().grant(player, durationMs);
        src.sendSuccess(() -> Component.translatable("pm.auth.grant.success", name, durationMs / 1000), false);
        return 1;
    }

    private static int executeAuthGrantUuid(CommandContext<CommandSourceStack> ctx) {
        var src = ctx.getSource();
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.auth.console_only"));
            return 0;
        }
        String uuidStr = StringArgumentType.getString(ctx, "uuid");
        long durationMs = parseDuration(StringArgumentType.getString(ctx, "duration"));
        if (durationMs < 0) {
            src.sendFailure(Component.translatable("pm.auth.invalid_duration"));
            return 0;
        }
        UUID uuid;
        try {
            uuid = UUID.fromString(uuidStr);
        } catch (IllegalArgumentException e) {
            src.sendFailure(Component.translatable("pm.auth.invalid_uuid", uuidStr));
            return 0;
        }
        SessionManager.getInstance().grant(uuid, "", "", durationMs, "");
        src.sendSuccess(() -> Component.translatable("pm.auth.grantuuid.success", uuidStr, durationMs / 1000), false);
        return 1;
    }

    private static int executeAuthRevoke(CommandContext<CommandSourceStack> ctx) {
        var src = ctx.getSource();
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.auth.console_only"));
            return 0;
        }
        String target = StringArgumentType.getString(ctx, "target");
        UUID uuid;
        try {
            uuid = UUID.fromString(target);
        } catch (IllegalArgumentException e) {
            ServerPlayer player = src.getServer().getPlayerList().getPlayerByName(target);
            if (player == null) {
                src.sendFailure(Component.translatable("pm.auth.player_not_found", target));
                return 0;
            }
            uuid = player.getUUID();
        }
        final UUID finalUuid = uuid;
        if (!SessionManager.getInstance().hasCookie(finalUuid)) {
            src.sendSuccess(() -> Component.translatable("pm.auth.revoke.not_found"), false);
            return 1;
        }
        SessionManager.getInstance().revoke(finalUuid);
        SessionManager.getInstance().revokeCookiesFor(finalUuid);
        src.sendSuccess(() -> Component.translatable("pm.auth.revoke.success", finalUuid.toString()), false);
        return 1;
    }

    /**
     * 解析授权时长，支持 s/m/h/d 后缀与纯秒数。非法输入或超出上界（365 天）时返回 -1，
     * 由调用方明确报错，避免静默回退或 long 溢出后变成负数时长。
     */
    private static long parseDuration(String input) {
        if (input == null || input.isEmpty()) return SessionManager.defaultDurationMs();
        String s = input.trim().toLowerCase(Locale.ROOT);
        long multiplier = 1000L; // 纯数字按秒
        String numberPart = s;
        if (s.endsWith("s")) {
            multiplier = 1000L;
            numberPart = s.substring(0, s.length() - 1);
        } else if (s.endsWith("m")) {
            multiplier = 60_000L;
            numberPart = s.substring(0, s.length() - 1);
        } else if (s.endsWith("h")) {
            multiplier = 3_600_000L;
            numberPart = s.substring(0, s.length() - 1);
        } else if (s.endsWith("d")) {
            multiplier = 86_400_000L;
            numberPart = s.substring(0, s.length() - 1);
        }
        long value;
        try {
            value = Long.parseLong(numberPart);
        } catch (NumberFormatException e) {
            return -1L;
        }
        if (value <= 0) return -1L;
        long result;
        try {
            result = Math.multiplyExact(value, multiplier);
        } catch (ArithmeticException e) {
            return -1L;
        }
        if (result <= 0 || result > MAX_AUTH_DURATION_MS) return -1L;
        return result;
    }

    /** 授权时长上界：365 天。 */
    private static final long MAX_AUTH_DURATION_MS = 365L * 86_400_000L;

    private static int executeReload(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        if (!requireAuthorized(ctx.getSource())) return errorNoPermission(ctx);
        InstanceManager.getInstance().reloadInstances();
        ctx.getSource().sendSuccess(() -> Component.translatable("pm.reload.success"), false);
        return 1;
    }

    private static int executeStart(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        if (!requireAuthorized(ctx.getSource())) return errorNoPermission(ctx);
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        if (inst.isRunning()) {
            ctx.getSource().sendFailure(Component.translatable("pm.error.already_running"));
            return 0;
        }
        if (!inst.canStartNewOperation()) {
            warnOtherOperation(ctx, inst);
            return 0;
        }
        runAsyncLogged("start", inst.getId(), inst::start);
        ctx.getSource().sendSuccess(() -> Component.translatable("pm.start.success"), false);
        return 1;
    }

    private static int executeStop(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        if (!requireAuthorized(ctx.getSource())) return errorNoPermission(ctx);
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        if (!inst.isRunning()) {
            ctx.getSource().sendFailure(Component.translatable("pm.error.not_running"));
            return 0;
        }
        if (!inst.canStartNewOperation()) {
            warnOtherOperation(ctx, inst);
            return 0;
        }
        runAsyncLogged("stop", inst.getId(), () -> inst.stop(true));
        ctx.getSource().sendSuccess(() -> Component.translatable("pm.stop.success"), false);
        return 1;
    }

    private static int executeRestart(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        if (!requireAuthorized(ctx.getSource())) return errorNoPermission(ctx);
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        if (!inst.canStartNewOperation()) {
            warnOtherOperation(ctx, inst);
            return 0;
        }
        inst.restart();
        ctx.getSource().sendSuccess(() -> Component.translatable("pm.restart.success"), false);
        return 1;
    }

    private static int executeForceStop(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        if (!requireAuthorized(ctx.getSource())) return errorNoPermission(ctx);
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        if (!inst.canStartNewOperation()) {
            warnOtherOperation(ctx, inst);
            return 0;
        }
        runAsyncLogged("forcestop", inst.getId(), inst::forceStop);
        ctx.getSource().sendSuccess(() -> Component.translatable("pm.forcestop.success"), false);
        return 1;
    }

    private static int executeStatus(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        var player = src.getPlayer();
        // 玩家路径先做授权校验，避免未授权玩家通过 not_found / not_in_mode 差异枚举实例。
        if (player != null && !requireAuthorized(src)) return errorNoPermission(ctx);
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        if (player == null) {
            String status = inst.getStatusMonitor() != null ? inst.getStatusMonitor().getFormattedStatus() : "Monitor not available.";
            src.sendSuccess(() -> Component.literal(status), false);
        } else {
            ProcessManager.sendToPlayer(player, new OpenStatusScreenPacket(id));
        }
        return 1;
    }

    private static int executeInstanceHelp(CommandContext<CommandSourceStack> ctx, String id) {
        // 防止未授权玩家通过 is-not-exist 差异枚举实例：先做授权校验。
        if (!requireAuthorized(ctx.getSource())) return errorNoPermission(ctx);
        ctx.getSource().sendSuccess(() -> Component.translatable("pm.instance.help", id), false);
        return 1;
    }

    private static int executeSshStatus(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        String iid = inst.getId();
        Config.InstanceConfig cfg = inst.getConfig();
        String mode = Config.normalizeSshAuthMode(cfg.sshAuthMode);
        boolean hasPassword = cfg.sshPasswordHash != null && !cfg.sshPasswordHash.isEmpty();
        int keyCount = Config.countSshAuthorizedKeys(iid);
        boolean ready = Config.isSshAuthReady(cfg);
        boolean sshdRunning = SshServerHost.getPort() > 0;
        final String readyText = ready ? "ready" : "missing";
        final String pwdText = hasPassword ? "set" : "unset";
        final String serverText = sshdRunning ? "running" : "stopped";
        src.sendSuccess(() -> Component.translatable("pm.ssh.status", iid, cfg.sshEnabled, mode,
                readyText, pwdText, keyCount, serverText, SshServerHost.getActiveSessionCount(iid)), false);
        String name = cfg.name == null || cfg.name.isBlank() ? iid : cfg.name;
        src.sendSuccess(() -> Component.translatable("pm.ssh.connect", iid, name), false);
        if (Config.SSH_AUTH_PUBLICKEY.equals(mode)) {
            src.sendSuccess(() -> Component.translatable("pm.ssh.keys_file", Config.getSshAuthorizedKeysPath(iid)), false);
        }
        String defaultId = Config.getSshDefaultInstance();
        if (iid.equals(defaultId)) {
            src.sendSuccess(() -> Component.translatable("pm.ssh.default.is_default"), false);
        } else if (defaultId != null) {
            src.sendSuccess(() -> Component.translatable("pm.ssh.default.fallback", defaultId), false);
        } else {
            src.sendSuccess(() -> Component.translatable("pm.ssh.default.none"), false);
        }
        return 1;
    }

    private static int executeSshShowDefault(CommandContext<CommandSourceStack> ctx, String id)
            throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        String activeId = Config.getSshDefaultInstance();
        String configuredId = Config.getSshDefaultInstanceConfigured();
        String shown = activeId != null ? activeId : configuredId;
        Config.InstanceConfig cfg = shown == null ? null : Config.getInstanceConfig(shown);
        String name = cfg == null || cfg.name == null || cfg.name.isBlank() ? "" : " (" + cfg.name + ")";
        String suffix = activeId != null || shown == null ? ""
                : " [inactive: enable it with password auth to use the fallback]";
        final String shownText = shown == null ? "(none)" : shown + name + suffix;
        src.sendSuccess(() -> Component.translatable("pm.ssh.default.show", shownText), false);
        return 1;
    }

    private static int executeSshSetDefault(CommandContext<CommandSourceStack> ctx, String id)
            throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.ssh.console_only_default"));
            return 0;
        }
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        String iid = inst.getId();
        Config.InstanceConfig cfg = inst.getConfig();
        if (!cfg.sshEnabled) {
            src.sendFailure(Component.translatable("pm.ssh.enable_first", iid));
            return 0;
        }
        if (!Config.SSH_AUTH_PASSWORD.equals(Config.normalizeSshAuthMode(cfg.sshAuthMode))) {
            src.sendFailure(Component.translatable("pm.ssh.default.need_password"));
            return 0;
        }
        if (cfg.sshPasswordHash == null || cfg.sshPasswordHash.isEmpty()) {
            src.sendFailure(Component.translatable("pm.ssh.set_password_first", iid));
            return 0;
        }
        if (!Config.setSshDefaultInstance(iid)) {
            src.sendFailure(Component.translatable("pm.ssh.default.set_failed"));
            return 0;
        }
        ProcessManager.applySshConfigurationChange();
        src.sendSuccess(() -> Component.translatable("pm.ssh.default.set", iid), false);
        return 1;
    }

    private static int executeSshClearDefault(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.ssh.console_only_default"));
            return 0;
        }
        Config.clearSshDefaultInstance();
        ProcessManager.applySshConfigurationChange();
        src.sendSuccess(() -> Component.translatable("pm.ssh.default.cleared"), false);
        return 1;
    }

    private static int executeIntegrityStatus(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        Config.InstanceConfig cfg = inst.getConfig();
        Config.IntegrityConfig ic = cfg.integrity;
        final String state = ic != null && ic.enabled ? "enabled" : "disabled";
        final String mode = ic == null ? "exclude" : Config.normalizeIntegrityMode(ic.mode);
        final int patterns = ic == null || ic.patterns == null ? 0 : ic.patterns.size();
        src.sendSuccess(() -> Component.translatable("pm.integrity.status", inst.getId(), state, mode, patterns), false);
        return 1;
    }

    /**
     * 第一步：仅控制台可用，输出二次确认提示，不立即改动基线，避免误操作刷新信任。
     */
    private static int executeIntegrityTrustPrompt(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.integrity.console_only"));
            return 0;
        }
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        final String iid = inst.getId();
        src.sendSuccess(() -> Component.translatable("pm.integrity.trust_prompt", iid), false);
        return 1;
    }

    /**
     * 第二步：二次确认后强制重建基线，并写入审计日志（记录操作者=控制台、实例、动作）。
     */
    private static int executeIntegrityTrustConfirm(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.integrity.console_only"));
            return 0;
        }
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        final String iid = inst.getId();
        if (inst.isRunning()) {
            src.sendFailure(Component.translatable("pm.integrity.stop_before_trust", iid));
            return 0;
        }
        boolean ok = inst.refreshIntegrityBaseline();
        ProcessManager.LOGGER.info("[SECURITY][audit] integrity baseline trusted instance={} operator=console result={}",
                iid, ok ? "success" : "failure");
        if (ok) {
            src.sendSuccess(() -> Component.translatable("pm.integrity.trust_success"), false);
            return 1;
        }
        src.sendFailure(Component.translatable("pm.integrity.trust_failed"));
        return 0;
    }

    private static int executePrivilegeStatus(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        boolean elevated = PrivilegeGuard.isElevated();
        var cfg = inst.getConfig();
        final String elevation = PrivilegeGuard.describeElevation();
        final String confirmed = cfg.allowElevatedRun ? "yes" : "no";
        final String user = cfg.privilegedDropUser == null || cfg.privilegedDropUser.isBlank() ? "(none)" : cfg.privilegedDropUser;
        final String dropSupported = PrivilegeGuard.dropSupported() ? "yes" : "no";
        final boolean running = inst.isRunning();
        src.sendSuccess(() -> Component.translatable("pm.privilege.status",
                inst.getId(), elevation, String.valueOf(elevated), confirmed, user, dropSupported, String.valueOf(running)), false);
        return 1;
    }

    /**
     * 控制台确认：允许在高权限下启动（随后尝试降权到指定低权限用户）。仅控制台、需二次确认字符串“confirm”。
     * 这里直接执行探测：若降权不可行，则拒绝写入确认（confirm 无效）。
     */
    private static int executePrivilegeConfirm(CommandContext<CommandSourceStack> ctx, String id, String user)
            throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.privilege.console_only"));
            return 0;
        }
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        final String iid = inst.getId();
        if (!PrivilegeGuard.isElevated()) {
            src.sendFailure(Component.translatable("pm.privilege.not_elevated"));
            return 0;
        }
        if (!PrivilegeGuard.dropSupported()) {
            src.sendFailure(Component.translatable("pm.privilege.drop_unsupported"));
            return 0;
        }
        // 用户名合法性校验（防注入）：仅允许字母数字与 . _ -，且非 root。
        if (!PrivilegeGuard.isValidUser(user)) {
            ProcessManager.LOGGER.warn("[SECURITY][audit] privilege confirm rejected instance={} targetUser={} (invalid username)",
                    iid, user);
            src.sendFailure(Component.translatable("pm.privilege.invalid_user"));
            return 0;
        }
        // 探测降权是否真的可行；失败则 confirm 无效，拒绝写入。
        if (!PrivilegeGuard.probeDrop(user)) {
            ProcessManager.LOGGER.warn("[SECURITY][audit] privilege confirm rejected instance={} targetUser={} (drop not feasible)",
                    iid, user);
            src.sendFailure(Component.translatable("pm.privilege.probe_failed", user));
            return 0;
        }
        Config.setInstanceElevatedRun(iid, true, user);
        ProcessManager.LOGGER.warn("[SECURITY][audit] elevated-run confirmed instance={} dropUser={} operator=console", iid, user);
        src.sendSuccess(() -> Component.translatable("pm.privilege.confirmed", user), false);
        return 1;
    }

    private static int executePrivilegeRevoke(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.privilege.console_only"));
            return 0;
        }
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        final String iid = inst.getId();
        Config.setInstanceElevatedRun(iid, false, "");
        ProcessManager.LOGGER.info("[SECURITY][audit] elevated-run confirmation revoked instance={} operator=console", iid);
        src.sendSuccess(() -> Component.translatable("pm.privilege.revoked"), false);
        return 1;
    }

    private static int executeSshEnable(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        String iid = inst.getId();
        Config.InstanceConfig cfg = inst.getConfig();
        if (!Config.isSshAuthReady(cfg)) {
            if (Config.SSH_AUTH_PUBLICKEY.equals(Config.normalizeSshAuthMode(cfg.sshAuthMode))) {
                src.sendFailure(Component.translatable("pm.ssh.add_key_first", iid));
            } else {
                src.sendFailure(Component.translatable("pm.ssh.set_password_hint", iid));
            }
            return 0;
        }
        if (inst.isRunning() || !inst.canStartNewOperation()) {
            src.sendFailure(Component.translatable("pm.ssh.stop_before_enable"));
            return 0;
        }
        boolean wasEnabled = cfg.sshEnabled;
        if (!Config.setInstanceSshEnabled(iid, true)) {
            src.sendFailure(Component.translatable("pm.ssh.enable_failed", iid));
            return 0;
        }
        ProcessManager.applySshConfigurationChange();
        if (SshServerHost.getPort() <= 0) {
            // 仅在本次由禁用转为启用时才回滚，避免把原本已启用的实例误关。
            if (!wasEnabled) {
                Config.setInstanceSshEnabled(iid, false);
                ProcessManager.applySshConfigurationChange();
            }
            src.sendFailure(Component.translatable("pm.ssh.start_failed"));
            return 0;
        }
        String name = cfg.name == null || cfg.name.isBlank() ? null : cfg.name;
        String hint = name == null || name.equals(iid)
                ? iid + "@<host>"
                : iid + "@<host> or " + name + "@<host>";
        src.sendSuccess(() -> Component.translatable("pm.ssh.enabled", iid, hint), false);
        return 1;
    }

    private static int executeSshDisable(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        String iid = inst.getId();
        if (inst.isRunning() || !inst.canStartNewOperation()) {
            src.sendFailure(Component.translatable("pm.ssh.stop_before_disable"));
            return 0;
        }
        boolean wasEnabled = inst.getConfig().sshEnabled;
        Config.setInstanceSshEnabled(iid, false);
        if (wasEnabled) {
            ProcessManager.applySshConfigurationChange();
        }
        src.sendSuccess(() -> Component.translatable("pm.ssh.disabled", iid), false);
        return 1;
    }

    private static int executeSshSetPassword(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.ssh.console_only_password"));
            return 0;
        }
        if (ProcessManager.isLogCommandsEnabled()) {
            src.sendFailure(Component.translatable("pm.set.password.log_commands_warning"));
            return 0;
        }
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        String iid = inst.getId();
        char[] password = StringArgumentType.getString(ctx, "password").toCharArray();
        try {
            if (password.length < 12 || password.length > 64 || !hasNoWhitespace(password)) {
                src.sendFailure(Component.translatable("pm.ssh.password_policy"));
                return 0;
            }
            if (!Config.setInstanceSshPassword(iid, password)) {
                src.sendFailure(Component.translatable("pm.ssh.password_failed"));
                return 0;
            }
        } finally {
            SecureChars.wipe(password);
        }
        Config.InstanceConfig cfg = Config.getInstanceConfig(iid);
        if (cfg != null && cfg.sshEnabled
                && Config.SSH_AUTH_PASSWORD.equals(Config.normalizeSshAuthMode(cfg.sshAuthMode))) {
            ProcessManager.disconnectSshSessions(iid);
        }
        src.sendSuccess(() -> Component.translatable("pm.ssh.password_set", iid, Config.getHashAlgorithm()), false);
        return 1;
    }

    private static int executeSshSetAuthMode(CommandContext<CommandSourceStack> ctx, String id, String mode)
            throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.ssh.console_only_authmode"));
            return 0;
        }
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        String iid = inst.getId();
        if (inst.isRunning() || !inst.canStartNewOperation()) {
            src.sendFailure(Component.translatable("pm.ssh.stop_before_authmode"));
            return 0;
        }
        Config.InstanceConfig cfg = inst.getConfig();
        if (Config.SSH_AUTH_PUBLICKEY.equals(mode) && Config.isSshDefaultInstance(iid)) {
            src.sendFailure(Component.translatable("pm.ssh.default.keep_password"));
            return 0;
        }
        if (Config.SSH_AUTH_PUBLICKEY.equals(mode) && Config.countSshAuthorizedKeys(iid) == 0) {
            src.sendFailure(Component.translatable("pm.ssh.add_key_first", iid));
            return 0;
        }
        if (Config.SSH_AUTH_PASSWORD.equals(mode)
                && (cfg.sshPasswordHash == null || cfg.sshPasswordHash.isEmpty())) {
            src.sendFailure(Component.translatable("pm.ssh.set_password_hint", iid));
            return 0;
        }
        if (!Config.setInstanceSshAuthMode(iid, mode)) {
            src.sendFailure(Component.translatable("pm.ssh.authmode_failed", iid));
            return 0;
        }
        Config.InstanceConfig updated = Config.getInstanceConfig(iid);
        if (updated != null && updated.sshEnabled) {
            ProcessManager.applySshConfigurationChange();
            ProcessManager.disconnectSshSessions(iid);
        }
        src.sendSuccess(() -> Component.translatable("pm.ssh.authmode_set", iid, mode), false);
        return 1;
    }

    private static int executeSshListKeys(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        String iid = inst.getId();
        List<String> keys = Config.readSshAuthorizedKeys(iid);
        if (keys.isEmpty()) {
            src.sendSuccess(() -> Component.translatable("pm.ssh.keys.none", iid, iid), false);
            return 1;
        }
        for (int i = 0; i < keys.size(); i++) {
            int index = i + 1;
            String line = keys.get(i);
            String summary;
            try {
                AuthorizedKeyEntry entry = AuthorizedKeyEntry.parseAuthorizedKeyEntry(line);
                PublicKey key = entry == null ? null : entry.resolvePublicKey(null, null, null);
                String comment = entry == null || entry.getComment() == null || entry.getComment().isBlank()
                        ? "" : " " + entry.getComment();
                summary = entry == null || key == null
                        ? Component.translatable("pm.ssh.key.unparsable").getString()
                        : entry.getKeyType() + " " + KeyUtils.getFingerPrint(key) + comment;
            } catch (Exception e) {
                summary = Component.translatable("pm.ssh.key.unparsable").getString();
            }
            String rendered = summary;
            src.sendSuccess(() -> Component.literal(index + ": " + rendered), false);
        }
        return 1;
    }

    private static int executeSshAddKey(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.ssh.console_only_addkey"));
            return 0;
        }
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        String iid = inst.getId();
        String raw = StringArgumentType.getString(ctx, "key");
        AuthorizedKeyEntry entry;
        PublicKey key;
        try {
            entry = AuthorizedKeyEntry.parseAuthorizedKeyEntry(raw);
            if (entry == null) throw new IllegalArgumentException("empty key");
            key = entry.resolvePublicKey(null, null, null);
        } catch (Exception e) {
            src.sendFailure(Component.translatable("pm.ssh.key.invalid"));
            return 0;
        }
        if (key == null) {
            src.sendFailure(Component.translatable("pm.ssh.key.invalid"));
            return 0;
        }
        if (!Config.addSshAuthorizedKey(iid, entry.toString())) {
            src.sendFailure(Component.translatable("pm.ssh.key.duplicate"));
            return 0;
        }
        SshServerHost.invalidateKeyCache(iid);
        String fingerprint = KeyUtils.getFingerPrint(key);
        String keyType = entry.getKeyType();
        int total = Config.countSshAuthorizedKeys(iid);
        src.sendSuccess(() -> Component.translatable("pm.ssh.key.added", keyType, fingerprint, iid, total), false);
        return 1;
    }

    private static int executeSshDeleteKey(CommandContext<CommandSourceStack> ctx, String id) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.ssh.console_only_delkey"));
            return 0;
        }
        ProcessInstance inst = resolveInstance(ctx, id);
        if (inst == null) return 0;
        String iid = inst.getId();
        int index = IntegerArgumentType.getInteger(ctx, "index");
        if (!Config.removeSshAuthorizedKey(iid, index)) {
            src.sendFailure(Component.translatable("pm.ssh.key.not_found", index));
            return 0;
        }
        SshServerHost.invalidateKeyCache(iid);
        Config.InstanceConfig cfg = Config.getInstanceConfig(iid);
        boolean noKeysLeft = Config.countSshAuthorizedKeys(iid) == 0;
        if (noKeysLeft && cfg != null && cfg.sshEnabled
                && Config.SSH_AUTH_PUBLICKEY.equals(Config.normalizeSshAuthMode(cfg.sshAuthMode))) {
            if (!inst.isRunning() && inst.canStartNewOperation()) {
                Config.setInstanceSshEnabled(iid, false);
                ProcessManager.applySshConfigurationChange();
                src.sendSuccess(() -> Component.translatable("pm.ssh.key.removed_disabled", index, iid), false);
                return 1;
            }
            src.sendSuccess(() -> Component.translatable("pm.ssh.key.removed_reject", index, iid), false);
            return 1;
        }
        src.sendSuccess(() -> Component.translatable("pm.ssh.key.removed", index, iid), false);
        return 1;
    }

    private static int executeMenuStatus(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        boolean enabled = Config.hasMenuPassword();
        int sessions = SshServerHost.getActiveSessionCount(SshServerHost.MENU_SESSION_ID);
        String connectHint = Component.translatable(
                enabled ? "pm.menu.connect_enabled" : "pm.menu.connect_disabled").getString();
        final String menuState = enabled ? "enabled" : "disabled";
        src.sendSuccess(() -> Component.translatable("pm.menu.status", menuState,
                Config.getHashAlgorithm(), sessions), false);
        src.sendSuccess(() -> Component.literal(connectHint), false);
        src.sendSuccess(() -> Component.translatable("pm.menu.capabilities"), false);
        return 1;
    }

    private static int executeMenuSetPassword(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.menu.console_only_password"));
            return 0;
        }
        if (ProcessManager.isLogCommandsEnabled()) {
            src.sendFailure(Component.translatable("pm.menu.log_commands"));
            return 0;
        }
        char[] password = StringArgumentType.getString(ctx, "password").toCharArray();
        try {
            if (password.length < 12 || password.length > 64 || !hasNoWhitespace(password)) {
                src.sendFailure(Component.translatable("pm.menu.password_policy"));
                return 0;
            }
            if (!Config.setMenuPassword(password)) {
                src.sendFailure(Component.translatable("pm.menu.password_failed"));
                return 0;
            }
        } finally {
            SecureChars.wipe(password);
        }
        SshServerHost.disconnectInstance(SshServerHost.MENU_SESSION_ID);
        ProcessManager.applySshConfigurationChange();
        src.sendSuccess(() -> Component.translatable("pm.menu.password_set", Config.getHashAlgorithm()), false);
        return 1;
    }

    private static int executeMenuClearPassword(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.menu.console_only_clear"));
            return 0;
        }
        Config.clearMenuPassword();
        SshServerHost.disconnectInstance(SshServerHost.MENU_SESSION_ID);
        ProcessManager.applySshConfigurationChange();
        src.sendSuccess(() -> Component.translatable("pm.menu.password_cleared"), false);
        return 1;
    }

    private static int executeHashList(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        String current = Config.getHashAlgorithm();
        List<String> ids = Config.getRegisteredHashAlgorithms();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) sb.append(", ");
            String id = ids.get(i);
            sb.append(id.equals(current) ? id + " (default)" : id);
        }
        final String listText = sb.toString();
        src.sendSuccess(() -> Component.translatable("pm.hash.list.header", listText), false);
        src.sendSuccess(() -> Component.translatable("pm.hash.list.note"), false);
        return 1;
    }

    private static int executeHashSet(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        var src = ctx.getSource();
        if (!requireAuthorized(src)) return errorNoPermission(ctx);
        if (!isConsole(src)) {
            src.sendFailure(Component.translatable("pm.hash.console_only"));
            return 0;
        }
        String algorithm = StringArgumentType.getString(ctx, "algorithm");
        if (!Config.setHashAlgorithm(algorithm)) {
            src.sendFailure(Component.translatable("pm.hash.unknown", algorithm));
            return 0;
        }
        src.sendSuccess(() -> Component.translatable("pm.hash.set", Config.getHashAlgorithm()), false);
        return 1;
    }


    // 辅助方法：解析实例ID，如果不是数字则按名称查找，找不到发送错误
    private static ProcessInstance resolveInstance(CommandContext<CommandSourceStack> ctx, String id) {
        ProcessInstance inst = InstanceManager.getInstance().getInstance(id);
        if (inst == null) {
            inst = InstanceManager.getInstance().getInstanceByName(id);
        }
        if (inst == null) {
            ctx.getSource().sendFailure(Component.translatable("pm.error.instance_not_found", id));
        }
        return inst;
    }

    // 当有其他操作进行时，发送警告
    private static void warnOtherOperation(CommandContext<CommandSourceStack> ctx, ProcessInstance inst) {
        ctx.getSource().sendFailure(Component.translatable("pm.error.other_operation", inst.getId()));
    }

    private static int errorNoPermission(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().sendFailure(Component.translatable("pm.error.not_in_mode"));
        return 0;
    }

    /** 异步执行实例操作，并把异常记录到日志，避免启动/停止失败被静默吞掉。 */
    private static void runAsyncLogged(String action, String instanceId, Runnable task) {
        CompletableFuture.runAsync(task).whenComplete((v, err) -> {
            if (err != null) {
                ProcessManager.LOGGER.warn("[{}] {} operation failed", instanceId, action, err);
            }
        });
    }
}
