package io.rikka.zzzresolution;

import android.system.Os;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;

import io.rikka.zzzresolution.RenderScale.ResizeOverride;
import io.rikka.zzzresolution.RenderScale.Size;

/** A small journal shared by the privileged worker, quick-settings tile and scene monitor.
 * Files are per package because FORCE_RESIZE_APP is package-wide, even across profiles. */
final class AutoWatcher {
    private final String prefix;

    AutoWatcher(String pkg) throws IOException {
        prefix = "/data/local/tmp/zzz-task-" + PixelWorker.validatePackage(pkg);
    }

    record Pending(int user, String pkg, int percent, Size boot, Size display, ResizeOverride resizeBefore) {
        Pending {
            if (user < 0 || !PixelWorker.GAMES.contains(pkg) || !boot.fits(display)
                    || !boot.equals(boot.landscape()) || !display.equals(display.landscape())) {
                throw new IllegalArgumentException("无效的临时游戏区域");
            }
            RenderScale.validatePercent(percent);
        }

        boolean belongsTo(int user, String pkg) {
            return this.user == user && this.pkg.equals(pkg);
        }
    }

    record WatchState(int pid, String token, Pending pending, int taskId, int gamePid, int parentId) {
        WatchState {
            if (pid <= 0 || !token.matches("[a-f0-9]{32}") || taskId < 0 || gamePid < 0 || parentId < 0
                    || (taskId == 0 && (gamePid != 0 || parentId != 0)) || (parentId > 0 && taskId == parentId))
                throw new IllegalArgumentException("无效的任务记录");
        }

        WatchState(int pid, String token, Pending pending, int taskId, int gamePid) {
            this(pid, token, pending, taskId, gamePid, 0);
        }

        WatchState attach(int task, int game) {
            return new WatchState(pid, token, pending, task, game, parentId);
        }

        WatchState withParent(int id) {
            return new WatchState(pid, token, pending, taskId, gamePid, id);
        }

        String encode() {
            return pid + " " + token + " " + pending.user() + " " + pending.pkg() + " " + pending.percent()
                    + " " + pending.boot().encode() + " " + pending.display().encode()
                    + " " + pending.resizeBefore().name() + " " + taskId + " " + gamePid
                    + (parentId > 0 ? " " + parentId : "");
        }
    }

    record ActiveSession(int pid, int percent, String pkg, boolean parentFallback) {}

    static WatchState parseState(String content) {
        if (content == null) return null;
        String[] f = content.trim().split("\\s+");
        // 0.3.0/1 had no optional parent. Older screen records never identify a task.
        if (f.length != 10 && f.length != 11) return null;
        try {
            Pending pending = new Pending(Integer.parseInt(f[2]), f[3], Integer.parseInt(f[4]),
                    Size.parse(f[5]), Size.parse(f[6]), ResizeOverride.valueOf(f[7]));
            return new WatchState(Integer.parseInt(f[0]), f[1], pending,
                    Integer.parseInt(f[8]), Integer.parseInt(f[9]), f.length == 11 ? Integer.parseInt(f[10]) : 0);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    static ActiveSession parseActive(String content) {
        if (content == null) return null;
        String[] parts = content.trim().split("\\s+");
        if (parts.length != 3 && (parts.length != 4 || !"parent".equals(parts[3]))) return null;
        try {
            int pid = Integer.parseInt(parts[0]);
            int percent = Integer.parseInt(parts[1]);
            RenderScale.validatePercent(percent);
            if (pid <= 0 || !PixelWorker.GAMES.contains(parts[2])) return null;
            return new ActiveSession(pid, percent, parts[2], parts.length == 4);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    static String nonce() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static boolean isActive(WatchState state) {
        if (state == null) return false;
        Path command = Paths.get("/proc", Integer.toString(state.pid()), "cmdline");
        try {
            return new String(Files.readAllBytes(command), StandardCharsets.UTF_8)
                    .contains("zzz-watch-" + state.token());
        } catch (IOException ignored) {
            // A shell worker may not see the command line of a root watcher.
            return Files.isDirectory(command.getParent());
        }
    }

    WatchState readState() {
        return parseState(read(".state"));
    }

    void save(WatchState state) throws IOException {
        write(".state", state.encode());
    }

    boolean owns(WatchState expected) {
        WatchState current = readState();
        return current != null && current.token().equals(expected.token());
    }

    void requestFinish(WatchState state, boolean keepTarget) throws IOException {
        write(".finish", state.token() + (keepTarget ? " resume" : " cancel"));
    }

    String finishRequested(WatchState state) {
        String request = read(".finish");
        if ((state.token() + " resume").equals(request)) return "resume";
        if ((state.token() + " cancel").equals(request)) return "cancel";
        return "";
    }

    void clear(WatchState state) throws IOException {
        if (!owns(state)) return;
        delete(".finish");
        delete(".state");
    }

    ActiveSession activeFor(String pkg, int runningPid) {
        ActiveSession session = parseActive(read(".active"));
        return session != null && session.pkg().equals(pkg) && session.pid() == runningPid
                ? session : null;
    }

    void recordActive(int pid, int percent, String pkg, boolean parentFallback) throws IOException {
        if (pid > 0) write(".active", pid + " " + percent + " " + pkg + (parentFallback ? " parent" : ""));
    }

    void clearActive() throws IOException {
        delete(".active");
    }

    private String read(String suffix) {
        Path path = Paths.get(prefix + suffix);
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 1024) return null;
            return new String(Files.readAllBytes(path), StandardCharsets.UTF_8).trim();
        } catch (IOException ignored) {
            return null;
        }
    }

    private void delete(String suffix) throws IOException {
        Files.deleteIfExists(Paths.get(prefix + suffix));
    }

    // Publish complete records by rename. A worker can be interrupted between any two steps.
    private void write(String suffix, String content) throws IOException {
        Path file = Paths.get(prefix + suffix);
        Path tmp = Files.createTempFile(file.getParent(), "zzz-task-", ".tmp");
        try {
            Files.write(tmp, content.getBytes(StandardCharsets.UTF_8));
            if (Os.getuid() == 0) Os.chown(tmp.toString(), 2000, 2000);
            Os.chmod(tmp.toString(), 0600);
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (android.system.ErrnoException error) {
            throw new IOException("无法保存游戏任务记录", error);
        } finally {
            Files.deleteIfExists(tmp);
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

    static String script() throws IOException {
        InputStream in = AutoWatcher.class.getResourceAsStream("/zzz-watch.sh");
        if (in == null) throw new IOException("无法加载后台恢复脚本");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return reader.lines().collect(Collectors.joining("\n", "", "\n"));
        }
    }

}
