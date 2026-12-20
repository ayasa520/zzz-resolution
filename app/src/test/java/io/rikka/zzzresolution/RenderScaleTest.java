package io.rikka.zzzresolution;

import static org.junit.Assert.*;

import io.rikka.zzzresolution.RenderScale.DisplayState;
import io.rikka.zzzresolution.RenderScale.Size;
import io.rikka.zzzresolution.RenderScale.ResizeOverride;
import java.io.IOException;
import org.junit.Test;

public class RenderScaleTest {
    private static final Size QHD = new Size(2560, 1440);

    @Test public void calibratedGlobal() {
        assertEquals(new Size(1178, 662), RenderScale.bootSize(QHD, 100));
        assertEquals(new Size(1570, 884), RenderScale.bootSize(QHD, 75));
        assertEquals(new Size(1812, 1020), RenderScale.bootSize(QHD, 65));
        assertEquals(new Size(2356, 1326), RenderScale.bootSize(QHD, 50));
    }

    @Test public void bootAreaIsLandscapeForEveryPhysicalOrientation() {
        for (Size screen : new Size[]{QHD, new Size(1768, 2208), new Size(3440, 1440),
                new Size(1080, 2400), new Size(1280, 720)}) {
            for (int p = RenderScale.MIN; p <= RenderScale.MAX; p += RenderScale.STEP) {
                Size size = RenderScale.bootSize(screen, p);
                assertEquals(size, size.landscape());
                assertEquals(size, RenderScale.bootSize(screen.landscape(), p));
                assertEquals(0, size.width() % 2);
                assertEquals(0, size.height() % 2);
                assertEquals(p, 100d * 1296d / 1.1 / size.width(), 0.11);
                assertEquals(size.height(), size.width() * (double) screen.shortSide()
                        / screen.longSide(), 1.0);
            }
        }
    }

    @Test public void unsupportedAreasAreNotSilentlyClampedToDisplay() {
        Size hd = new Size(1280, 720);
        assertFalse(RenderScale.bootSize(hd, 50).fits(hd));
        assertTrue(RenderScale.bootSize(hd, 100).fits(hd));
        assertTrue(RenderScale.bootSize(QHD, 50).fits(QHD));
    }

    @Test public void customDisplayIsReadWithoutCreatingAnyRestoreCommand() throws Exception {
        DisplayState display = RenderScale.parseWmSize(
                "Physical size : 1080 X 2400\nOverride size: 900 × 2000\n");
        assertEquals(new Size(900, 2000), display.current());
        assertEquals(new Size(1500, 675), RenderScale.estimated3d(display.current(), 75));
        assertEquals(display.current(), Size.parse(display.current().encode()));
        assertThrows(IllegalArgumentException.class, () -> Size.parse("123x0"));
        assertThrows(IllegalArgumentException.class, () -> Size.parse("123x999 reset"));
    }

    @Test public void estimatedSceneSizeIsNotTheBootArea() {
        assertEquals(new Size(1920, 1080), RenderScale.estimated3d(QHD, 75));
        assertEquals(new Size(2560, 1440), RenderScale.estimated3d(QHD, 100));
        assertEquals(new Size(1800, 810), RenderScale.estimated3d(new Size(1080, 2400), 75));
    }

    @Test public void rejectInvalidPercents() {
        for (int invalid : new int[]{0, 30, 45, 52, 99, 105}) {
            assertThrows(IllegalArgumentException.class,
                    () -> RenderScale.bootSize(QHD, invalid));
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
