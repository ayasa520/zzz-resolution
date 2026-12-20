package io.rikka.zzzresolution;

import android.content.Context;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;
import org.json.JSONObject;
import java.util.concurrent.TimeoutException;

/** Keep a single in-flight operation across configuration changes. */
public final class ScaleSession extends ViewModel {
    static final int DEFAULT_DRAFT = 75;
    private static final String MANAGER_TIMEOUT = "shizuku-timeout";

    record Recovery(boolean watching, boolean resizeWarning, boolean logReadable) {
        static final Recovery NONE = new Recovery(false, false, false);

        static Recovery from(JSONObject data) {
            return new Recovery(data.optBoolean("watching"),
                    data.optBoolean("resizeWarning"), data.optBoolean("logReadable"));
        }
    }

    record State(boolean busy, int percent, int activePercent, int target, int uid, boolean running,
                 Recovery recovery, int baseW, int baseH,
                 int bootW, int bootH, String action, String error) {
        boolean hasResult() {
            return !busy && error.isEmpty() && baseW > 0 && baseH > 0;
        }

        boolean needsManager() {
            return !busy && MANAGER_TIMEOUT.equals(action);
        }

        boolean overrideActive() {
            // Only the selected game's temporary task carries boot dimensions.
            // Its bounds can match the display even before it returns to fullscreen.
            return hasResult() && bootW > 0 && bootH > 0;
        }

        boolean boostActive() {
            return hasResult() && !overrideActive() && running && activePercent >= RenderScale.MIN;
        }

        boolean canControl() {
            return hasResult() && (uid == 0 || uid == 2000);
        }

        boolean canRestoreScreen() {
            return canControl() && overrideActive();
        }

        boolean canReturnToGame() {
            return hasResult() && running && !overrideActive() && !boostActive();
        }

        RenderScale.Size baseSize() {
            return baseW > 0 && baseH > 0 ? new RenderScale.Size(baseW, baseH) : null;
        }

        RenderScale.Size bootSize() {
            return overrideActive() ? new RenderScale.Size(bootW, bootH) : null;
        }

        State select(int value) {
            if (!hasResult()) return this;
            RenderScale.validatePercent(value);
            return new State(busy, percent, activePercent, value, uid, running, recovery,
                    baseW, baseH, bootW, bootH, action, error);
        }
    }

    static final State EMPTY = new State(false, -1, 0, DEFAULT_DRAFT, -1, false, Recovery.NONE,
            0, 0, 0, 0, "", "");
    final MutableLiveData<State> state = new MutableLiveData<>(EMPTY);
    boolean pendingPermission;
    String activePackage = PixelWorker.GAME_GLOBAL;

    void select(int percent) {
        state.setValue(state.getValue().select(percent));
    }

    void error(String message) {
        State prev = state.getValue();
        int draft = prev != null && prev.target() >= RenderScale.MIN ? prev.target() : DEFAULT_DRAFT;
        state.setValue(new State(false, -1, 0, draft, -1, false, Recovery.NONE,
                0, 0, 0, 0, "", message));
    }

    void start(Context app, boolean shizuku, String pkg, String action, int preferredDraft) {
        State current = state.getValue();
        if (current == null || current.busy()) return;
        boolean scaled = "launch".equals(action) || "restart".equals(action);
        boolean normal = "normal".equals(action) || "restart-normal".equals(action);
        if ((scaled || normal) && !current.canControl()) return;
        boolean hadResult = current.hasResult();
        int chosen = hadResult && current.target() >= RenderScale.MIN
                ? current.target()
                : clampDraft(preferredDraft);
        int user = android.os.Process.myUid() / 100000;
        int percent = scaled ? chosen : RenderScale.DEFAULT;
        state.setValue(new State(true, current.percent(), current.activePercent(), chosen, current.uid(),
                current.running(), current.recovery(), current.baseW(), current.baseH(),
                current.bootW(), current.bootH(), action, ""));
        new Thread(() -> {
            State result;
            try {
                JSONObject data = shizuku
                        ? ShizukuGateway.execute(app, user, pkg, action, percent)
                        : RootGateway.execute(app, user, pkg, action, percent);
                if (data.has("error")) throw new java.io.IOException(data.getString("error"));
                int reportedPercent = data.getInt("percent");
                int activePercent = data.optInt("activePercent", 0);
                boolean temporary = data.getBoolean("temporary");
                int nextTarget = hadResult ? chosen
                        : reportedPercent >= RenderScale.MIN ? reportedPercent : chosen;
                result = new State(false,
                        reportedPercent,
                        activePercent,
                        nextTarget,
                        data.getInt("uid"),
                        data.getBoolean("running"),
                        Recovery.from(data),
                        data.getInt("baseW"),
                        data.getInt("baseH"),
                        temporary ? data.getInt("bootW") : 0,
                        temporary ? data.getInt("bootH") : 0,
                        "resume".equals(action) && !data.optBoolean("changed") ? "status" : action,
                        "");
            } catch (TimeoutException timeout) {
                result = new State(false, -1, 0, chosen, -1, false, Recovery.NONE,
                        0, 0, 0, 0, MANAGER_TIMEOUT, app.getString(R.string.err_shizuku_timeout));
            } catch (Exception e) {
                result = new State(false, -1, 0, chosen, -1, false, Recovery.NONE,
                        0, 0, 0, 0, "", e.getMessage() == null ? e.toString() : e.getMessage());
            }
            state.postValue(result);
        }, "ZzzRenderScale").start();
    }

    static int clampDraft(int value) {
        if (value < RenderScale.MIN || value > RenderScale.MAX || value % RenderScale.STEP != 0) {
            return DEFAULT_DRAFT;
        }
        return value;
    }
}
