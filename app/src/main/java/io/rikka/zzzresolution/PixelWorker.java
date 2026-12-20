package io.rikka.zzzresolution;

import android.system.Os;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import android.net.LocalServerSocket;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.List;
import java.util.regex.Pattern;

import io.rikka.zzzresolution.AutoWatcher.ActiveSession;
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
    private static final Pattern COMPONENT = Pattern.compile("^[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+$");

    static String command(String... arguments) throws Exception {
        String[] timed = new String[arguments.length + 2];
        timed[0] = "timeout";
        timed[1] = "8";
        System.arraycopy(arguments, 0, timed, 2, arguments.length);
        Process process = new ProcessBuilder(timed).redirectErrorStream(true).start();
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

    static String resolveLaunchComponent(int user, String pkg) throws Exception {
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

    static int runningPid(int user, String pkg) throws Exception {
        return findGamePid(command("ps", "-A", "-o", "PID,UID,NAME"), user, pkg);
    }

    static void checkRestart(int user, String pkg, int expectedPid, boolean authorized) throws Exception {
        int pid = runningPid(user, pkg);
        if (pid == 0) return;
        if (!authorized || pid != expectedPid) {
            throw new IOException("游戏正在运行或进程已变化。请先保存进度，再重新读取并确认重启");
        }
        command("am", "force-stop", "--user", Integer.toString(user), pkg);
        for (int attempt = 0; attempt < 25; attempt++) {
            if (runningPid(user, pkg) == 0) return;
            Thread.sleep(150);
        }
        throw new IOException("未能停止游戏，请退出后重试");
    }

    static void startActivity(int user, String component) throws Exception {
        String res = command("am", "start", "--user", Integer.toString(user), "--windowingMode", "1",
                "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", component);
        if (res.isEmpty() || res.contains("Error:") || res.contains("Exception"))
            throw new IOException("未能启动所选游戏 " + res);
    }

    static DisplayState screen() throws Exception {
        return RenderScale.parseWmSize(command("wm", "size"));
    }

    static ResizeOverride resizeOverride(String pkg) {
        return RenderScale.parseResizeOverride(commandIgnoreError("sh", "-c",
                "dumpsys platform_compat | grep -F 'name=FORCE_RESIZE_APP;'"), pkg);
    }

    static void enableResize(Pending pending) throws Exception {
        if (pending.resizeBefore() == ResizeOverride.ENABLED) return;
        if (pending.resizeBefore() == ResizeOverride.UNAVAILABLE) {
            if ("1".equals(commandIgnoreError("settings", "get", "global", "force_resizable_activities"))) return;
            throw new IOException("系统不支持为绝区零单独调整游戏区域，未重启游戏");
        }
        command("am", "compat", "enable", "--no-kill", COMPAT_FORCE_RESIZE, pending.pkg());
        if (resizeOverride(pending.pkg()) != ResizeOverride.ENABLED)
            throw new IOException("系统未允许调整绝区零的游戏区域，未重启游戏");
    }

    static void undoResize(Pending pending) throws Exception {
        String action = pending.resizeBefore().undoCommand();
        if ("keep".equals(action)) return;
        ResizeOverride now = resizeOverride(pending.pkg());
        if (now == ResizeOverride.UNAVAILABLE) throw new IOException("未能读取绝区零的临时窗口设置，请重试");
        if (now != ResizeOverride.ENABLED) return; // already restored or changed by the user
        command("am", "compat", action, "--no-kill", COMPAT_FORCE_RESIZE, pending.pkg());
        if (resizeOverride(pending.pkg()) != pending.resizeBefore())
            throw new IOException("未能还原绝区零的临时窗口设置，请重新读取后恢复");
    }

    private static JSONObject snapshot(int uid, int user, String pkg, boolean changed) throws Exception {
        DisplayState display = screen();
        AutoWatcher journal = new AutoWatcher(pkg);
        WatchState state = journal.readState();
        Pending pending = state == null ? null : state.pending();
        boolean temporary = pending != null && pending.belongsTo(user, pkg);
        boolean watching = temporary && AutoWatcher.isActive(state);
        int pid = runningPid(user, pkg);
        ActiveSession session = temporary ? null : journal.activeFor(pkg, pid);
        int active = session == null ? RenderScale.DEFAULT : session.percent();
        Size base = display.current().landscape();
        Size over = display.isOverridden() ? display.override() : null;
        ResizeOverride resize = resizeOverride(pkg);
        return new JSONObject()
                .put("uid", uid).put("pkg", pkg).put("running", pid > 0).put("pid", pid)
                .put("percent", temporary ? pending.percent() : active)
                .put("activePercent", active).put("changed", changed)
                .put("forceResize", resize == ResizeOverride.ENABLED)
                .put("resizeWarning", resize == ResizeOverride.UNAVAILABLE)
                .put("watching", watching).put("temporary", temporary)
                .put("parentFallback", temporary ? state.parentId() > 0 : session != null && session.parentFallback())
                .put("logReadable", watching && AutoWatcher.hasReadableLog(uid, user, pkg))
                .put("bootW", temporary ? pending.boot().width() : 0)
                .put("bootH", temporary ? pending.boot().height() : 0)
                .put("baseW", base.width()).put("baseH", base.height())
                .put("physW", display.physical().width()).put("physH", display.physical().height())
                .put("overrideW", over == null ? 0 : over.width()).put("overrideH", over == null ? 0 : over.height());
    }

    // Shizuku may disconnect as soon as the UI leaves the foreground. The task owner
    // must survive the caller, so use a separate process for window APIs and the log reader.
    private static boolean runTask(int user, String pkg, String action, int percent, int pid) throws Exception {
        String apk = null;
        for (String row : command("pm", "path", "--user", Integer.toString(user), "io.rikka.zzzresolution").split("\\R"))
            if (row.startsWith("package:/") && row.endsWith("/base.apk")) apk = row.substring(8);
        if (apk == null) throw new IOException("无法定位助手安装包");
        String token = AutoWatcher.nonce();
        ProcessBuilder builder = new ProcessBuilder("setsid", "/system/bin/app_process", "/system/bin",
                "--nice-name=zzz-watch-" + token, TaskWatcher.class.getName(), Integer.toString(user), pkg,
                action, Integer.toString(percent),
                Integer.toString(pid), token);
        builder.environment().put("CLASSPATH", apk);
        Process child = builder.redirectInput(new File("/dev/null")).redirectErrorStream(true).start();
        CompletableFuture<String> response = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(
                    child.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null;) {
                    if (line.startsWith(PREFIX)) {
                        response.complete(line.substring(PREFIX.length()));
                        return;
                    }
                }
                throw new IOException("系统无法启动单应用窗口服务，游戏区域可能不受支持");
            } catch (Exception error) {
                response.completeExceptionally(error);
            }
        }, "ZzzTaskReply");
        reader.setDaemon(true);
        reader.start();
        JSONObject data;
        try {
            data = new JSONObject(response.get(35, TimeUnit.SECONDS));
        } catch (TimeoutException error) {
            throw new IOException("游戏任务响应超时，请重新读取状态", error);
        }
        if (data.has("error")) throw new IOException(data.getString("error"));
        return data.getBoolean("changed");
    }

    static boolean restartAllowed(String action) {
        return "restart".equals(action) || "restart-normal".equals(action);
    }

    static boolean isScaled(String action) {
        return "launch".equals(action) || "apply".equals(action) || "restart".equals(action);
    }

    static boolean isRecovery(String action) {
        return "resume".equals(action) || "restore".equals(action);
    }

    static String execute(int user, String pkg, String action, int percent) {
        try {
            if (user < 0) throw new IOException("无效的 Android 用户");
            int uid = Os.getuid();
            if (uid != 0 && uid != 2000) throw new IOException("需要 Shizuku 或 Root 授权");
            String target = validatePackage(pkg);
            if (!isRecovery(action) && !installed(user, target)) throw new IOException("当前用户未安装所选区服");
            if ("status".equals(action)) return snapshot(uid, user, target, false).toString();
            if (isScaled(action)) RenderScale.validatePercent(percent);
            else if (!isRecovery(action) && !"normal".equals(action) && !"restart-normal".equals(action))
                throw new IOException("无效操作");
            LocalServerSocket socket;
            try { socket = new LocalServerSocket("rikka.zzz.task." + target); }
            catch (IOException error) { throw new IOException("正在处理上一次操作，请稍后重试", error); }
            try (LocalServerSocket lock = socket) {
                int pid = runningPid(user, target);
                if (!isRecovery(action) && pid != 0 && !restartAllowed(action)) {
                    throw new IOException("游戏已在运行。请先保存进度，再重新读取并确认重启");
                }
                boolean changed = runTask(user, target, action, percent, pid);
                return snapshot(uid, user, target, changed).toString();
            }
        } catch (Exception e) {
            return "{\"error\":" + JSONObject.quote(e.getMessage() == null ? e.toString() : e.getMessage()) + "}";
        }
    }

    public static void main(String[] args) {
        if (args.length == 3) {
            System.out.println(PREFIX + execute(Integer.parseInt(args[0]), GAME_GLOBAL, args[1],
                    Integer.parseInt(args[2])));
        } else if (args.length == 4) {
            System.out.println(PREFIX + execute(Integer.parseInt(args[0]), args[1], args[2],
                    Integer.parseInt(args[3])));
        } else {
            throw new IllegalArgumentException("user [pkg] action percent");
        }
    }
}
