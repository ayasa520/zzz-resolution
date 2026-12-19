package io.rikka.zzzresolution;

import static org.junit.Assert.*;

import io.rikka.zzzresolution.RenderScale.DisplayState;
import io.rikka.zzzresolution.RenderScale.Size;
import io.rikka.zzzresolution.RenderScale.ResizeOverride;
import java.io.IOException;
import org.junit.Test;

public class RenderScaleTest {
    @Test public void nearlySquareAndSmallDisplaysKeepTheStartupOrientation() {
        Size foldable = new Size(2208, 1768);
        assertEquals(new Size(982, 786), RenderScale.overrideSize(foldable, 100));
        assertEquals(new Size(1080, 864), RenderScale.overrideSize(foldable, 100, false));
        assertEquals(new Size(926, 1156), RenderScale.overrideSize(new Size(1768, 2208), 85));
        assertEquals(new Size(1964, 1104), RenderScale.overrideSize(new Size(1280, 720), 50));
    }

    @Test public void nonTaaUsesFullBaseWidthWithoutChangingTheDefault() {
        Size landscape = new Size(2560, 1440);
        assertEquals(new Size(1440, 810), RenderScale.overrideSize(landscape, 75, false));
        assertEquals(new Size(1080, 608), RenderScale.overrideSize(landscape, 100, false));
        assertEquals(new Size(648, 1440), RenderScale.overrideSize(new Size(1080, 2400), 75, false));
        for (int p = RenderScale.MIN; p <= RenderScale.MAX; p += RenderScale.STEP) {
            assertEquals(RenderScale.overrideSize(landscape, p), RenderScale.overrideSize(landscape, p, true));
            assertEquals(1080f * 100f / p, RenderScale.overrideSize(landscape, p, false).longSide(), 1f);
        }
    }

    @Test public void customDisplayIsTheBaseAndNeverInferredToBeABoost() throws Exception {
        DisplayState display = RenderScale.parseWmSize(
                "Physical size : 1080 X 2400\nOverride size: 900 × 2000\n");
        assertEquals(new Size(900, 2000), display.current());
        assertEquals("900x2000", display.restoreArg());
        assertEquals("reset", new DisplayState(display.physical(), null).restoreArg());
        assertEquals(new Size(1500, 675), RenderScale.estimated3d(display.current(), 75));
        assertEquals(display.current(), Size.parse(display.restoreArg()));
        assertThrows(IllegalArgumentException.class, () -> Size.parse("123x0"));
        assertThrows(IllegalArgumentException.class, () -> Size.parse("123x999 reset"));
    }

    @Test public void landscapeOverrideSizeAndRoundTripInference() {
        Size phys = new Size(2560, 1440);
        for (int p = RenderScale.MIN; p <= RenderScale.MAX; p += RenderScale.STEP) {
            Size boot = RenderScale.overrideSize(phys, p);
            assertFalse(boot.isPortrait());
            assertEquals(0, boot.width() % 2);
            assertEquals(0, boot.height() % 2);
            assertEquals(p, RenderScale.inferPercent(boot));
        }
        assertEquals(new Size(1310, 736), RenderScale.overrideSize(phys, 75));
        assertEquals(new Size(982, 552), RenderScale.overrideSize(phys, 100));
    }

    @Test public void portraitAndUltrawidePreserveOrientationAndAspectRatio() {
        Size phone = new Size(1080, 2400);
        Size boot75 = RenderScale.overrideSize(phone, 75);
        assertTrue(boot75.isPortrait());
        assertEquals(1310, boot75.longSide());
        assertEquals(590, boot75.shortSide());
        assertEquals(75, RenderScale.inferPercent(boot75));

        Size boot100 = RenderScale.overrideSize(phone, 100);
        assertTrue(boot100.isPortrait());
        assertEquals(982, boot100.longSide());
        assertEquals(442, boot100.shortSide());
        assertEquals(100, RenderScale.inferPercent(boot100));

        Size ultrawide = new Size(3440, 1440);
        Size uw75 = RenderScale.overrideSize(ultrawide, 75);
        assertFalse(uw75.isPortrait());
        assertEquals(1310, uw75.width());
        assertEquals(548, uw75.height());
        assertEquals(75, RenderScale.inferPercent(uw75));
    }

    @Test public void stockPercentAndEstimated3dAcrossScreens() {
        Size qhd = new Size(2560, 1440);
        assertEquals(38, RenderScale.stockPercent(qhd));
        assertEquals(new Size(982, 552), RenderScale.estimated3d(qhd, RenderScale.DEFAULT));
        assertEquals(new Size(1920, 1080), RenderScale.estimated3d(qhd, 75));
        assertEquals(new Size(2560, 1440), RenderScale.estimated3d(qhd, 100));

        Size fhd = new Size(1920, 1080);
        assertEquals(51, RenderScale.stockPercent(fhd));

        Size hd = new Size(1280, 720);
        assertEquals(77, RenderScale.stockPercent(hd));
    }

    @Test public void rejectInvalidPercents() {
        for (int invalid : new int[]{0, 30, 45, 52, 99, 105}) {
            assertThrows(IllegalArgumentException.class,
                    () -> RenderScale.overrideSize(new Size(2560, 1440), invalid));
        }
    }

    @Test public void parseWmSizeAndForceResize() throws Exception {
        DisplayState normal = RenderScale.parseWmSize("Physical size: 2560x1440\n");
        assertEquals(new Size(2560, 1440), normal.physical());
        assertNull(normal.override());
        assertFalse(normal.isOverridden());

        DisplayState sameOverride = RenderScale.parseWmSize(
                "Physical size: 2560x1440\nOverride size: 2560x1440\n");
        assertFalse(sameOverride.isOverridden());

        DisplayState overridden = RenderScale.parseWmSize(
                "Physical size: 2560x1440\nOverride size: 1310x736\n");
        assertEquals(new Size(2560, 1440), overridden.physical());
        assertEquals(new Size(1310, 736), overridden.override());
        assertTrue(overridden.isOverridden());

        assertThrows(IOException.class, () -> RenderScale.parseWmSize("invalid output"));

        String dumpEnabled = "ChangeId(174042936; name=FORCE_RESIZE_APP; disabled; "
                + "packageOverrides={com.HoYoverse.Nap=true}; overridable)\n";
        assertEquals(ResizeOverride.ENABLED, RenderScale.parseResizeOverride(dumpEnabled, "com.HoYoverse.Nap"));
        assertEquals(ResizeOverride.DEFAULT, RenderScale.parseResizeOverride(dumpEnabled, "com.miHoYo.Nap"));
        assertEquals(ResizeOverride.DEFAULT, RenderScale.parseResizeOverride(dumpEnabled, "HoYoverse.Nap"));
        assertEquals(ResizeOverride.ENABLED, RenderScale.parseResizeOverride(dumpEnabled.replace("Nap=true", "Nap = true"),
                "com.HoYoverse.Nap"));

        String dumpDisabled = "ChangeId(174042936; name=FORCE_RESIZE_APP; disabled; overridable)\n";
        assertEquals(ResizeOverride.DEFAULT, RenderScale.parseResizeOverride(dumpDisabled, "com.HoYoverse.Nap"));
    }

    @Test public void onlyAssistantEnabledOverridesNeedUndoing() {
        String dump = "ChangeId(174042936; name=FORCE_RESIZE_APP; disabled; "
                + "packageOverrides={com.miHoYo.Nap=false, com.miHoYo.Nap.bilibili=true})";
        assertEquals(ResizeOverride.DISABLED, RenderScale.parseResizeOverride(dump, PixelWorker.GAME_CN));
        assertEquals(ResizeOverride.ENABLED, RenderScale.parseResizeOverride(dump, PixelWorker.GAME_BILIBILI));
        assertEquals(ResizeOverride.DEFAULT, RenderScale.parseResizeOverride(dump, PixelWorker.GAME_GLOBAL));
        assertEquals(ResizeOverride.UNAVAILABLE, RenderScale.parseResizeOverride("", PixelWorker.GAME_GLOBAL));
        assertEquals("keep", ResizeOverride.UNAVAILABLE.undoCommand());
        assertEquals("keep", ResizeOverride.ENABLED.undoCommand());
        assertEquals("reset", ResizeOverride.DEFAULT.undoCommand());
        assertEquals("disable", ResizeOverride.DISABLED.undoCommand());
    }
}
