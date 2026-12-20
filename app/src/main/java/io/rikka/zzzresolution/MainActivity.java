package io.rikka.zzzresolution;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.lifecycle.ViewModelProvider;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.slider.Slider;
import java.util.ArrayList;
import java.util.List;
import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuProvider;

public final class MainActivity extends AppCompatActivity {
    private static final int REQUEST = 81;
    private static final String PREF_SHIZUKU = "shizuku";
    private static final String PREF_TARGET = "target_percent";
    private static final String PREF_PKG = "target_pkg";
    private static final String PREF_NOTICE_SHOWN = "notice_shown_v3";
    private static final String PREF_ROOT_READY = "root_ready";

    private record InstalledGame(String pkg, String label) {}

    private ScaleSession session;
    private Chip auth, game;
    private View editor;
    private MaterialButton read, apply, normal, resumeAction;
    private TextView current, message, scale, pixels, screen;
    private ChipGroup presets;
    private Slider slider;
    private boolean shizuku, resumeFromTile, compact;
    private AlertDialog noticeDialog;
    private int fallbackW, fallbackH;
    private final List<InstalledGame> installedGames = new ArrayList<>();
    private InstalledGame selectedGame;

    private final Shizuku.OnRequestPermissionResultListener permission = (code, result) -> {
        if (code != REQUEST || !session.pendingPermission) return;
        session.pendingPermission = false;
        if (result == PackageManager.PERMISSION_GRANTED) request("status");
        else session.error(getString(R.string.err_permission));
    };

    private final Shizuku.OnBinderReceivedListener binderReceived = () -> runOnUiThread(() -> {
        if (isFinishing() || isDestroyed() || !shizuku || selectedGame == null) return;
        ScaleSession.State cur = session.state.getValue();
        if (cur != null && !cur.busy() && !cur.hasResult() && isNoticeShown() && isShizukuReadyAndGranted()) {
            request("status");
        }
    });

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_main);
        session = new ViewModelProvider(this).get(ScaleSession.class);
        // Only the private alias can request recovery. A normal launch or a configuration
        // change must never repeat a previous tile click.
        resumeFromTile = saved == null && isNoticeShown()
                && (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
                && getIntent().getComponent() != null
                && ResumeTile.TARGET.equals(getIntent().getComponent().getClassName());
        // Non-root Shizuku ADB has full control, so default to Shizuku.
        shizuku = preferences().getBoolean(PREF_SHIZUKU, true);
        Shizuku.addRequestPermissionResultListener(permission);
        Shizuku.addBinderReceivedListener(binderReceived);
        game = findViewById(R.id.game);
        auth = findViewById(R.id.auth);
        current = findViewById(R.id.current);
        message = findViewById(R.id.message);
        read = findViewById(R.id.read);
        apply = findViewById(R.id.apply);
        normal = findViewById(R.id.normal);
        resumeAction = findViewById(R.id.resume_action);
        editor = findViewById(R.id.editor);
        scale = findViewById(R.id.scale);
        pixels = findViewById(R.id.pixels);
        screen = findViewById(R.id.screen);
        slider = findViewById(R.id.slider);
        presets = findViewById(R.id.presets);
        setupLayout();
        for (int percent : new int[]{50, 65, 75, 85, 100}) {
            Chip chip = (Chip) getLayoutInflater().inflate(R.layout.item_preset_chip, presets, false);
            chip.setText(percent == 100 ? getString(R.string.native_size) : label(percent));
            chip.setTag(percent);
            chip.setSaveEnabled(false);
            chip.setOnClickListener(v -> selectTarget(percent));
            presets.addView(chip);
        }
        slider.setSaveEnabled(false);
        slider.setValueFrom(RenderScale.MIN);
        slider.setValueTo(RenderScale.MAX);
        slider.setStepSize(RenderScale.STEP);
        slider.setLabelFormatter(value -> label(Math.round(value)));
        slider.addOnChangeListener((s, value, fromUser) -> {
            if (fromUser) selectTarget(Math.round(value));
        });
        game.setOnClickListener(v -> chooseGame());
        game.setOnCloseIconClickListener(v -> chooseGame());
        auth.setOnClickListener(v -> chooseAuth());
        auth.setOnCloseIconClickListener(v -> chooseAuth());
        findViewById(R.id.check_update).setOnClickListener(v -> {
            var manager = getSupportFragmentManager();
            if (!manager.isStateSaved() && manager.findFragmentByTag("update") == null)
                new UpdateDialog().showNow(manager, "update");
        });
        read.setOnClickListener(v -> request("status"));
        findViewById(R.id.open_shizuku).setOnClickListener(v -> openShizuku());
        resumeAction.setOnClickListener(v -> request("resume"));
        normal.setOnClickListener(v -> launchSelected(true));
        apply.setOnClickListener(v -> launchSelected(false));
        session.state.observe(this, this::render);
        maybeShowFirstRunNotice();
    }

    private SharedPreferences preferences() {
        // Share the existing getPreferences() file with the private tile alias.
        return getSharedPreferences("MainActivity", MODE_PRIVATE);
    }

    private boolean isNoticeShown() {
        return preferences().getBoolean(PREF_NOTICE_SHOWN, false);
    }

    private boolean isShizukuReadyAndGranted() {
        try {
            return Shizuku.pingBinder()
                    && !Shizuku.isPreV11()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void maybeShowFirstRunNotice() {
        if (isNoticeShown() || noticeDialog != null) return;
        noticeDialog = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.notice_title)
                .setMessage(R.string.notice_message)
                .setCancelable(false)
                .setPositiveButton(R.string.notice_ok, (dialog, which) -> {
                    noticeDialog = null;
                    preferences().edit().putBoolean(PREF_NOTICE_SHOWN, true).apply();
                    maybeAutoRead();
                })
                .show();
    }

    private void maybeAutoRead() {
        if (selectedGame == null || !isNoticeShown() || session.pendingPermission) return;
        ScaleSession.State cur = session.state.getValue();
        if (cur == null || cur.busy() || cur.hasResult() || !cur.error().isEmpty()) return;
        if (shizuku) {
            if (isShizukuReadyAndGranted()) request("status");
        } else if (preferences().getBoolean(PREF_ROOT_READY, false)) {
            request("status");
        }
    }

    private void selectTarget(int percent) {
        preferences().edit().putInt(PREF_TARGET, percent).apply();
        session.select(percent);
    }

    private void launchSelected(boolean useGameSettings) {
        ScaleSession.State state = session.state.getValue();
        if (state == null || !state.canControl() || selectedGame == null) return;
        if (useGameSettings && state.canReturnToGame()) {
            // An ordinary session needs no changes. Bring its existing task to the front.
            Intent gameIntent = getPackageManager().getLaunchIntentForPackage(selectedGame.pkg());
            try {
                if (gameIntent == null) throw new ActivityNotFoundException();
                startActivity(gameIntent.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
            } catch (ActivityNotFoundException | SecurityException e) {
                session.error(getString(R.string.err_open_game));
            }
            return;
        }
        if (!state.running()) {
            // The worker must decline to stop a game that started since our last read.
            request(useGameSettings ? "normal" : "launch");
            return;
        }
        InstalledGame gameToRestart = selectedGame;
        String message = useGameSettings
                ? getString(R.string.confirm_normal_message, gameToRestart.label())
                : getString(R.string.confirm_restart_message, gameToRestart.label(), state.target());
        new MaterialAlertDialogBuilder(this)
                .setTitle(useGameSettings ? R.string.confirm_normal_title : R.string.confirm_restart_title)
                .setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.confirm_restart_go, (dialog, which) -> {
                    if (isDestroyed() || !gameToRestart.equals(selectedGame)) return;
                    ScaleSession.State latest = session.state.getValue();
                    if (latest == null || !latest.canControl() || latest.target() != state.target()) return;
                    request(useGameSettings ? "restart-normal" : "restart");
                }).show();
    }

    private void setupLayout() {
        View scroll = findViewById(R.id.scroll);
        LinearLayout content = findViewById(R.id.content);
        ViewCompat.setOnApplyWindowInsetsListener(scroll, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            ViewGroup.LayoutParams lp = content.getLayoutParams();
            lp.width = Math.min(getResources().getDisplayMetrics().widthPixels - bars.left - bars.right,
                    getResources().getDimensionPixelSize(R.dimen.content_max_width));
            content.setLayoutParams(lp);
            return insets;
        });
        // Keep the fullscreen action reachable in compact and split-screen layouts.
        int width = getResources().getConfiguration().screenWidthDp;
        compact = Math.min(width, getResources().getConfiguration().screenHeightDp) < 320;
        if (compact) {
            ((ViewGroup) resumeAction.getParent()).removeView(resumeAction);
            content.addView(resumeAction, 0);
            int inset = getResources().getDimensionPixelSize(R.dimen.content_padding_horizontal) / 2;
            resumeAction.setPaddingRelative(inset, resumeAction.getPaddingTop(), inset, resumeAction.getPaddingBottom());
        }
        if (width < 240) findViewById(R.id.heading).setVisibility(View.GONE);
        if (width < 380) stackRow(apply);
        if (width < 320) {
            stackRow(read);
            stackRow(pixels);
        } else if (getResources().getBoolean(R.bool.is_wide_layout)) {
            LinearLayout panels = findViewById(R.id.panels);
            panels.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.95f);
            left.setMarginEnd(getResources().getDimensionPixelSize(R.dimen.content_padding_horizontal));
            findViewById(R.id.device_panel).setLayoutParams(left);
            editor.setLayoutParams(
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f));
        }
    }

    private static void stackRow(View child) {
        LinearLayout row = (LinearLayout) child.getParent();
        row.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < row.getChildCount(); i++) {
            row.getChildAt(i).setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private void scanInstalledGames() {
        installedGames.clear();
        PackageManager pm = getPackageManager();
        for (String pkg : PixelWorker.GAMES) {
            try {
                PackageInfo info = pm.getPackageInfo(pkg, 0);
                int nameRes = PixelWorker.GAME_CN.equals(pkg) ? R.string.server_cn
                        : PixelWorker.GAME_BILIBILI.equals(pkg) ? R.string.server_bilibili
                        : R.string.server_global;
                String version = info.versionName == null ? "?" : info.versionName;
                installedGames.add(new InstalledGame(pkg, getString(nameRes, version)));
            } catch (PackageManager.NameNotFoundException ignored) {
                // Not installed.
            }
        }
        String savedPkg = preferences().getString(PREF_PKG, session.activePackage);
        selectedGame = null;
        for (InstalledGame g : installedGames) {
            if (g.pkg().equals(savedPkg)) {
                selectedGame = g;
                break;
            }
        }
        if (selectedGame == null && !installedGames.isEmpty()) {
            selectedGame = installedGames.get(0);
        }
        if (selectedGame != null) {
            session.activePackage = selectedGame.pkg();
            game.setText(selectedGame.label());
            boolean multi = installedGames.size() > 1;
            game.setClickable(multi);
            game.setCloseIconVisible(multi);
        } else {
            game.setText(R.string.game_missing);
            game.setClickable(false);
            game.setCloseIconVisible(false);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        Rect bounds = getWindowManager().getMaximumWindowMetrics().getBounds();
        fallbackW = Math.max(bounds.width(), bounds.height());
        fallbackH = Math.min(bounds.width(), bounds.height());
        scanInstalledGames();
        ScaleSession.State cur = session.state.getValue();
        render(cur);
        if (selectedGame != null && cur != null && (cur.hasResult()
                || (cur.needsManager() && shizuku && isShizukuReadyAndGranted()))) {
            // Never replay a timed-out launch or restart after visiting the manager.
            request("status");
        } else {
            maybeAutoRead();
        }
    }

    @Override protected void onDestroy() {
        if (noticeDialog != null) {
            noticeDialog.dismiss();
            noticeDialog = null;
        }
        Shizuku.removeRequestPermissionResultListener(permission);
        Shizuku.removeBinderReceivedListener(binderReceived);
        super.onDestroy();
    }

    @Override protected void onStop() {
        resumeFromTile = false;
        super.onStop();
    }

    private void chooseGame() {
        if (installedGames.size() <= 1) return;
        String[] labels = new String[installedGames.size()];
        int checked = 0;
        for (int i = 0; i < installedGames.size(); i++) {
            labels[i] = installedGames.get(i).label();
            if (selectedGame != null && installedGames.get(i).pkg().equals(selectedGame.pkg())) checked = i;
        }
        new MaterialAlertDialogBuilder(this).setTitle(R.string.server_title)
                .setSingleChoiceItems(labels, checked, (dialog, item) -> {
                    dialog.dismiss();
                    InstalledGame next = installedGames.get(item);
                    if (selectedGame != null && next.pkg().equals(selectedGame.pkg())) return;
                    ScaleSession.State prev = session.state.getValue();
                    boolean wasLoaded = prev != null && prev.hasResult();
                    selectedGame = next;
                    session.activePackage = next.pkg();
                    preferences().edit().putString(PREF_PKG, next.pkg()).apply();
                    game.setText(next.label());
                    session.state.setValue(ScaleSession.EMPTY);
                    if (wasLoaded) request("status");
                    else maybeAutoRead();
                }).show();
    }

    private void chooseAuth() {
        new MaterialAlertDialogBuilder(this).setTitle(R.string.auth_title)
                .setSingleChoiceItems(new String[]{"Shizuku", "Root"}, shizuku ? 0 : 1, (dialog, item) -> {
                    dialog.dismiss();
                    boolean useShizuku = item == 0;
                    if (shizuku == useShizuku) return;
                    shizuku = useShizuku;
                    preferences().edit().putBoolean(PREF_SHIZUKU, shizuku).apply();
                    session.state.setValue(ScaleSession.EMPTY);
                    maybeAutoRead();
                }).show();
    }

    private void openShizuku() {
        Intent manager = getPackageManager().getLaunchIntentForPackage(ShizukuProvider.MANAGER_APPLICATION_ID);
        try {
            if (manager == null) throw new ActivityNotFoundException();
            startActivity(manager);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            session.error(getString(R.string.err_shizuku));
        }
    }

    private String sizeWarning(RenderScale.Size display) {
        for (int value = RenderScale.MIN; value <= RenderScale.MAX; value += RenderScale.STEP) {
            if (RenderScale.bootSize(display, value).fits(display)) {
                return getString(R.string.boot_too_large, value);
            }
        }
        return getString(R.string.boot_unsupported);
    }

    private void request(String action) {
        if (selectedGame == null || session.state.getValue().busy() || session.pendingPermission) return;
        if (resumeFromTile) {
            resumeFromTile = false;
            if ("status".equals(action)) action = "resume";
        }
        if (shizuku) {
            try {
                if (!Shizuku.pingBinder() || Shizuku.isPreV11()) {
                    session.error(getString(R.string.err_shizuku));
                    return;
                }
                if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    session.pendingPermission = true;
                    session.state.setValue(ScaleSession.EMPTY);
                    Shizuku.requestPermission(REQUEST);
                    return;
                }
            } catch (RuntimeException e) {
                session.pendingPermission = false;
                session.error(getString(R.string.err_shizuku));
                return;
            }
        }
        int preferredDraft = ScaleSession.clampDraft(
                preferences().getInt(PREF_TARGET, ScaleSession.DEFAULT_DRAFT));
        session.start(getApplicationContext(), shizuku, selectedGame.pkg(), action, preferredDraft);
    }

    private RenderScale.Size baseSize(ScaleSession.State state) {
        RenderScale.Size phys = state.baseSize();
        if (phys != null) return phys;
        return new RenderScale.Size(Math.max(1, fallbackW), Math.max(1, fallbackH));
    }

    private String label(int percent) {
        return getString(R.string.scale_format, percent);
    }

    private void renderEditor(ScaleSession.State state) {
        boolean show = selectedGame != null && !session.pendingPermission && state.hasResult();
        editor.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        RenderScale.Size physical = baseSize(state);
        int value = ScaleSession.clampDraft(state.target());
        slider.setValue(value);
        slider.setStateDescription(label(value));
        scale.setText(label(value));
        RenderScale.Size est3d = RenderScale.estimated3d(physical, value);
        pixels.setText(getString(R.string.size_format, est3d.longSide(), est3d.shortSide()));
        boolean fits = RenderScale.bootSize(physical, value).fits(physical);
        TextView warning = findViewById(R.id.boot_warning);
        warning.setVisibility(fits ? View.GONE : View.VISIBLE);
        if (!fits) warning.setText(sizeWarning(physical));
        for (int i = 0; i < presets.getChildCount(); i++) {
            Chip chip = (Chip) presets.getChildAt(i);
            chip.setChecked((int) chip.getTag() == value);
        }
        apply.setEnabled(state.canControl() && fits);
        normal.setEnabled(state.canControl());
        normal.setText(!state.running() ? R.string.launch_normal
                : state.canReturnToGame() ? R.string.return_to_game : R.string.restart_normal);
        apply.setText(value == RenderScale.MAX
                ? getString(R.string.launch_native)
                : getString(R.string.launch_with_scale, value));
    }

    private void render(ScaleSession.State state) {
        if (!shizuku && state.hasResult() && state.uid() == 0
                && !preferences().getBoolean(PREF_ROOT_READY, false)) {
            preferences().edit().putBoolean(PREF_ROOT_READY, true).apply();
        }
        boolean supported = selectedGame != null;
        boolean free = !state.busy() && !session.pendingPermission;
        auth.setEnabled(free);
        game.setEnabled(free && supported);
        game.setClickable(free && installedGames.size() > 1);
        read.setEnabled(free && supported);
        findViewById(R.id.open_shizuku).setVisibility(
                free && supported && shizuku && state.needsManager() ? View.VISIBLE : View.GONE);
        findViewById(R.id.progress).setVisibility(state.busy() ? View.VISIBLE : View.INVISIBLE);
        boolean narrow = getResources().getConfiguration().screenWidthDp < 240;
        auth.setText(!shizuku ? R.string.auth_root : narrow ? R.string.auth_shizuku : state.uid() == 0 ? R.string.auth_su
                : state.uid() == 2000 ? R.string.auth_adb : R.string.auth_shizuku);

        RenderScale.Size physical = baseSize(state);
        if (state.overrideActive()) {
            screen.setText(getString(R.string.screen_and_game_size,
                    physical.formatLandscape(), state.bootSize().formatLandscape()));
        } else {
            screen.setText(getString(R.string.screen_size, physical.formatLandscape()));
        }

        if (state.busy()) {
            current.setText(R.string.reading);
        } else if (!state.hasResult()) {
            current.setText(R.string.unread);
        } else if (state.overrideActive()) {
            current.setText(getString(R.string.override_active, state.percent()));
        } else if (state.boostActive()) {
            current.setText(getString(R.string.boost_active, state.activePercent()));
        } else {
            current.setText(state.running() ? R.string.game_running : R.string.game_stopped);
        }

        resumeAction.setVisibility(supported && state.canRestoreScreen() ? View.VISIBLE : View.GONE);
        resumeAction.setEnabled(free && state.canRestoreScreen());
        resumeAction.setText(!state.running() ? R.string.resume_screen
                : compact ? R.string.resume_compact : R.string.resume_fullscreen);

        ScaleSession.Recovery recovery = state.recovery();
        boolean error = !supported || !state.error().isEmpty();
        if (!supported) {
            message.setText(R.string.unsupported);
        } else if (error) {
            message.setText(state.error());
        } else if (!state.hasResult()) {
            message.setText(R.string.read_hint);
        } else if (state.overrideActive() && (state.running() || recovery.watching())) {
            int waiting = !recovery.watching() ? R.string.override_waiting
                    : recovery.logReadable() ? R.string.override_waiting_auto : R.string.override_waiting_logcat;
            message.setText(waiting);
        } else if (state.overrideActive()) {
            message.setText(R.string.override_stopped);
        } else if (state.action().equals("resume")) {
            message.setText(state.activePercent() >= RenderScale.MIN
                    ? getString(R.string.resumed_ok, state.activePercent())
                    : getString(R.string.resumed_plain));
        } else {
            message.setText(R.string.instructions);
        }
        message.setTextColor(MaterialColors.getColor(message, error ? androidx.appcompat.R.attr.colorError
                : com.google.android.material.R.attr.colorOnSurfaceVariant));
        renderEditor(state);
    }
}
