package io.rikka.zzzresolution;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Geometry of the fullscreen game task and the scene rendered inside it.
 *
 * <p>Estimates the startup render scale as target width divided by the game area width and
 * anti-aliasing factor, assuming maximum render precision. The technique relies on the game
 * retaining that scale when Android returns to the user's full display size.
 */
final class RenderScale {
    static final int MIN = 50, MAX = 100, STEP = 5;
    static final int DEFAULT = 0;

    private static final int MIN_LONG = 640;
    private static final int MIN_SHORT = 360;
    private static final int MAX_DIM = 4096;

    private static final Pattern SIZE = Pattern.compile("(\\d+)\\s*[xX×]\\s*(\\d+)");
    private static final Pattern PHYSICAL = Pattern.compile("(?i)Physical\\s+size\\s*:\\s*" + SIZE);
    private static final Pattern OVERRIDE = Pattern.compile("(?i)Override\\s+size\\s*:\\s*" + SIZE);

    record Size(int width, int height) {
        Size {
            if (width <= 0 || height <= 0) {
                throw new IllegalArgumentException("无效尺寸: " + width + "x" + height);
            }
        }

        int longSide() {
            return Math.max(width, height);
        }

        int shortSide() {
            return Math.min(width, height);
        }

        Size landscape() {
            return width >= height ? this : new Size(height, width);
        }

        boolean fits(Size display) {
            return width <= display.longSide() && height <= display.shortSide();
        }

        String encode() {
            return width + "x" + height;
        }

        static Size parse(String value) {
            Matcher m = SIZE.matcher(value);
            if (!m.matches()) throw new IllegalArgumentException("无效尺寸 " + value);
            return new Size(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
        }

        String formatLandscape() {
            return longSide() + " × " + shortSide();
        }
    }

    record DisplayState(Size physical, Size override) {
        boolean isOverridden() {
            return override != null && !override.equals(physical);
        }

        Size current() {
            return isOverridden() ? override : physical;
        }

    }

    static void validatePercent(int percent) {
        if (percent < MIN || percent > MAX || percent % STEP != 0) {
            throw new IllegalArgumentException("渲染比例须为 50% 到 100% 之间的 5% 整数倍");
        }
    }

    static int roundEven(float value, int min, int max) {
        int even = Math.round(value / 2f) * 2;
        if (even > max) even = max & ~1;
        if (even < min) even = (min + 1) & ~1;
        return even;
    }

    // International 3.4.0 reported 0.460227 at 2560 px, and 1.000154
    // after starting at 1178 px. Scale the same calibration for every preset.
    static Size bootSize(Size display, int percent) {
        validatePercent(percent);
        int width = roundEven(1296f / 1.1f * 100f / percent, MIN_LONG, MAX_DIM);
        int height = roundEven(width * (float) display.shortSide() / display.longSide(), MIN_SHORT, MAX_DIM);
        return new Size(width, height);
    }

    /** Estimates the 3D render pixel dimensions on full-screen landscape output. */
    static Size estimated3d(Size physical, int percent) {
        validatePercent(percent);
        float scale = percent / 100f;
        int w = Math.max(1, Math.round(physical.longSide() * scale));
        int h = Math.max(1, Math.round(physical.shortSide() * scale));
        return new Size(w, h);
    }

    static DisplayState parseWmSize(String text) throws IOException {
        if (text == null) throw new IOException("无法读取屏幕尺寸");
        Matcher phys = PHYSICAL.matcher(text);
        if (!phys.find()) throw new IOException("无法解析物理屏幕尺寸: " + text.trim());
        Size physical = new Size(Integer.parseInt(phys.group(1)), Integer.parseInt(phys.group(2)));
        Matcher over = OVERRIDE.matcher(text);
        Size override = over.find()
                ? new Size(Integer.parseInt(over.group(1)), Integer.parseInt(over.group(2)))
                : null;
        return new DisplayState(physical, override);
    }

    enum ResizeOverride {
        UNAVAILABLE, DEFAULT, ENABLED, DISABLED;

        // Never remove a pre-existing opt-in. An explicit opt-out differs from no override.
        String undoCommand() {
            return switch (this) {
                case DEFAULT -> "reset";
                case DISABLED -> "disable";
                default -> "keep";
            };
        }
    }

    static ResizeOverride parseResizeOverride(String compatDump, String pkg) {
        if (compatDump == null || pkg == null || pkg.isEmpty()) return ResizeOverride.UNAVAILABLE;
        Pattern entry = Pattern.compile("(?:^|[\\s,{])" + Pattern.quote(pkg)
                + "\\s*=\\s*(true|false)(?=[\\s,};)]|$)");
        for (String line : compatDump.split("\\R")) {
            if (!line.contains("name=FORCE_RESIZE_APP")) continue;
            Matcher value = entry.matcher(line);
            if (!value.find()) return ResizeOverride.DEFAULT;
            return Boolean.parseBoolean(value.group(1)) ? ResizeOverride.ENABLED : ResizeOverride.DISABLED;
        }
        return ResizeOverride.UNAVAILABLE;
    }
}
