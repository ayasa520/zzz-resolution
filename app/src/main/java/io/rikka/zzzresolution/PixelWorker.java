package io.rikka.zzzresolution;

import android.system.Os;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.LinkOption;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.regex.Pattern;

import io.rikka.zzzresolution.AutoWatcher.Pending;
import io.rikka.zzzresolution.AutoWatcher.WatchState;
import io.rikka.zzzresolution.RenderScale.DisplayState;
import io.rikka.zzzresolution.RenderScale.ResizeOverride;
import io.rikka.zzzresolution.RenderScale.Size;

/** Runs via Shizuku, ADB or Root. Only the watcher reads game logs. No game files are modified. */
public final class PixelWorker {
    static final String GAME_GLOBAL = "com.HoYoverse.Nap";
    static final String GAME_CN = "com.miHoYo.Nap";
    static final String GAME_BILIBILI = "com.miHoYo.Nap.bilibili";
    static final List<String> GAMES = List.of(GAME_GLOBAL, GAME_CN, GAME_BILIBILI);
    static final String PREFIX = "ZZZ_SCALE ";

    private static final String COMPAT_FORCE_RESIZE = "FORCE_RESIZE_APP";
    private static final String WORKER_LOCK = "/data/local/tmp/zzz-scale-worker.lock";
    private static final Pattern COMPONENT = Pattern.compile("^[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+$");

    private static String command(String... arguments) throws Exception {
        Process process = new ProcessBuilder(arguments).redirectErrorStream(true).start();
        StringBuilder text = new StringBuilder();
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null;) text.append(line).append('\n');
        }
        int code = process.waitFor();
        if (code != 0) throw new IOException(arguments[0] + " 执行失败(" + code + ") " + text.toString().trim());
        return text.toString().trim();
    }

    private static String commandIgnoreError(String... arguments) {
        try {
            return command(arguments);
        } catch (Exception ignored) {
            return "";
        }
    }

    static String validatePackage(String pkg) throws IOException {
        if (pkg == null || pkg.isEmpty()) return GAME_GLOBAL;
        if (!GAMES.contains(pkg)) throw new IOException("不支持的包名 " + pkg);
        return pkg;
    }

    private static boolean installed(int user, String pkg) {
        String out = commandIgnoreError("pm", "path", "--user", Integer.toString(user), pkg);
        return out.contains("package:/");
    }

    private static String resolveLaunchComponent(int user, String pkg) throws Exception {
        String out = command("cmd", "package", "resolve-activity", "--brief",
                "--user", Integer.toString(user),
                "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER",
                pkg);
        String[] lines = out.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String candidate = lines[i].trim();
            if (candidate.startsWith(pkg + "/") && COMPONENT.matcher(candidate).matches()) {
                return candidate;
            }
        }
        throw new IOException("无法解析游戏启动入口 " + pkg);
    }

    static int findGamePid(String listing, int user, String pkg) {
        // A cloned app or a work profile may have a second process with the same package name.
        for (String line : listing.split("\\R")) {
            if (!line.contains(pkg)) continue;
            String[] fields = line.trim().split("\\s+", 3);
            if (fields.length != 3 || !fields[2].equals(pkg)) continue;
            if (Integer.parseInt(fields[1]) / 100000 == user) return Integer.parseInt(fields[0]);
        }
        return 0;
    }

    private static int runningPid(int user, String pkg) throws Exception {
        return findGamePid(command("ps", "-A", "-o", "PID,UID,NAME"), user, pkg);
    }

    private static int awaitLaunch(int user, String pkg) throws Exception {
        for (int attempt = 0; attempt < 10; attempt++) {
            int pid = runningPid(user, pkg);
            if (pid > 0) return pid;
            Thread.sleep(100);
        }
        return 0; // Slow starts are still covered by the watcher.
    }

    private static boolean isGameFocused(String pkg) {
        String dump = commandIgnoreError("dumpsys", "window", "displays");
        if (dump.contains("mCurrentFocus=Window")) {
            return Pattern.compile("mCurrentFocus=Window\\{[^}]*\\s+" + Pattern.quote(pkg) + "/")
                    .matcher(dump).find();
        }
        if (!dump.contains("mFocusedApp=ActivityRecord")) {
            dump = commandIgnoreError("dumpsys", "activity", "activities");
        }
        return Pattern.compile("(?:mFocusedApp=|mResumedActivity:|topResumedActivity=).*?\\s+"
                + Pattern.quote(pkg) + "/").matcher(dump).find();
    }

    private static void stopGame(int user, String pkg) throws Exception {
        if (runningPid(user, pkg) == 0) return;
        command("am", "force-stop", "--user", Integer.toString(user), pkg);
        for (int attempt = 0; attempt < 25; attempt++) {
            if (runningPid(user, pkg) == 0) return;
            Thread.sleep(150);
        }
        throw new IOException("未能停止游戏，请退出后重试");
    }

    private static void goHome(int user) {
        String res = commandIgnoreError("am", "start", "--user", Integer.toString(user),
                "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.HOME");
        if (res.isEmpty() || res.contains("Error")) {
            commandIgnoreError("input", "keyevent", "KEYCODE_HOME");
        }
    }

    private static void startActivity(int user, String component) throws Exception {
        String res = commandIgnoreError("am", "start", "--user", Integer.toString(user),
                "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER",
                "-f", "0x10200000", "-n", component);
        if (res.isEmpty() || res.contains("Error")) {
            res = command("am", "start", "--user", Integer.toString(user), "-n", component);
            if (res.contains("Error")) throw new IOException(res);
        }
    }

    private static DisplayState screen() throws Exception {
        return RenderScale.parseWmSize(command("wm", "size"));
    }

    private static ResizeOverride resizeOverride(String pkg) {
        return RenderScale.parseResizeOverride(commandIgnoreError("dumpsys", "platform_compat"), pkg);
    }

    private static void undoResize(Pending pending) {
        String action = pending.resizeBefore().undoCommand();
        if (!"keep".equals(action) && resizeOverride(pending.pkg()) == ResizeOverride.ENABLED) {
            // A normal compat reset would kill the very process whose scale we want to retain.
            commandIgnoreError("am", "compat", action, "--no-kill", COMPAT_FORCE_RESIZE, pending.pkg());
        }
    }

    private static JSONObject snapshot(int uid, int user, String pkg, boolean changed) throws Exception {
        DisplayState display = screen();
        WatchState state = AutoWatcher.readState();
        Pending pending = state == null ? null : state.pending();
        boolean owned = pending != null && pending.belongsTo(user, pkg);
        boolean temporary = owned && pending.matches(display);
        boolean watching = temporary && AutoWatcher.isActive(state);
        ResizeOverride resize = resizeOverride(pkg);
        boolean enabled = resize == ResizeOverride.ENABLED;
        // Android 11 may expose only the developer option. It affects all apps, so never write it.
        boolean resizeWarning = !enabled && (temporary || resize == ResizeOverride.UNAVAILABLE)
                && !"1".equals(commandIgnoreError("settings", "get", "global", "force_resizable_activities"));
        Size base = pending != null && pending.matches(display) ? pending.original(display).current() : display.current();
        int pid = runningPid(user, pkg);
        int activePercent = owned ? RenderScale.DEFAULT : AutoWatcher.activePercentFor(pkg, pid);
        Size over = display.isOverridden() ? display.override() : null;
        return new JSONObject()
                .put("uid", uid)
                .put("pkg", pkg)
                .put("percent", temporary ? pending.percent() : activePercent)
                .put("activePercent", activePercent)
                .put("changed", changed)
                .put("running", pid > 0)
                .put("forceResize", enabled)
                .put("resizeWarning", resizeWarning)
                .put("watching", watching)
                .put("logReadable", watching && AutoWatcher.hasReadableLog(uid, user, pkg))
                .put("temporary", temporary)
                .put("baseW", base.width())
                .put("baseH", base.height())
                .put("physW", display.physical().width())
                .put("physH", display.physical().height())
                .put("overrideW", over == null ? 0 : over.width())
                .put("overrideH", over == null ? 0 : over.height());
    }

    /** Restore only our own temporary size. A later change made by the user always wins. */
    private static boolean restoreDisplay(WatchState state) throws Exception {
        Pending pending = state.pending();
        DisplayState current = screen();
        if (!state.equals(AutoWatcher.readState())) return false;
        boolean changed = pending.matches(current);
        if (changed) {
            command("wm", "size", pending.restoreArg());
            if (!pending.restoreArg().equals(screen().restoreArg())) {
                throw new IOException("系统未恢复原有屏幕尺寸，请点“读取”后重试");
            }
        }
        undoResize(pending);
        AutoWatcher.clear(state);
        return changed;
    }

    private static void launch(int uid, int user, String pkg, int percent, boolean taa) throws Exception {
        String component = resolveLaunchComponent(user, pkg);
        WatchState old = AutoWatcher.readState();
        DisplayState before = screen();
        boolean previousLaunch = old != null && old.pending() != null && old.pending().matches(before);
        if (previousLaunch && !old.pending().belongsTo(user, pkg)) {
            throw new IOException("另一个区服正在使用临时尺寸，请先切回 " + old.pending().pkg() + " 恢复全屏");
        }
        stopGame(user, pkg);
        if (old != null && old.pending() != null) {
            // Finish the old transaction before starting another. If spawning the new watcher
            // fails we must not leave the first temporary size behind with no recovery data.
            restoreDisplay(AutoWatcher.reserve(old.pending()));
            before = screen();
        }
        AutoWatcher.clearActive(pkg);
        if (percent == RenderScale.DEFAULT) {
            // Start at the original display size. The game will choose its own render scale.
            startActivity(user, component);
            awaitLaunch(user, pkg);
            return;
        }
        Size boot = RenderScale.overrideSize(before.current(), percent, taa);
        if (boot.equals(before.current())) {
            startActivity(user, component);
            AutoWatcher.recordActive(awaitLaunch(user, pkg), percent, pkg);
            return;
        }

        Pending pending = new Pending(user, pkg, percent, boot, before.isOverridden() ? before.override() : null,
                resizeOverride(pkg));
        WatchState reservation = AutoWatcher.reserve(pending);
        try {
            if (!"keep".equals(pending.resizeBefore().undoCommand())) {
                // Some ROMs lack this per-app flag. Allow a launch if the game handles resizing
                // itself. The watcher checks the PID again after switching back.
                commandIgnoreError("am", "compat", "enable", "--no-kill", COMPAT_FORCE_RESIZE, pkg);
            }
            AutoWatcher.start(reservation, uid, component);
            if (!before.current().equals(screen().current())) {
                throw new IOException("启动前屏幕尺寸已变化，请重新读取");
            }
            command("wm", "size", boot.toWmArg());
            Thread.sleep(300);
            if (!pending.matches(screen())) throw new IOException("系统未应用临时屏幕尺寸 " + boot.toWmArg());
            startActivity(user, component);
            awaitLaunch(user, pkg);
        } catch (Exception error) {
            WatchState current = AutoWatcher.readState();
            if (current != null && reservation.token().equals(current.token())) {
                restoreDisplay(AutoWatcher.reserve(pending));
                AutoWatcher.clearActive(pkg);
            }
            throw error;
        }
    }

    private static boolean recover(int user, String pkg, boolean resume) throws Exception {
        WatchState state = AutoWatcher.readState();
        Pending pending = state == null ? null : state.pending();
        boolean changed = false;
        boolean managed = pending != null && pending.belongsTo(user, pkg);
        if (managed) {
            WatchState manual = AutoWatcher.reserve(pending);
            int pid = runningPid(user, pkg);
            if (pending.matches(screen()) && pid > 0 && isGameFocused(pkg)) {
                goHome(user);
                Thread.sleep(1500);
            }
            changed = restoreDisplay(manual);
            if (!changed) AutoWatcher.clearActive(pkg);
            if (resume && changed && pid > 0) {
                Thread.sleep(1200);
                if (runningPid(user, pkg) == pid) {
                    startActivity(user, resolveLaunchComponent(user, pkg));
                    AutoWatcher.recordActive(pid, pending.percent(), pkg);
                }
            }
        }
        if (!resume) {
            AutoWatcher.clearActive(pkg);
            if (!managed && resizeOverride(pkg) == ResizeOverride.ENABLED) {
                command("am", "compat", "reset", "--no-kill", COMPAT_FORCE_RESIZE, pkg);
                changed = true;
            }
        }
        return changed;
    }

    static String execute(int user, String pkg, String action, int percent, boolean taa) {
        try {
            if (user < 0) throw new IOException("无效的 Android 用户");
            int uid = Os.getuid();
            if (uid != 0 && uid != 2000) throw new IOException("需要 Shizuku 或 Root 授权");
            String targetPkg = validatePackage(pkg);
            if (!installed(user, targetPkg) && !"restore".equals(action)) {
                throw new IOException("当前用户未安装目标游戏 " + targetPkg);
            }

            if ("status".equals(action)) return snapshot(uid, user, targetPkg, false).toString();

            // The tile, CLI and Shizuku may run in different processes. Serialize the read of
            // the original size and the handoff to the watcher before touching either game.
            try (FileChannel channel = FileChannel.open(Paths.get(WORKER_LOCK), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock lock = channel.tryLock()) {
                if (lock == null) throw new IOException("正在处理其他分辨率操作，请稍后重试");
                if (uid == 0) Os.chown(WORKER_LOCK, 2000, 2000);
                Os.chmod(WORKER_LOCK, 0600);
                boolean changed = switch (action) {
                    case "launch", "apply", "normal" -> {
                        boolean normal = "normal".equals(action);
                        if (!normal) RenderScale.validatePercent(percent);
                        launch(uid, user, targetPkg, normal ? RenderScale.DEFAULT : percent, taa);
                        yield true;
                    }
                    case "resume", "restore" -> recover(user, targetPkg, action.equals("resume"));
                    default -> throw new IOException("无效操作 " + action);
                };
                return snapshot(uid, user, targetPkg, changed).toString();
            }
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.toString() : e.getMessage();
            return "{\"error\":" + JSONObject.quote(message) + "}";
        }
    }

    public static void main(String[] args) {
        if (args.length == 3) {
            System.out.println(PREFIX + execute(Integer.parseInt(args[0]), GAME_GLOBAL, args[1],
                    Integer.parseInt(args[2]), true));
        } else if (args.length == 4 || args.length == 5) {
            boolean taa = args.length == 4 || switch (args[4]) {
                case "taa" -> true;
                case "smaa", "off" -> false;
                default -> throw new IllegalArgumentException("无效的抗锯齿模式");
            };
            System.out.println(PREFIX + execute(Integer.parseInt(args[0]), args[1], args[2],
                    Integer.parseInt(args[3]), taa));
        } else {
            throw new IllegalArgumentException("user [pkg] action percent [taa|smaa|off]");
        }
    }
}
