package io.rikka.zzzresolution;

import android.system.Os;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Coordinates one temporary display change across the worker, the detached shell and manual recovery. */
final class AutoWatcher {
    static final String STATE_PATH = "/data/local/tmp/zzz-scale-watch.state";
    static final String ACTIVE_PATH = "/data/local/tmp/zzz-scale-active.state";
    private static final File DEV_NULL = new File("/dev/null");

    /** A null previous override means the display originally followed its physical size. */
    record Pending(int user, String pkg, int percent, RenderScale.Size boot, RenderScale.Size previous,
                   RenderScale.ResizeOverride resizeBefore) {
        Pending {
            if (user < 0 || !PixelWorker.GAMES.contains(pkg)) throw new IllegalArgumentException();
            RenderScale.validatePercent(percent);
        }

        boolean belongsTo(int user, String pkg) {
            return this.user == user && this.pkg.equals(pkg);
        }

        boolean matches(RenderScale.DisplayState display) {
            return boot.equals(display.current());
        }

        RenderScale.DisplayState original(RenderScale.DisplayState display) {
            return new RenderScale.DisplayState(display.physical(), previous);
        }

        String restoreArg() {
            return previous == null ? "reset" : previous.toWmArg();
        }
    }

    // PID 0 reserves the display during startup or manual recovery. Keep the sizes even if the
    // shell dies so another worker can finish the restore. Old two-column records have no sizes.
    record WatchState(int pid, String token, Pending pending) {
        String encode() {
            String header = pid + " " + token;
            if (pending == null) return header + "\n";
            return header + " " + pending.user() + " " + pending.pkg() + " " + pending.percent()
                    + " " + pending.boot().toWmArg() + " " + pending.restoreArg()
                    + " " + pending.resizeBefore().name() + "\n";
        }
    }

    record ActiveSession(int pid, int percent, String pkg) {}

    static WatchState parseState(String content) {
        if (content == null) return null;
        String[] fields = content.trim().split("\\s+");
        if (fields.length != 2 && fields.length != 7 && fields.length != 8) return null;
        try {
            int pid = Integer.parseInt(fields[0]);
            if (pid < 0 || !fields[1].matches("[A-Za-z0-9_-]+")) return null;
            if (fields.length == 2) return pid == 0 ? null : new WatchState(pid, fields[1], null);
            Pending pending = new Pending(Integer.parseInt(fields[2]), fields[3],
                    Integer.parseInt(fields[4]), RenderScale.Size.parse(fields[5]),
                    "reset".equals(fields[6]) ? null : RenderScale.Size.parse(fields[6]),
                    fields.length == 8 ? RenderScale.ResizeOverride.valueOf(fields[7])
                            : RenderScale.ResizeOverride.UNAVAILABLE);
            return new WatchState(pid, fields[1], pending);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    static ActiveSession parseActive(String content) {
        if (content == null) return null;
        String[] parts = content.trim().split("\\s+");
        if (parts.length != 3) return null;
        try {
            int pid = Integer.parseInt(parts[0]);
            int percent = Integer.parseInt(parts[1]);
            RenderScale.validatePercent(percent);
            if (pid <= 0 || !PixelWorker.GAMES.contains(parts[2])) return null;
            return new ActiveSession(pid, percent, parts[2]);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    static String logDirFor(int uid, int user, String pkg) {
        File primary = new File("/storage/emulated/" + user + "/Android/data/" + pkg + "/files/LogDir");
        if (primary.isDirectory()) return primary.getPath();
        if (uid == 0) {
            File direct = new File("/data/media/" + user + "/Android/data/" + pkg + "/files/LogDir");
            if (direct.isDirectory()) return direct.getPath();
            File directRoot = new File("/data/media/" + user + "/Android/data");
            File emulatedRoot = new File("/storage/emulated/" + user + "/Android/data");
            if (directRoot.isDirectory() && !emulatedRoot.isDirectory()) return direct.getPath();
        }
        return user == 0 && !new File("/storage/emulated/0").isDirectory()
                ? "/sdcard/Android/data/" + pkg + "/files/LogDir"
                : primary.getPath();
    }

    static String altLogDirFor(int uid, int user, String pkg, String primaryDir) {
        if (uid == 0) {
            String direct = "/data/media/" + user + "/Android/data/" + pkg + "/files/LogDir";
            if (!direct.equals(primaryDir)) return direct;
        }
        String emulated = "/storage/emulated/" + user + "/Android/data/" + pkg + "/files/LogDir";
        return emulated.equals(primaryDir) ? "" : emulated;
    }

    /** Report file availability for the current authorization without opening a game log. */
    static boolean hasReadableLog(int uid, int user, String pkg) {
        String primary = logDirFor(uid, user, pkg);
        return hasReadableLog(primary) || hasReadableLog(altLogDirFor(uid, user, pkg, primary));
    }

    static boolean hasReadableLog(String path) {
        if (path.isEmpty()) return false;
        File directory = new File(path);
        String[] names = directory.list();
        if (names == null) return false;
        for (String name : names) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.startsWith("nap_") && lower.endsWith(".log")) {
                File file = new File(directory, name);
                if (file.isFile() && file.canRead()) return true;
            }
        }
        return false;
    }

    static boolean isActive(WatchState ws) {
        if (ws == null || ws.pid() <= 0) return false;
        File proc = new File("/proc/" + ws.pid());
        if (!proc.isDirectory()) return false;
        try {
            String cmdline = new String(Files.readAllBytes(new File(proc, "cmdline").toPath()), StandardCharsets.UTF_8);
            return cmdline.contains("zzz-watch") && cmdline.contains(ws.token());
        } catch (IOException ignored) {
            // /proc/<pid>/cmdline can be unreadable when switching between Root and Shizuku.
            return true;
        }
    }

    static int activePercentFor(String pkg, int runningPid) {
        ActiveSession session = parseActive(readFile(ACTIVE_PATH));
        return session != null && session.pkg().equals(pkg) && session.pid() == runningPid
                ? session.percent() : RenderScale.DEFAULT;
    }

    static void recordActive(int pid, int percent, String pkg) {
        if (pid <= 0) return;
        writeSharedFile(ACTIVE_PATH, pid + " " + percent + " " + pkg + "\n");
    }

    static void clearActive(String pkg) {
        ActiveSession session = parseActive(readFile(ACTIVE_PATH));
        if (session != null && session.pkg().equals(pkg)) deleteQuietly(ACTIVE_PATH);
    }

    static WatchState readState() {
        return parseState(readFile(STATE_PATH));
    }

    /** Invalidate the old shell's token without signalling an unchecked (possibly reused) PID. */
    static WatchState reserve(Pending pending) throws IOException {
        WatchState reservation = new WatchState(0, UUID.randomUUID().toString().replace("-", ""), pending);
        writeSharedFile(STATE_PATH, reservation.encode());
        if (!reservation.equals(readState())) throw new IOException("无法保存启动前的屏幕尺寸");
        return reservation;
    }

    static void clear(WatchState expected) {
        if (expected == null) return;
        WatchState current = readState();
        if (current != null && current.token().equals(expected.token())) deleteQuietly(STATE_PATH);
    }

    static String script() throws IOException {
        InputStream in = AutoWatcher.class.getResourceAsStream("/zzz-watch.sh");
        if (in == null) throw new IOException("无法加载后台恢复脚本");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return reader.lines().collect(Collectors.joining("\n", "", "\n"));
        }
    }

    /** Start before changing wm size. The shell snapshots the old logs before acknowledging. */
    static void start(WatchState reservation, int uid, String component) throws IOException {
        Pending p = reservation.pending();
        String logDir = logDirFor(uid, p.user(), p.pkg());
        String altLogDir = altLogDirFor(uid, p.user(), p.pkg(), logDir);
        String setsid = new File("/system/bin/setsid").isFile() ? "/system/bin/setsid" : "setsid";
        Process child = new ProcessBuilder(setsid, "/system/bin/sh", "-c", script(), "zzz-watch",
                Integer.toString(p.user()), p.pkg(), component, logDir, altLogDir, reservation.token(),
                STATE_PATH, ACTIVE_PATH, Integer.toString(p.percent()), p.boot().toWmArg(), p.restoreArg(),
                p.resizeBefore().name(), p.resizeBefore().undoCommand())
                .redirectInput(ProcessBuilder.Redirect.from(DEV_NULL))
                .redirectOutput(ProcessBuilder.Redirect.to(DEV_NULL))
                .redirectError(ProcessBuilder.Redirect.to(DEV_NULL))
                .start();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            WatchState ws = readState();
            if (ws != null && reservation.token().equals(ws.token()) && ws.pid() > 0) return;
            if (!child.isAlive() && child.exitValue() != 0) break;
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new IOException("无法启动后台恢复监听");
    }

    private static String readFile(String path) {
        File file = new File(path);
        if (!file.isFile() || file.length() > 1024) return null;
        try {
            return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void writeSharedFile(String path, String content) {
        try {
            Files.write(new File(path).toPath(), content.getBytes(StandardCharsets.UTF_8));
            // Both Root and the ADB shell can update the same record without world-write access.
            if (Os.getuid() == 0) Os.chown(path, 2000, 2000);
            Os.chmod(path, 0600);
        } catch (Exception ignored) {
            // A different UID may already own a writable file. The reservation is read back.
        }
    }

    private static void deleteQuietly(String path) {
        File file = new File(path);
        try {
            // Truncate first so cancellation also works across UIDs when unlink is denied.
            if (file.isFile()) Files.write(file.toPath(), new byte[0]);
            Files.deleteIfExists(file.toPath());
        } catch (IOException ignored) {
            // Best effort.
        }
    }
}
