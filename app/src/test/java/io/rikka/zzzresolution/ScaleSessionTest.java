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
        AutoWatcher.WatchState parsed = AutoWatcher.parseState("12345 abcdef0123456789\n");
        assertNotNull(parsed);
        assertEquals(12345, parsed.pid());
        assertEquals("abcdef0123456789", parsed.token());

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

        assertNull(AutoWatcher.parseActive(null));
        assertNull(AutoWatcher.parseActive(""));
        assertNull(AutoWatcher.parseActive("0 75 com.HoYoverse.Nap"));
        assertNull(AutoWatcher.parseActive("14195 30 com.HoYoverse.Nap"));
        assertNull(AutoWatcher.parseActive("14195 105 com.HoYoverse.Nap"));
        assertNull(AutoWatcher.parseActive("14195 75"));
        assertNull(AutoWatcher.parseActive("14195 73 com.HoYoverse.Nap"));
    }

    @Test public void recoveryRecordKeepsOwnerAndOriginalSizeEvenAfterWatcherDies() {
        RenderScale.Size physical = new RenderScale.Size(1080, 2400);
        RenderScale.Size previous = new RenderScale.Size(900, 2000);
        RenderScale.Size boot = new RenderScale.Size(590, 1310);
        for (RenderScale.Size original : new RenderScale.Size[]{previous, null}) {
            AutoWatcher.Pending pending = new AutoWatcher.Pending(10, PixelWorker.GAME_CN, 75, boot, original,
                    RenderScale.ResizeOverride.DISABLED);
            AutoWatcher.WatchState record = new AutoWatcher.WatchState(0, "abc", pending);
            assertEquals(record, AutoWatcher.parseState(record.encode()));
            assertTrue(pending.belongsTo(10, PixelWorker.GAME_CN));
            assertFalse(pending.belongsTo(0, PixelWorker.GAME_CN));
            assertFalse(pending.belongsTo(10, PixelWorker.GAME_GLOBAL));
            RenderScale.DisplayState current = new RenderScale.DisplayState(physical, boot);
            assertTrue(pending.matches(current));
            assertFalse(pending.matches(new RenderScale.DisplayState(physical, previous)));
            assertEquals(new RenderScale.DisplayState(physical, original), pending.original(current));
        }
        assertNull(AutoWatcher.parseState("0 abc 0 com.miHoYo.Nap 78 590x1310 reset"));
        assertNull(AutoWatcher.parseState("42 abc 0 random.package 75 590x1310 reset"));
        assertNull(AutoWatcher.parseState("42 abc 0 com.miHoYo.Nap 75 590x1310 unknown"));
        assertNull(AutoWatcher.parseState("42 abc 0 com.miHoYo.Nap 75 590x1310 reset extra"));
        assertEquals(RenderScale.ResizeOverride.UNAVAILABLE,
                AutoWatcher.parseState("42 abc 0 com.miHoYo.Nap 75 590x1310 reset").pending().resizeBefore());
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
