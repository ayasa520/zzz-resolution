package io.rikka.zzzresolution;

import android.os.SystemClock;
import android.system.Os;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import io.rikka.zzzresolution.AutoWatcher.Pending;
import io.rikka.zzzresolution.AutoWatcher.WatchState;
import io.rikka.zzzresolution.GameTask.Snapshot;
import io.rikka.zzzresolution.RenderScale.Size;

/** Runs in its own app_process for the duration of the login flow. The launching
 * UI, Shizuku service and ADB client can all go away after the first reply. */
public final class TaskWatcher {
    private final int user;
    private final String pkg, token;
    private final AutoWatcher journal;
    private GameTask tasks;
    private boolean replied;

    private TaskWatcher(int user, String pkg, String token) throws IOException {
        if (user < 0 || (Os.getuid() != 0 && Os.getuid() != 2000))
            throw new IOException("需要 Shizuku 或 Root 授权");
        this.user = user;
        this.pkg = PixelWorker.validatePackage(pkg);
        this.token = token;
        journal = new AutoWatcher(this.pkg);
    }

    private GameTask tasks() throws IOException {
        if (tasks == null) {
            try {
                tasks = new GameTask(user, pkg);
                tasks.find(0);
            } catch (Exception | LinkageError error) {
                throw new IOException("当前系统不支持单应用游戏区域，未修改系统分辨率", error);
            }
        }
        return tasks;
    }

    private int pid() throws Exception {
        return PixelWorker.runningPid(user, pkg);
    }

    private void reply(boolean changed) {
        System.out.println(PixelWorker.PREFIX + "{\"changed\":" + changed + "}");
        System.out.flush();
        replied = true;
    }

    private Process startObserver() throws Exception {
        int uid = Os.getuid();
        String logDir = AutoWatcher.logDirFor(uid, user, pkg);
        String alt = AutoWatcher.altLogDirFor(uid, user, pkg, logDir);
        Process p = new ProcessBuilder("/system/bin/sh", "-c", AutoWatcher.script(), "zzz-logwatch",
                Integer.toString(user), pkg, logDir, alt)
                .redirectError(new File("/dev/null")).start();
        try {
            long end = SystemClock.elapsedRealtime() + 4000;
            try (BufferedReader input = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                while (!input.ready() && p.isAlive() && SystemClock.elapsedRealtime() < end) Thread.sleep(20);
                if (!input.ready() || !"READY".equals(input.readLine()))
                    throw new IOException("不能启动进图检测，未重启游戏");
            }
            return p;
        } catch (Exception error) {
            p.destroy();
            throw error;
        }
    }

    /** Only the current owner (or a recovery worker for an owner that died) can
     * remove the bounds. Never send a new launcher intent when finishing a session. */
    private boolean finish(WatchState state, boolean keepTarget) throws Exception {
        if (!journal.owns(state)) return false;
        Pending p = state.pending();
        boolean same = state.gamePid() > 0 && state.gamePid() == pid();
        boolean restored = false;
        try {
            // A parent can outlive the game. Release it even when its only child exited.
            if (state.taskId() > 0 && (same || state.gamePid() == 0 || state.parentId() > 0)) {
                restored = tasks().restore(state);
            }
        } finally {
            PixelWorker.undoResize(p);
        }
        if (restored && keepTarget && same && pid() == state.gamePid())
            journal.recordActive(state.gamePid(), p.percent(), pkg, state.parentId() > 0);
        else journal.clearActive();
        journal.clear(state);
        return restored;
    }

    private boolean recover(boolean resume) throws Exception {
        WatchState old = journal.readState();
        if (old == null) return false;
        if (!old.pending().belongsTo(user, pkg))
            throw new IOException("另一个 Android 用户正在调整此区服");
        if (AutoWatcher.isActive(old)) {
            journal.requestFinish(old, resume);
            long until = SystemClock.elapsedRealtime() + 6500;
            while (journal.owns(old) && AutoWatcher.isActive(old) && SystemClock.elapsedRealtime() < until)
                Thread.sleep(80);
            if (journal.owns(old) && AutoWatcher.isActive(old))
                throw new IOException("游戏区域正在恢复，请稍后重新读取");
        }
        if (journal.owns(old)) finish(old, resume);
        if (resume && old.gamePid() > 0 && old.gamePid() == pid()) tasks().bringBack(old.taskId());
        return true;
    }

    private void run(String action, int percent, int expectedPid) throws Exception {
        if (PixelWorker.isRecovery(action)) {
            reply(recover("resume".equals(action)));
            return;
        }
        boolean scaled = PixelWorker.isScaled(action);
        if (!scaled && !"normal".equals(action) && !"restart-normal".equals(action))
            throw new IOException("无效的启动操作");
        boolean restart = PixelWorker.restartAllowed(action);
        String component = PixelWorker.resolveLaunchComponent(user, pkg);
        Size display = PixelWorker.screen().current().landscape();
        Size boot = scaled ? RenderScale.bootSize(display, percent) : display;
        if (!boot.fits(display))
            throw new IOException("所选比例需要超出屏幕的游戏区域，请提高目标比例");
        if (!boot.equals(display)) tasks();
        if (pid() != expectedPid || (expectedPid > 0 && !restart))
            throw new IOException("游戏状态已变化，请重新读取并确认启动");

        recover(false);
        if (boot.equals(display)) {
            PixelWorker.checkRestart(user, pkg, expectedPid, restart);
            journal.clearActive();
            PixelWorker.startActivity(user, component);
            int game = awaitPid();
            if (scaled) journal.recordActive(game, percent, pkg, false);
            reply(true);
            return;
        }
        Pending pending = new Pending(user, pkg, percent, boot, display, PixelWorker.resizeOverride(pkg));
        WatchState state = new WatchState(Os.getpid(), token, pending, 0, 0);
        Process observer = startObserver();
        boolean keepTarget = false;
        try {
            journal.save(state);
            PixelWorker.enableResize(pending);
            if (!PixelWorker.screen().current().landscape().equals(display))
                throw new IOException("屏幕尺寸已变化，请重新读取");
            Snapshot previous = expectedPid > 0 ? tasks.find(0) : null;
            PixelWorker.checkRestart(user, pkg, expectedPid, restart);
            journal.clearActive();
            PixelWorker.startActivity(user, component);
            Snapshot initial = tasks.awaitLaunch(pending, previous);
            state = state.attach(initial.id(), 0);
            journal.save(state);
            if (!tasks.tryDirect(initial, pending)) {
                GameTask.Parent parent = tasks.parent();
                state = state.withParent(parent.create(initial));
                journal.save(state);
                parent.attach(initial, state);
                tasks.verify(initial, GameTask.region(pending));
            }
            state = state.attach(initial.id(), awaitPid());
            journal.save(state);
            try (OutputStream input = observer.getOutputStream()) {
                input.write((state.gamePid() + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            reply(true);
            keepTarget = monitor(observer, state, initial);
        } finally {
            if (observer.isAlive()) observer.destroy();
            finish(state, keepTarget);
        }
    }

    private int awaitPid() throws Exception {
        for (int attempt = 0; attempt < 28; attempt++) {
            int current = pid();
            if (current > 0) return current;
            Thread.sleep(90);
        }
        throw new IOException("未检测到游戏主进程，请重新读取状态");
    }

    private boolean monitor(Process observer, WatchState state, Snapshot initial) throws Exception {
        Pending p = state.pending();
        long start = SystemClock.elapsedRealtime();
        long deadline = start + TimeUnit.MINUTES.toMillis(30);
        int renewed = 0;
        while (SystemClock.elapsedRealtime() < deadline && journal.owns(state)) {
            String manual = journal.finishRequested(state);
            if (!manual.isEmpty()) return "resume".equals(manual);
            if (!observer.isAlive()) {
                if (observer.exitValue() != 0) return false;
                Thread.sleep(1200);
                return !"cancel".equals(journal.finishRequested(state));
            }
            // Login activities can clear the parent task bounds. Reapply on return
            // to the original activity, before the game recomputes the scene scale.
            Snapshot current = tasks.find(state.taskId());
            if (current != null) {
                if (!current.token().equals(initial.token()) || !current.fullscreen()) return false;
                if (current.focused() && current.activity().equals(initial.activity())
                        && !current.bounds().equals(GameTask.region(p))) {
                    if (!current.bounds().equals(GameTask.screen(p.display()))
                            || ++renewed > 12 || state.gamePid() != pid()
                            || !PixelWorker.screen().current().landscape().equals(p.display())) return false;
                    tasks.renew(current, state);
                }
            }
            Thread.sleep(SystemClock.elapsedRealtime() - start < 120_000 ? 130 : 300);
        }
        return false;
    }

    public static void main(String[] args) {
        TaskWatcher watcher = null;
        try {
            if (args.length != 6) throw new IllegalArgumentException();
            watcher = new TaskWatcher(Integer.parseInt(args[0]), args[1], args[5]);
            watcher.run(args[2], Integer.parseInt(args[3]), Integer.parseInt(args[4]));
        } catch (Exception | LinkageError error) {
            if (watcher == null || !watcher.replied) {
                Throwable cause = error instanceof InvocationTargetException && error.getCause() != null
                        ? error.getCause() : error;
                String detail = cause.getMessage() == null ? cause.toString() : cause.getMessage();
                System.out.println(PixelWorker.PREFIX + "{\"error\":" + JSONObject.quote(detail) + "}");
                System.out.flush();
            }
            System.exit(1);
        }
        System.exit(0);
    }
}
