package io.rikka.zzzresolution;

import android.app.ActivityManager;
import android.app.ActivityManager.RunningTaskInfo;
import android.content.Context;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import io.rikka.zzzresolution.AutoWatcher.Pending;
import io.rikka.zzzresolution.AutoWatcher.WatchState;
import io.rikka.zzzresolution.RenderScale.Size;

/**
 * WindowOrganizer is a platform API. Keep it in a dedicated shell/Root process and
 * validate the API before requesting a restart. Only change the fullscreen task
 * token belonging to the selected game, Android profile and primary display.
 */
@SuppressWarnings("deprecation")
final class GameTask {
    private static final int FULLSCREEN = 1;

    record Snapshot(int id, Object token, Rect bounds, int mode, String activity, boolean focused) {
        boolean fullscreen() {
            return mode == FULLSCREEN;
        }
    }

    private final ActivityManager activity;
    private final Object organizer;
    private final Class<?> handle;
    private final Constructor<?> transaction;
    private final Field userId, displayId, token, config, windowConfig;
    private final Field focused;
    private final Method bounds, mode, setBounds, apply;
    private final String pkg;
    private final int user;
    private Parent parent;

    GameTask(int user, String pkg) throws Exception {
        this.pkg = PixelWorker.validatePackage(pkg);
        this.user = user;
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object main = thread.getMethod("systemMain").invoke(null);
        Context system = (Context) thread.getMethod("getSystemContext").invoke(main);
        activity = system.createPackageContext("com.android.shell", 0).getSystemService(ActivityManager.class);
        Class<?> org = Class.forName("android.window.WindowOrganizer");
        Class<?> change = Class.forName("android.window.WindowContainerTransaction");
        handle = Class.forName("android.window.WindowContainerToken");
        organizer = org.getConstructor().newInstance();
        transaction = change.getConstructor();
        setBounds = change.getMethod("setBounds", handle, Rect.class);
        apply = org.getMethod("applyTransaction", change);
        userId = RunningTaskInfo.class.getField("userId");
        displayId = RunningTaskInfo.class.getField("displayId");
        token = RunningTaskInfo.class.getField("token");
        config = RunningTaskInfo.class.getField("configuration");
        Field focus;
        try {
            focus = RunningTaskInfo.class.getField("isFocused");
        } catch (NoSuchFieldException ignored) {
            focus = null;
        }
        focused = focus;
        windowConfig = config.getType().getField("windowConfiguration");
        bounds = windowConfig.getType().getMethod("getBounds");
        mode = windowConfig.getType().getMethod("getWindowingMode");
    }

    Snapshot find(int id) throws Exception {
        for (RunningTaskInfo info : activity.getRunningTasks(48)) {
            if ((id <= 0 || info.taskId == id) && matches(info)) return snapshot(info);
        }
        return null;
    }

    private boolean matches(RunningTaskInfo info) throws Exception {
        return info.taskId > 0 && userId.getInt(info) == user && displayId.getInt(info) == 0
                && info.topActivity != null && pkg.equals(info.topActivity.getPackageName())
                && (info.baseActivity == null || pkg.equals(info.baseActivity.getPackageName()))
                && token.get(info) != null;
    }

    private Snapshot snapshot(RunningTaskInfo info) throws Exception {
        Object window = windowConfig.get(config.get(info));
        return new Snapshot(info.taskId, token.get(info), new Rect((Rect) bounds.invoke(window)),
                (int) mode.invoke(window), info.topActivity == null ? "" : info.topActivity.getClassName(),
                focused == null || focused.getBoolean(info));
    }

    static Rect screen(Size base) {
        return new Rect(0, 0, base.width(), base.height());
    }

    static Rect region(Pending p) {
        int x = (p.display().width() - p.boot().width()) / 2;
        int y = (p.display().height() - p.boot().height()) / 2;
        return new Rect(x, y, x + p.boot().width(), y + p.boot().height());
    }

    Snapshot awaitLaunch(Pending p, Snapshot previous) throws Exception {
        Rect expected = screen(p.display());
        long end = SystemClock.elapsedRealtime() + 6500;
        do {
            // A task can outlive its stopped process during the exit animation.
            for (RunningTaskInfo info : activity.getRunningTasks(48)) {
                if (!matches(info)) continue;
                Snapshot current = snapshot(info);
                if (previous != null && previous.token().equals(current.token())) continue;
                if (current.focused() && current.fullscreen() && expected.equals(current.bounds())) return current;
            }
            Thread.sleep(15);
        } while (SystemClock.elapsedRealtime() < end);
        throw new IOException("未找到主屏上的绝区零全屏任务。请退出分屏或小窗后重试");
    }

    private void update(Snapshot snapshot, Rect area) throws Exception {
        Object change = transaction.newInstance();
        setBounds.invoke(change, snapshot.token(), area);
        apply.invoke(organizer, change);
    }

    private static IOException changed() {
        return new IOException("游戏窗口已变化，已停止本次调整");
    }

    // A successful binder call does not imply a changed fullscreen leaf. Read
    // back the effective bounds before considering the optional parent API.
    boolean tryDirect(Snapshot original, Pending p) throws Exception {
        update(original, region(p));
        if (awaitBounds(original, region(p), 120)) return true;
        Snapshot now = find(original.id());
        if (now == null || !original.token().equals(now.token()) || !now.fullscreen()
                || !now.bounds().equals(screen(p.display()))) throw changed();
        update(now, null);
        return false;
    }

    void renew(Snapshot current, WatchState state) throws Exception {
        if (!current.fullscreen() || !current.bounds().equals(screen(state.pending().display())))
            throw changed();
        if (state.parentId() == 0) update(current, region(state.pending()));
        else parent().renew(current, state);
    }

    void verify(Snapshot original, Rect expected) throws Exception {
        if (!awaitBounds(original, expected, 1400))
            throw new IOException("系统未确认游戏区域大小，请检查本机是否支持单应用调整");
    }

    private boolean awaitBounds(Snapshot original, Rect expected, int timeout) throws Exception {
        long end = SystemClock.elapsedRealtime() + timeout;
        do {
            Snapshot now = find(original.id());
            if (now != null && original.token().equals(now.token()) && now.fullscreen()
                    && expected.equals(now.bounds())) return true;
            Thread.sleep(20);
        } while (SystemClock.elapsedRealtime() < end);
        return false;
    }

    boolean restore(WatchState state) throws Exception {
        if (state.parentId() > 0) return parent().release(state);
        int id = state.taskId();
        Pending p = state.pending();
        if (id <= 0) return false;
        Snapshot current = find(id);
        if (current == null || !current.fullscreen()) return false;
        boolean wasTemporary = current.bounds().equals(region(p));
        // Some systems store our request but resolve a fullscreen child to its
        // parent's bounds. Drop that ineffective request too, without claiming
        // that the scene was scaled. Preserve any unrelated user-chosen area.
        Rect portrait = new Rect(0, 0, p.display().height(), p.display().width());
        if (!wasTemporary && !current.bounds().equals(screen(p.display()))
                && !current.bounds().equals(portrait)) return false;
        update(current, null);
        if (current.focused() && PixelWorker.screen().current().landscape().equals(p.display())) {
            verify(current, screen(p.display()));
        }
        return wasTemporary;
    }

    void bringBack(int id) throws Exception {
        Snapshot current = id > 0 ? find(id) : null;
        if (current == null || !current.fullscreen()) return;
        // Reorder the same task token. A launch Intent could recreate a closed game.
        Object change = transaction.newInstance();
        change.getClass().getMethod("reorder", handle, boolean.class)
                .invoke(change, current.token(), true);
        apply.invoke(organizer, change);
    }

    // Resolve the optional APIs only after the direct route has been tried.
    // Never register as the device's task organizer or displace the launcher.
    Parent parent() throws IOException {
        if (parent == null) {
            try {
                parent = new Parent();
            } catch (ReflectiveOperationException | LinkageError e) {
                throw new IOException("系统不支持临时全屏父任务，未改动系统分辨率", e);
            }
        }
        return parent;
    }

    final class Parent {
        // WindowManager.TRANSIT_CHANGE, hidden from the public SDK.
        private static final int TRANSIT_CHANGE = 6;
        private final Class<?> type = Class.forName("android.window.TaskOrganizer");
        private final Object manager = type.getConstructor().newInstance();
        private final Method roots = type.getMethod("getRootTasks", int.class, int[].class);
        private final Method children = type.getMethod("getChildTasks", handle, int[].class);
        private final Method create = type.getMethod("createRootTask", int.class, int.class, IBinder.class);
        private final Method delete = type.getMethod("deleteRootTask", handle);
        private final Class<?> change = transaction.getDeclaringClass();
        private final Method reparent = change.getMethod("reparent", handle, handle, boolean.class);
        private final Method focusable = change.getMethod("setFocusable", handle, boolean.class);
        private final Method hidden = change.getMethod("setHidden", handle, boolean.class);
        private final Method reorder = change.getMethod("reorder", handle, boolean.class);
        private final Field parentId = RunningTaskInfo.class.getField("parentTaskId");
        private final Field cookies = RunningTaskInfo.class.getField("launchCookies");
        private Binder marker;
        private Object parentToken, childToken;

        Parent() throws ReflectiveOperationException {
            if (focused == null) throw new NoSuchFieldException("isFocused");
        }

        @SuppressWarnings("unchecked")
        private List<RunningTaskInfo> roots() throws Exception {
            return (List<RunningTaskInfo>) roots.invoke(manager, 0, null);
        }

        @SuppressWarnings("unchecked")
        private List<RunningTaskInfo> childrenOf(RunningTaskInfo root) throws Exception {
            List<RunningTaskInfo> result = (List<RunningTaskInfo>) children.invoke(manager, token.get(root), null);
            if (result == null) throw changed();
            return result;
        }

        private RunningTaskInfo root(int id) throws Exception {
            for (RunningTaskInfo info : roots()) {
                if (info.taskId != id) continue;
                List<?> tags = (List<?>) cookies.get(info);
                if (tags == null || tags.isEmpty() || (marker != null && !tags.contains(marker))
                        || (parentToken != null && !parentToken.equals(token.get(info)))
                        || displayId.getInt(info) != 0 || parentId.getInt(info) != -1
                        || !snapshot(info).fullscreen()) throw changed();
                return info;
            }
            return null;
        }

        // During a cold start the task can have its final bounds a few frames
        // before it receives focus. Never move a background task to the front.
        private void awaitForeground(Snapshot game) throws Exception {
            long until = SystemClock.elapsedRealtime() + 1200;
            do {
                for (RunningTaskInfo info : roots()) {
                    if (info.taskId != game.id()) continue;
                    Snapshot now = snapshot(info);
                    if (parentId.getInt(info) != -1 || !game.token().equals(now.token()) || !now.fullscreen())
                        throw changed();
                    if (matches(info) && now.focused() && game.bounds().equals(now.bounds())) return;
                }
                Thread.sleep(25);
            } while (SystemClock.elapsedRealtime() < until);
            throw new IOException("游戏未在主屏全屏显示，已停止本次调整");
        }

        // The caller journals the empty parent's ID before moving any game task.
        int create(Snapshot game) throws Exception {
            awaitForeground(game);
            childToken = game.token();
            marker = new Binder();
            create.invoke(manager, 0, FULLSCREEN, marker);
            for (RunningTaskInfo info : roots()) {
                if (((List<?>) cookies.get(info)).contains(marker) && info.taskId > 0 && info.taskId != game.id()) {
                    parentToken = token.get(info);
                    return info.taskId;
                }
            }
            throw new IOException("系统未返回本次创建的临时全屏任务");
        }

        void attach(Snapshot game, WatchState state) throws Exception {
            RunningTaskInfo folder = root(state.parentId());
            if (folder == null || folder.topActivity != null || !childrenOf(folder).isEmpty()) throw changed();
            awaitForeground(game);
            Object txn = transaction.newInstance();
            setBounds.invoke(txn, parentToken, region(state.pending()));
            reparent.invoke(txn, game.token(), parentToken, true);
            focusable.invoke(txn, parentToken, true);
            hidden.invoke(txn, parentToken, false);
            reorder.invoke(txn, parentToken, true);
            // Earlier releases manage the task surface on a plain reparent. Do
            // not probe by calling startNewTransition: Android 14's System UI
            // rejects a transition it did not enqueue, even though the API exists.
            if (Build.VERSION.SDK_INT >= 37) {
                // Android 17 can report the right bounds and isFocused while
                // the parent is still hidden. Show it in the same transition.
                try {
                    Method start = type.getMethod("startNewTransition", int.class, change);
                    start.invoke(manager, TRANSIT_CHANGE, txn);
                    return;
                } catch (NoSuchMethodException ignored) {
                    // A vendor may only provide the original transaction API.
                }
            }
            apply.invoke(organizer, txn);
        }

        private Snapshot child(RunningTaskInfo folder, WatchState state) throws Exception {
            List<RunningTaskInfo> members = childrenOf(folder);
            if (members.isEmpty() && folder.topActivity == null) return null;
            if (members.size() != 1) throw changed();
            RunningTaskInfo info = members.get(0);
            if (info.taskId != state.taskId() || parentId.getInt(info) != state.parentId()
                    || !matches(info) || !snapshot(info).fullscreen()
                    || (childToken != null && !childToken.equals(token.get(info)))) throw changed();
            return snapshot(info);
        }

        void renew(Snapshot game, WatchState state) throws Exception {
            RunningTaskInfo folder = root(state.parentId());
            if (folder == null) throw changed();
            Snapshot nested = child(folder, state);
            if (nested == null || !nested.token().equals(game.token())) throw changed();
            update(snapshot(folder), region(state.pending()));
        }

        boolean release(WatchState state) throws Exception {
            RunningTaskInfo folder = root(state.parentId());
            if (folder == null) return false;
            Object handle = token.get(folder);
            Snapshot nested = child(folder, state);
            boolean wasTemporary = nested != null && (nested.bounds().equals(region(state.pending()))
                    || !focused.getBoolean(folder));
            if (nested != null) {
                // Returning a background game to the top would steal focus from
                // whatever the user opened while the scene was loading.
                Object txn = transaction.newInstance();
                setBounds.invoke(txn, handle, null);
                reparent.invoke(txn, nested.token(), null, focused.getBoolean(folder));
                apply.invoke(organizer, txn);
            }
            // Deletion can also destroy the contents. Always re-read the root,
            // check its token and confirm it really is empty after detaching.
            RunningTaskInfo empty = root(state.parentId());
            if (empty != null && (!handle.equals(token.get(empty)) || empty.topActivity != null
                    || !childrenOf(empty).isEmpty() || Boolean.FALSE.equals(delete.invoke(manager, handle))))
                throw new IOException("临时父任务尚未清空，请稍后重试恢复");
            if (nested != null && focused.getBoolean(folder)
                    && PixelWorker.screen().current().landscape().equals(state.pending().display()))
                verify(nested, screen(state.pending().display()));
            return wasTemporary;
        }
    }
}
