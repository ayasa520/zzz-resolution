package io.rikka.zzzresolution;

import static org.junit.Assert.*;

import io.rikka.zzzresolution.ScaleSession.Recovery;
import io.rikka.zzzresolution.ScaleSession.State;
import org.junit.Test;

public class ScaleSessionTest {
    @Test public void noResultBeforeSuccessfulRead() {
        for (State state : new State[]{
                ScaleSession.EMPTY,
                new State(true, -1, 0, 75, -1, false, Recovery.NONE, 0, 0, 0, 0, "status", ""),
                new State(false, -1, 0, 75, -1, false, Recovery.NONE, 0, 0, 0, 0, "", "denied")
        }) {
            assertFalse(state.hasResult());
            assertFalse(state.overrideActive());
            assertFalse(state.boostActive());
            assertSame(state, state.select(85));
            assertEquals(75, state.target());
        }
    }

    @Test public void shizukuAdbAndRootBothHaveFullControl() {
        for (int uid : new int[]{0, 2000}) {
            State normal = new State(false, 0, 0, 75, uid, false, Recovery.NONE, 2560, 1440, 0, 0, "status", "");
            assertTrue(normal.hasResult());
            assertTrue(normal.canControl());
            assertFalse(normal.overrideActive());
            assertFalse(normal.boostActive());
            assertFalse(normal.canRestoreScreen());
            assertFalse(normal.canReturnToGame());

            State selected = normal.select(100);
            assertEquals(100, selected.target());

            State overridden = new State(false, 75, 75, 75, uid, true,
                    new Recovery(true, false, true), 2560, 1440, 1310, 736, "launch", "");
            assertTrue(overridden.overrideActive());
            assertFalse(overridden.boostActive());
            assertTrue(overridden.recovery().watching());
            assertTrue(overridden.canRestoreScreen());
            assertFalse(overridden.canReturnToGame());

            State boosted = new State(false, 75, 75, 75, uid, true, Recovery.NONE, 2560, 1440, 0, 0, "status", "");
            assertFalse(boosted.overrideActive());
            assertTrue(boosted.boostActive());
            assertFalse(boosted.canRestoreScreen());
            assertFalse(boosted.canReturnToGame());
        }
    }

    @Test public void boostNotActiveWhenGameNotRunning() {
        State stopped = new State(false, 0, 75, 75, 2000, false, Recovery.NONE, 2560, 1440, 0, 0, "status", "");
        assertFalse(stopped.boostActive());
        assertFalse(stopped.canRestoreScreen());
    }

    @Test public void onlyAnOwnedTemporarySizeShowsScreenRecovery() {
        State stopped = new State(false, 75, 0, 75, 2000, false, Recovery.NONE,
                2560, 1440, 1310, 736, "status", "");
        assertTrue(stopped.canRestoreScreen());
        State watchingOnly = new State(false, 0, 0, 75, 2000, true,
                new Recovery(true, true, false), 2560, 1440, 0, 0, "status", "");
        assertFalse(watchingOnly.canRestoreScreen());
        assertTrue(watchingOnly.select(65).recovery().resizeWarning());
        assertFalse(watchingOnly.select(65).recovery().logReadable());
        State normal = new State(false, 0, 0, 75, 2000, true,
                new Recovery(false, true, false), 2560, 1440, 0, 0, "normal", "");
        assertFalse(normal.canRestoreScreen());
        assertFalse(normal.boostActive());
        assertTrue(normal.canReturnToGame());
    }

    @Test public void autoWatcherStateAndActiveParsing() {
        assertNull(AutoWatcher.parseState("12345 abcdef0123456789"));
        assertNull(AutoWatcher.parseState(null));
        assertNull(AutoWatcher.parseState(""));
        assertNull(AutoWatcher.parseState("0 token"));
        assertNull(AutoWatcher.parseState("notapid token"));
        assertNull(AutoWatcher.parseState("12345 "));

        AutoWatcher.ActiveSession active = AutoWatcher.parseActive("14195 75 com.HoYoverse.Nap\n");
        assertNotNull(active);
        assertEquals(14195, active.pid());
        assertEquals(75, active.percent());
        assertEquals("com.HoYoverse.Nap", active.pkg());
        assertFalse(active.parentFallback());
        assertTrue(AutoWatcher.parseActive("14195 75 com.miHoYo.Nap parent").parentFallback());
        assertNull(AutoWatcher.parseActive("14195 75 com.miHoYo.Nap other"));
        assertNull(AutoWatcher.parseActive("14195 75 com.miHoYo.Nap parent extra"));

        assertNull(AutoWatcher.parseActive(null));
        assertNull(AutoWatcher.parseActive(""));
        assertNull(AutoWatcher.parseActive("0 75 com.HoYoverse.Nap"));
        assertNull(AutoWatcher.parseActive("14195 30 com.HoYoverse.Nap"));
        assertNull(AutoWatcher.parseActive("14195 105 com.HoYoverse.Nap"));
        assertNull(AutoWatcher.parseActive("14195 75"));
        assertNull(AutoWatcher.parseActive("14195 73 com.HoYoverse.Nap"));
    }

    @Test public void recoveryRequiresTheExactTaskAndAndroidProfile() {
        RenderScale.Size display = new RenderScale.Size(2400, 1080);
        RenderScale.Size boot = new RenderScale.Size(1310, 590);
        AutoWatcher.Pending pending = new AutoWatcher.Pending(10, PixelWorker.GAME_CN, 75, boot, display,
                RenderScale.ResizeOverride.DISABLED);
        AutoWatcher.WatchState record = new AutoWatcher.WatchState(223, AutoWatcher.nonce(), pending, 0, 0);
        assertEquals(record, AutoWatcher.parseState(record.encode()));
        AutoWatcher.WatchState active = record.attach(112, 23456);
        assertEquals(active, AutoWatcher.parseState(active.encode()));
        assertEquals(112, active.taskId());
        assertEquals(23456, active.gamePid());
        assertTrue(pending.belongsTo(10, PixelWorker.GAME_CN));
        assertFalse(pending.belongsTo(0, PixelWorker.GAME_CN));
        assertFalse(pending.belongsTo(10, PixelWorker.GAME_GLOBAL));
        assertNull(AutoWatcher.parseState(record.encode().replace("1310x590", "4000x2000")));
        assertNull(AutoWatcher.parseState(record.encode().replace(" 75 ", " 73 ")));
        assertNull(AutoWatcher.parseState(record.encode().replace(PixelWorker.GAME_CN, "unrelated.package")));
        assertNull(AutoWatcher.parseState(active.encode().replace(" 112 ", " -1 ")));
        assertNull(AutoWatcher.parseState("42 abc 0 com.miHoYo.Nap 75 590x1310 reset DISABLED"));
    }

    @Test public void parentRecoverySurvivesInterruptionAndAcceptsExistingDirectRecords() {
        String direct = "45 " + AutoWatcher.nonce() + " 0 com.miHoYo.Nap 100 1178x662 2560x1440 DEFAULT 21 0";
        AutoWatcher.WatchState start = AutoWatcher.parseState(direct);
        assertNotNull(start);
        assertEquals(0, start.parentId());
        assertEquals(direct, start.encode());
        AutoWatcher.WatchState nested = start.withParent(22);
        assertEquals(nested, AutoWatcher.parseState(nested.encode()));
        AutoWatcher.WatchState running = nested.attach(21, 992);
        assertEquals(22, running.parentId());
        assertEquals(running, AutoWatcher.parseState(running.encode()));
        assertNull(AutoWatcher.parseState(direct + " 21"));
        assertNull(AutoWatcher.parseState(direct + " -1"));
        assertNull(AutoWatcher.parseState(direct + " 22 23"));
        assertNull(AutoWatcher.parseState(direct.replace(" 21 0", " 0 0") + " 22"));
    }

    @Test public void onlyExplicitRestartActionsCanStopAnExistingGame() {
        for (String action : new String[]{"launch", "apply", "normal", "status", "resume", "restore", ""})
            assertFalse(PixelWorker.restartAllowed(action));
        assertTrue(PixelWorker.restartAllowed("restart"));
        assertTrue(PixelWorker.restartAllowed("restart-normal"));
        assertTrue(PixelWorker.isScaled("restart"));
        assertFalse(PixelWorker.isScaled("restart-normal"));
        assertTrue(PixelWorker.isRecovery("resume"));
        assertTrue(PixelWorker.isRecovery("restore"));
    }

    @Test public void selectsMainProcessForTheRequestedAndroidUser() {
        String processes = "  PID   UID NAME\n"
                + "  123 1010175 com.miHoYo.Nap\n"
                + "  124 10175 com.miHoYo.Nap:service\n"
                + "  125 10176 com.miHoYo.Nap.bilibili\n"
                + "  126 10175 com.miHoYo.Nap\n";
        assertEquals(126, PixelWorker.findGamePid(processes, 0, PixelWorker.GAME_CN));
        assertEquals(123, PixelWorker.findGamePid(processes, 10, PixelWorker.GAME_CN));
        assertEquals(125, PixelWorker.findGamePid(processes, 0, PixelWorker.GAME_BILIBILI));
        assertEquals(0, PixelWorker.findGamePid(processes, 0, PixelWorker.GAME_GLOBAL));
    }

    @Test public void clampDraftFallsBackOnInvalidValues() {
        assertEquals(75, ScaleSession.clampDraft(0));
        assertEquals(75, ScaleSession.clampDraft(30));
        assertEquals(75, ScaleSession.clampDraft(73));
        assertEquals(85, ScaleSession.clampDraft(85));
        assertEquals(100, ScaleSession.clampDraft(100));
    }
}
