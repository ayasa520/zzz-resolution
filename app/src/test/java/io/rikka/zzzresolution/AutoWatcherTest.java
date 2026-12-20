package io.rikka.zzzresolution;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class AutoWatcherTest {
    private static final String PKG = "com.HoYoverse.Nap";
    private static final String SCENE = "[LOADING][I]: CloseLoginSuccess\n[LOADING][I]: OnAllLoadingFadeOut\n";
    private long processId;

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Path dir, bin, logs, alt, calls, polls, stdout, stderr;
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
        processId = Long.parseLong(new File("/proc/self").getCanonicalFile().getName());
        dir = tmp.getRoot().toPath();
        bin = tmp.newFolder("bin").toPath();
        logs = tmp.newFolder("logs").toPath();
        alt = tmp.newFolder("second logs").toPath();
        calls = Files.createFile(dir.resolve("calls"));
        polls = Files.createFile(dir.resolve("polls"));
        stdout = dir.resolve("stdout");
        stderr = dir.resolve("stderr");
        executable("sleep", "printf . >> polls; exec /bin/sleep 0.025");
        executable("logcat", "echo \"$*\" >> calls; cat messages 2>/dev/null");
    }

    private void handshake(String script) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script, "zzz-logwatch",
                "0", PKG, logs.toString(), alt.toString());
        pb.directory(dir.toFile());
        pb.environment().put("PATH", bin + File.pathSeparator + System.getenv("PATH"));
        watcher = pb.redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (watcher.isAlive() && Files.size(stdout) == 0 && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(read(stderr), "READY\n", read(stdout));
        assertTrue(read(stderr), watcher.isAlive());
    }

    private void send(String input) throws IOException {
        try (var stdin = watcher.getOutputStream()) {
            stdin.write(input.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void start() throws Exception {
        handshake(AutoWatcher.script());
        send(processId + "\n");
    }

    private void finished(boolean scene) throws Exception {
        assertTrue("Watcher did not finish", watcher.waitFor(5, TimeUnit.SECONDS));
        assertEquals(read(stderr), scene, watcher.exitValue() == 0);
        assertEquals("READY\n", read(stdout));
    }

    private void finished() throws Exception {
        finished(true);
    }

    private void stillWaiting() throws Exception {
        // Wait for complete polling cycles, including one after the latest test write.
        long next = Files.size(polls) + 2;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (watcher.isAlive() && Files.size(polls) < next && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(read(stderr), watcher.isAlive() && Files.size(polls) >= next);
        assertEquals("READY\n", read(stdout));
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
        write(logs.resolve("other.log"), SCENE);
        write(logs.resolve("NAP_old.log.bak"), SCENE);
        assertFalse(AutoWatcher.hasReadableLog(logs.toString()));
        write(logs.resolve("nap_example.LOG"), SCENE);
        assertTrue(AutoWatcher.hasReadableLog(logs.toString()));
    }

    @Test public void readyPrecedesPidAndCoversEarlyLaunchEvents() throws Exception {
        Path log = write(logs.resolve("NAP_current.log"), "old messages\n");
        handshake(AutoWatcher.script());
        write(log, SCENE, StandardOpenOption.APPEND);
        assertFalse(watcher.waitFor(120, TimeUnit.MILLISECONDS));
        assertEquals("", read(calls));
        send(processId + "\n");
        finished();
        assertEquals("old messages\n" + SCENE, read(log));
    }

    @Test public void pipeClosedWithoutPidAbortsEvenWithScene() throws Exception {
        handshake(AutoWatcher.script());
        write(logs.resolve("NAP_current.log"), SCENE);
        send("");
        finished(false);
    }

    @Test public void incompleteOrInvalidPidCannotReportSuccess() throws Exception {
        for (String input : new String[]{Long.toString(processId), "0\n", "-1\n", processId + " 1\n", "../self\n", "999999999\n"}) {
            handshake(AutoWatcher.script());
            write(dir.resolve("messages"), SCENE);
            send(input);
            finished(false);
        }
        assertEquals("", read(calls));
    }

    @Test public void disappearanceOfSuppliedProcessAborts() throws Exception {
        Process game = new ProcessBuilder("/bin/sh", "-c", "echo $$; exec /bin/sleep 30").start();
        try {
            handshake(AutoWatcher.script());
            try (java.io.BufferedReader gameOut = new java.io.BufferedReader(
                    new java.io.InputStreamReader(game.getInputStream(), StandardCharsets.UTF_8))) {
                send(gameOut.readLine() + "\n");
            }
            stillWaiting();
        } finally {
            game.destroyForcibly();
            assertTrue(game.waitFor(2, TimeUnit.SECONDS));
        }
        finished(false);
    }

    @Test public void terminationIsNotSceneCompletion() throws Exception {
        start();
        stillWaiting();
        watcher.destroy();
        finished(false);
    }

    @Test public void pollingTimeoutIsNotSceneCompletion() throws Exception {
        handshake(AutoWatcher.script().replace("TIMEOUT=1800", "TIMEOUT=2"));
        send(processId + "\n");
        finished(false);
    }

    @Test public void oldLogAndLoginSceneCannotBeReplayedAfterGateOpens() throws Exception {
        write(logs.resolve("NAP_old.log"), SCENE);
        start();
        stillWaiting();
        Path log = write(logs.resolve("NAP_new.log"),
                "OnAllLoadingFadeOut\n EnterScene\nSceneSwitch： 完成切换\nCloseLoginSuccess\n");
        stillWaiting();
        write(log, "Waiting for next scene\n", StandardOpenOption.APPEND);
        stillWaiting();
        write(log, "[LOADING][I]:  EnterScene\n", StandardOpenOption.APPEND);
        finished();
    }

    @Test public void appendedLogIgnoresOldSessionAndRequiresOrderedFallback() throws Exception {
        Path log = write(logs.resolve("NAP_current.log"), SCENE);
        start();
        write(log, "[LoginFlow] OnClickEnterGame state=EnterServer\nPrepareNextSceneData\n"
                + "OnAllLoadingFadeOut\nOnClickEnterGame state=EnterGame\nEnterScene\n", StandardOpenOption.APPEND);
        stillWaiting();
        write(log, "PrepareNextSceneData\nEnterSceneFailed\nBeforeEnterScene\n", StandardOpenOption.APPEND);
        stillWaiting();
        write(log, "SceneSwitch:完成切换\n", StandardOpenOption.APPEND);
        finished();
    }

    @Test public void returningToLoginAndExtraDownloadsDoNotCountAsEnteringTheGame() throws Exception {
        start();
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
    }

    @Test public void rotatedLogKeepsLoginGateAndHandlesAlternatePath() throws Exception {
        write(logs.resolve("NAP_old.log"), SCENE);
        start();
        write(alt.resolve("nap_1.LOG"), "[LOADING] CloseLoginSuccess\n");
        stillWaiting();
        write(alt.resolve("nap_2.LOG"), "SceneSwitch： 完成切换\n");
        finished();
    }

    @Test public void missingLoginEventsRequireOrderedWorldLoadAndSceneCompletion() throws Exception {
        start();
        Path log = write(logs.resolve("NAP_current.log"),
                "OnAllEntityLoadFinish.\nOnAvatarLoadFinished\nEnterScene\n");
        stillWaiting();
        write(log, "[LOADING][I]: OnAllNpcLoaded\n[LOADING][I]: OnAllEntityLoadFinish.\n",
                StandardOpenOption.APPEND);
        stillWaiting();
        write(log, "OnAllLoadingFadeOut\n", StandardOpenOption.APPEND);
        finished();
    }

    @Test public void truncatedLogIsReadFromBeginning() throws Exception {
        Path log = write(logs.resolve("NAP_old.log"), SCENE + SCENE + SCENE);
        start();
        write(log, SCENE);
        finished();
    }

    @Test public void rewrittenFileCanAlreadyBeLargerAtFirstPoll() throws Exception {
        Path log = write(logs.resolve("NAP_current.log"), "Older content before a restart\n");
        start();
        write(log, SCENE + "More data after the scene\n");
        finished();
    }

    @Test public void incrementalScanPreservesSplitMarkersAndCountsUtf8Bytes() throws Exception {
        start();
        Path log = write(logs.resolve("NAP_current.log"), "正在加载\r\nCloseLoginSucc");
        stillWaiting();
        write(log, "ess\n切换场景\nEnterScene", StandardOpenOption.APPEND);
        stillWaiting();
        write(log, "Failed\r\nOnAllLoad", StandardOpenOption.APPEND);
        stillWaiting();
        write(log, "ingFadeOut\n", StandardOpenOption.APPEND);
        finished();
    }

    @Test public void fastRotationDrainsOldFileBeforeSwitching() throws Exception {
        Path old = write(logs.resolve("NAP_old.log"), "earlier session\n");
        handshake(AutoWatcher.script());
        write(old, "CloseLoginSuccess\n", StandardOpenOption.APPEND);
        Path next = write(alt.resolve("nap_new.log"), "EnterScene\n");
        Files.setLastModifiedTime(next, Files.getLastModifiedTime(old));
        send(processId + "\n");
        finished();
    }

    @Test public void resurfacingEarlierFileDoesNotReplayItsPriorScene() throws Exception {
        Path older = write(logs.resolve("NAP_1.log"), SCENE);
        Files.setLastModifiedTime(older, FileTime.fromMillis(System.currentTimeMillis() - 5000));
        Path latest = write(logs.resolve("NAP_2.log"), "previous session\n");
        handshake(AutoWatcher.script());
        Files.delete(latest);
        write(older, "login screen\n", StandardOpenOption.APPEND);
        send(processId + "\n");
        stillWaiting();
        write(older, SCENE, StandardOpenOption.APPEND);
        finished();
    }

    @Test public void rewriteAfterAnIncrementalReadMayAlreadyBeLonger() throws Exception {
        start();
        Path log = write(logs.resolve("NAP_current.log"), "login screen\n");
        stillWaiting();
        write(log, SCENE + "more data\n");
        finished();
    }

    @Test public void stalledFileAlsoAllowsProcessLogFallback() throws Exception {
        start();
        write(logs.resolve("NAP_current.log"), "Only the login scene is written here\nEnterScene\n");
        stillWaiting();
        write(dir.resolve("messages"), SCENE);
        finished();
    }

    @Test public void unrelatedFileWritesDoNotPreventLogcatFallback() throws Exception {
        start();
        Path log = write(logs.resolve("NAP_current.log"), "Login screen\n");
        stillWaiting();
        write(dir.resolve("messages"), SCENE);
        for (int i = 0; i < 100 && watcher.isAlive(); i++) {
            write(log, "Download progress\n", StandardOpenOption.APPEND);
            Thread.sleep(15);
        }
        assertFalse("File updates must not delay logcat forever", watcher.isAlive());
        finished();
    }

    @Test public void logcatIsScopedToTheSuppliedPidAndSnapshotTime() throws Exception {
        Files.delete(logs);
        write(dir.resolve("messages"), "EnterScene\nCloseLoginSuccess\n");
        long before = System.currentTimeMillis();
        handshake(AutoWatcher.script());
        long ready = System.currentTimeMillis();
        send(processId + "\n");
        stillWaiting();
        write(dir.resolve("messages"), SCENE);
        finished();
        var commands = Files.readAllLines(calls);
        assertFalse(commands.isEmpty());
        String prefix = "-b main -d -v raw --pid=" + processId + " -t ";
        for (String cmd : commands) {
            assertTrue(cmd, cmd.startsWith(prefix));
            String since = cmd.substring(prefix.length()).split(" ")[0];
            assertTrue(since, since.matches("[0-9]+\\.[0-9]{3}"));
            long snapshot = Long.parseLong(since.replace(".", ""));
            assertTrue(cmd, snapshot >= before && snapshot <= ready);
            assertEquals(commands.get(0), cmd);
        }
    }

    @Test public void unrelatedLogcatSceneCannotCompleteFileGate() throws Exception {
        write(dir.resolve("messages"), "EnterScene\n");
        start();
        Path log = write(logs.resolve("NAP_current.log"), "CloseLoginSuccess\n");
        stillWaiting();
        write(log, "EnterScene\n", StandardOpenOption.APPEND);
        finished();
    }

    @Test public void missingDateFractionsStillUseLaunchSecondsAndPid() throws Exception {
        long seconds = System.currentTimeMillis() / 1000;
        executable("date", "case \"$1\" in +%s) echo " + seconds + " ;; *) echo " + seconds + ". ;; esac");
        write(dir.resolve("messages"), SCENE);
        start();
        finished();
        assertTrue(read(calls).contains("--pid=" + processId + " -t " + seconds + ".000 "));
    }
}
