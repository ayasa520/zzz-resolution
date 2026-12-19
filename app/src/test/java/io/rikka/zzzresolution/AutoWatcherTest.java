package io.rikka.zzzresolution;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class AutoWatcherTest {
    private static final String PKG = "com.HoYoverse.Nap";
    private static final String COMPONENT = PKG + "/com.mihoyo.combosdk.ComboSDKActivity";
    private static final String READY = "[LOADING][I]: CloseLoginSuccess\n[LOADING][I]: OnAllLoadingFadeOut\n";

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Path dir, bin, logs, alt, state, active, size, pid, calls, focus;
    private Process watcher;

    private static Path write(Path path, String text, StandardOpenOption... options) throws IOException {
        return Files.write(path, text.getBytes(StandardCharsets.UTF_8), options);
    }

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private void executable(String name, String body) throws IOException {
        Path file = bin.resolve(name);
        write(file, "#!/bin/sh\n" + body + "\n");
        assertTrue(file.toFile().setExecutable(true));
    }

    @Before public void setUp() throws Exception {
        dir = tmp.getRoot().toPath();
        bin = tmp.newFolder("bin").toPath();
        logs = tmp.newFolder("logs").toPath();
        alt = tmp.newFolder("second logs").toPath();
        state = dir.resolve("watch.state");
        active = dir.resolve("active.state");
        calls = Files.createFile(dir.resolve("calls"));
        size = write(dir.resolve("size"), "1310x736");
        pid = write(dir.resolve("pid"), "24680");
        focus = write(dir.resolve("focus"), "mCurrentFocus=Window{abc u0 " + COMPONENT + "}");
        executable("sleep", "/bin/sleep 0.025");
        executable("pidof", "cat pid 2>/dev/null");
        executable("ps", "if [ -s pid ]; then echo \"$(cat pid) 10001 " + PKG + "\"; fi");
        executable("wm", """
                echo "wm $*" >> calls
                if [ -n "$2" ]; then
                    [ -f fail ] && exit 1
                    printf '%s' "$2" > size
                    exit 0
                fi
                echo 'Physical size: 2560x1440'
                [ "$(cat size)" = reset ] || echo "Override size: $(cat size)"
                """);
        executable("dumpsys", "if [ \"$1\" = platform_compat ]; then cat compat 2>/dev/null; else cat focus; fi");
        executable("am", "echo \"am $*\" >> calls");
        executable("logcat", "echo \"logcat $*\" >> calls; cat messages 2>/dev/null");
    }

    private void start(String previous) throws Exception {
        start(previous, RenderScale.ResizeOverride.UNAVAILABLE);
    }

    private void start(String previous, RenderScale.ResizeOverride resize) throws Exception {
        write(state, "0 token 0 " + PKG + " 75 1310x736 " + previous + " " + resize.name() + "\n");
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", AutoWatcher.script(), "zzz-watch",
                "0", PKG, COMPONENT, logs.toString(), alt.toString(), "token", state.toString(),
                active.toString(), "75", "1310x736", previous, resize.name(), resize.undoCommand());
        pb.directory(dir.toFile());
        pb.environment().put("PATH", bin + File.pathSeparator + System.getenv("PATH"));
        pb.redirectErrorStream(true);
        pb.redirectOutput(dir.resolve("watch.out").toFile());
        watcher = pb.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline && watcher.isAlive() && active.toFile().length() == 0) Thread.sleep(10);
        assertTrue("Watcher should be running", watcher.isAlive());
        assertTrue("Missing active record", Files.exists(active));
        AutoWatcher.WatchState watch = AutoWatcher.parseState(read(state));
        assertNotNull(watch);
        assertTrue(watch.pid() > 0);
        assertEquals(previous, watch.pending().restoreArg());
        assertEquals(resize, watch.pending().resizeBefore());
        assertEquals("24680 75 " + PKG, read(active).trim());
    }

    private void finished() throws Exception {
        boolean done = watcher.waitFor(5, TimeUnit.SECONDS);
        assertTrue("Watcher did not finish. " + read(dir.resolve("watch.out")), done);
        assertEquals(0, watcher.exitValue());
    }

    private void stillWaiting() throws Exception {
        Thread.sleep(180);
        assertTrue(watcher.isAlive());
        assertEquals("1310x736", read(size));
        assertFalse(read(calls).contains("wm size reset"));
    }

    @After public void tearDown() throws Exception {
        if (watcher != null && watcher.isAlive()) {
            watcher.destroyForcibly();
            watcher.waitFor(2, TimeUnit.SECONDS);
        }
    }

    @Test public void scriptHasValidPosixSyntax() throws Exception {
        Process p = new ProcessBuilder("/bin/sh", "-n").start();
        p.getOutputStream().write(AutoWatcher.script().getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().close();
        assertTrue(p.waitFor(5, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue());
    }

    @Test public void diagnosticRequiresReadableNapLog() throws Exception {
        assertFalse(AutoWatcher.hasReadableLog(""));
        assertFalse(AutoWatcher.hasReadableLog(logs.resolve("absent").toString()));
        Files.createDirectory(logs.resolve("NAP_folder.log"));
        write(logs.resolve("other.log"), READY);
        write(logs.resolve("NAP_old.log.bak"), READY);
        assertFalse(AutoWatcher.hasReadableLog(logs.toString()));
        write(logs.resolve("nap_example.LOG"), READY);
        assertTrue(AutoWatcher.hasReadableLog(logs.toString()));
    }

    @Test public void autoRestoresAfterCloseLoginSuccessAndKeepsActiveRecord() throws Exception {
        write(logs.resolve("NAP_old.log"), READY);
        start("reset");
        stillWaiting();
        Path log = write(logs.resolve("NAP_new.log"),
                "OnAllLoadingFadeOut\n EnterScene\nSceneSwitch： 完成切换\nCloseLoginSuccess\n");
        stillWaiting();
        write(log, "Waiting for next scene\n", StandardOpenOption.APPEND);
        stillWaiting(); // the preceding login scene cannot be replayed after the gate opens
        write(log, "[LOADING][I]:  EnterScene\n", StandardOpenOption.APPEND);
        finished();
        assertFalse(Files.exists(state));
        assertTrue(Files.exists(active));
        assertEquals("reset", read(size));
        String executed = read(calls);
        int home = executed.indexOf("android.intent.category.HOME");
        int reset = executed.indexOf("wm size reset");
        int resume = executed.indexOf(COMPONENT);
        assertTrue(executed, home >= 0 && reset > home && resume > reset);
    }

    private void compat(String configured) throws IOException {
        write(dir.resolve("compat"), "ChangeId(174042936; name=FORCE_RESIZE_APP; disabled; "
                + "packageOverrides={" + PKG + "=" + configured + "}; overridable)\n");
    }

    @Test public void returnsToGameBeforeRemovingItsTemporaryOverrideWithoutKilling() throws Exception {
        compat("true");
        start("reset", RenderScale.ResizeOverride.DEFAULT);
        write(logs.resolve("NAP_current.log"), READY);
        finished();
        String executed = read(calls);
        int resume = executed.indexOf(COMPONENT);
        int undo = executed.indexOf("am compat reset --no-kill FORCE_RESIZE_APP " + PKG);
        assertTrue(executed, resume >= 0 && undo > resume);
        assertFalse(executed.contains("am compat reset FORCE_RESIZE_APP"));
    }

    @Test public void earlyExitRestoresExplicitDisabledOverride() throws Exception {
        compat("true");
        start("reset", RenderScale.ResizeOverride.DISABLED);
        Files.delete(pid);
        finished();
        assertTrue(read(calls).contains("am compat disable --no-kill FORCE_RESIZE_APP " + PKG));
    }

    @Test public void neverClearsAPreexistingCompatibilityOverride() throws Exception {
        compat("true");
        start("reset", RenderScale.ResizeOverride.ENABLED);
        write(logs.resolve("NAP_current.log"), READY);
        finished();
        assertFalse(read(calls).contains("am compat"));
    }

    @Test public void leavesSubsequentCompatibilityChangesAlone() throws Exception {
        start("reset", RenderScale.ResizeOverride.DEFAULT);
        compat("false");
        write(logs.resolve("NAP_current.log"), READY);
        finished();
        assertFalse(read(calls).contains("am compat"));
    }

    @Test public void appendedLogIgnoresOldSessionAndRequiresOrderedFallback() throws Exception {
        Path log = write(logs.resolve("NAP_current.log"), READY);
        start("1920x1080");
        write(log, "[LoginFlow] OnClickEnterGame state=EnterServer\nPrepareNextSceneData\n"
                + "OnAllLoadingFadeOut\nOnClickEnterGame state=EnterGame\nEnterScene\n", StandardOpenOption.APPEND);
        stillWaiting();
        write(log, "PrepareNextSceneData\nEnterSceneFailed\nBeforeEnterScene\n", StandardOpenOption.APPEND);
        stillWaiting();
        write(log, "SceneSwitch:完成切换\n", StandardOpenOption.APPEND);
        finished();
        assertEquals("1920x1080", read(size));
        assertTrue(Files.exists(active));
        assertFalse(read(calls).contains("wm size reset"));
    }

    @Test public void returningToLoginAndExtraDownloadsDoNotCountAsEnteringTheGame() throws Exception {
        start("reset");
        Path log = write(logs.resolve("NAP_current.log"), """
                [LOADING][I]:  CloseLoginSuccess
                [LOADING][I]:  LoadSceneGame
                [LOADING][I]: SceneSwitch： 退出流程启动
                [LOADING][I]:  EnterScene
                [LOADING][I]: OnAllLoadingFadeOut
                [LOADING][I]: SceneSwitch： 完成切换
                """);
        stillWaiting();
        write(log, """
                [LoginFlow] OnClickEnterGame state=EnterGame
                [LoginFlow] SwitchLoginState [EnterGame]-->[ExtraDownloadPackage]
                [LOADING][I]: PrepareNextSceneData
                [LOADING][I]: EnterScene
                """, StandardOpenOption.APPEND);
        stillWaiting();
        write(log, """
                [LoginFlow] OnClickEnterGame state=EnterGame
                [LOADING][I]: PrepareNextSceneData
                [LOADING][I]:  CloseLoginSuccess
                [LOADING][I]: OnAllLoadingFadeOut
                """, StandardOpenOption.APPEND);
        finished();
        assertEquals("reset", read(size));
    }

    @Test public void rotatedLogKeepsLoginGateAndHandlesAlternatePath() throws Exception {
        write(logs.resolve("NAP_old.log"), READY);
        start("reset");
        write(alt.resolve("nap_1.LOG"), "[LOADING] CloseLoginSuccess\n");
        stillWaiting();
        write(alt.resolve("nap_2.LOG"), "SceneSwitch： 完成切换\n");
        finished();
        assertEquals("reset", read(size));
    }

    @Test public void missingLoginEventsRequireOrderedWorldLoadAndSceneCompletion() throws Exception {
        start("reset");
        Path log = write(logs.resolve("NAP_current.log"),
                "OnAllEntityLoadFinish.\nOnAvatarLoadFinished\nEnterScene\n");
        stillWaiting();
        write(log, "[LOADING][I]: OnAllNpcLoaded\n[LOADING][I]: OnAllEntityLoadFinish.\n",
                StandardOpenOption.APPEND);
        stillWaiting();
        write(log, "OnAllLoadingFadeOut\n", StandardOpenOption.APPEND);
        finished();
        assertEquals("reset", read(size));
    }

    @Test public void truncatedLogIsReadFromBeginning() throws Exception {
        Path log = write(logs.resolve("NAP_old.log"), READY + READY + READY);
        start("reset");
        write(log, READY);
        finished();
        assertEquals("reset", read(size));
    }

    @Test public void rewrittenFileCanAlreadyBeLargerAtFirstPoll() throws Exception {
        Path log = write(logs.resolve("NAP_current.log"), "Older content before a restart\n");
        start("reset");
        write(log, READY + "More data after the scene\n");
        finished();
        assertEquals("reset", read(size));
    }

    @Test public void incrementalScanPreservesSplitMarkersAndCountsUtf8Bytes() throws Exception {
        start("reset");
        Path log = write(logs.resolve("NAP_current.log"), "正在加载\r\nCloseLoginSucc");
        stillWaiting();
        write(log, "ess\n切换场景\nEnterScene", StandardOpenOption.APPEND);
        stillWaiting();
        write(log, "Failed\r\nOnAllLoad", StandardOpenOption.APPEND);
        stillWaiting();
        write(log, "ingFadeOut\n", StandardOpenOption.APPEND);
        finished();
        assertEquals("reset", read(size));
    }

    @Test public void wrongProfileIsIgnoredEvenIfPidofReportsItFirst() throws Exception {
        executable("pidof", "echo 9876 24680");
        executable("ps", "echo '9876 1010001 " + PKG + "'; echo '24680 10001 " + PKG + "'");
        start("reset");
        write(logs.resolve("NAP_current.log"), READY);
        finished();
        assertEquals("24680 75 " + PKG, read(active).trim());
    }

    @Test public void activityFocusFallbackWorksWhenWindowFieldsAreMissing() throws Exception {
        executable("dumpsys", "if [ \"$1\" = activity ]; then echo 'topResumedActivity=ActivityRecord{u0 "
                + COMPONENT + "}'; fi");
        start("reset");
        write(logs.resolve("NAP_current.log"), READY);
        finished();
        String executed = read(calls);
        assertTrue(executed, executed.contains("android.intent.category.HOME"));
        assertTrue(executed, executed.contains(COMPONENT));
    }

    @Test public void stalledFileAlsoAllowsProcessLogFallback() throws Exception {
        start("reset");
        write(logs.resolve("NAP_current.log"), "Only the login scene is written here\nEnterScene\n");
        stillWaiting();
        write(dir.resolve("messages"), READY);
        finished();
        assertEquals("reset", read(size));
    }

    @Test public void unrelatedFileWritesDoNotPreventLogcatFallback() throws Exception {
        start("reset");
        Path log = write(logs.resolve("NAP_current.log"), "Login screen\n");
        stillWaiting();
        write(dir.resolve("messages"), READY);
        for (int i = 0; i < 100 && watcher.isAlive(); i++) {
            write(log, "Download progress\n", StandardOpenOption.APPEND);
            Thread.sleep(15);
        }
        assertFalse("File updates must not delay logcat forever", watcher.isAlive());
        finished();
        assertEquals("reset", read(size));
    }

    @Test public void logcatFallbackIsScopedAndDoesNotStealFocus() throws Exception {
        Files.delete(logs);
        write(focus, "mCurrentFocus=Window{abc u0 another.app/.Main}");
        write(dir.resolve("messages"), "EnterScene\nCloseLoginSuccess\n");
        start("reset");
        stillWaiting();
        write(dir.resolve("messages"), READY);
        finished();
        List<String> cmd = Files.readAllLines(calls);
        assertTrue(cmd.stream().anyMatch(c -> c.startsWith("logcat -b main ") && c.contains("--pid=24680 -t ")));
        assertFalse(cmd.stream().anyMatch(c -> c.startsWith("am ")));
        assertEquals("reset", read(size));
    }

    @Test public void earlyExitRestoresPreviousSizeAndClearsActiveRecord() throws Exception {
        start("1920x1080");
        Files.delete(pid);
        finished();
        assertEquals("1920x1080", read(size));
        assertFalse(Files.exists(active));
        assertFalse(Files.exists(state));
        assertFalse(read(calls).contains("am start"));
    }

    @Test public void laterExternalResizeIsNeverUndone() throws Exception {
        start("reset");
        write(size, "1600x900");
        write(logs.resolve("NAP_live.log"), READY);
        finished();
        assertEquals("1600x900", read(size));
        assertFalse(Files.exists(active));
        assertFalse(Files.exists(state));
        assertFalse(read(calls).contains("am start"));
    }

    @Test public void failedWmLeavesRecoveryDataButNoBoostClaim() throws Exception {
        start("1920x1080");
        Files.createFile(dir.resolve("fail"));
        Files.delete(pid);
        finished();
        assertEquals("1310x736", read(size));
        assertEquals("1920x1080", AutoWatcher.parseState(read(state)).pending().restoreArg());
        assertFalse(Files.exists(active));
    }

    @Test public void truncatingStateCancelsWatcherWithoutResettingScreen() throws Exception {
        start("reset");
        write(state, "");
        finished();
        assertEquals("1310x736", read(size));
    }

    @Test public void newSessionCannotBeRemovedByOldWatcher() throws Exception {
        start("reset");
        String next = "55 next 0 com.miHoYo.Nap 85 1156x650 reset\n";
        write(state, next);
        finished();
        assertEquals("1310x736", read(size));
        assertEquals(next, read(state));
    }
}
