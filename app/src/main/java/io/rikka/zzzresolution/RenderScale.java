package io.rikka.zzzresolution;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure display-size math for zero-file-modification ZZZ 3D render scaling.
 *
 * <p>Estimates the startup render scale as target width divided by the screen width and
 * anti-aliasing factor, assuming maximum render precision. The technique relies on the game
 * retaining that scale when Android returns to the user's full display size.
 */
final class RenderScale {
    static final int MIN = 50, MAX = 100, STEP = 5;
    static final int DEFAULT = 0;

    /** Default mobile target width (1080) divided by default TAA scale factor (1.1). */
    static final float BASE_TARGET_WIDTH = 1080f;
    static final float DEFAULT_AA_FACTOR = 1.1f;
    static final float EFFECTIVE_BASE_WIDTH = BASE_TARGET_WIDTH / DEFAULT_AA_FACTOR;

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

        boolean isPortrait() {
            return height > width;
        }

        String toWmArg() {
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

        String restoreArg() {
            return isOverridden() ? override.toWmArg() : "reset";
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

    /**
     * Estimates the temporary {@code wm size} for the requested percentage with default TAA.
     */
    static Size overrideSize(Size physical, int percent) {
        return overrideSize(physical, percent, true);
    }

    /** Match the user's in-game AA setting. SMAA and disabled AA omit the TAA divisor. */
    static Size overrideSize(Size physical, int percent, boolean taa) {
        validatePercent(percent);
        float rawLong = (taa ? EFFECTIVE_BASE_WIDTH : BASE_TARGET_WIDTH) * 100f / percent;
        int bootLong = roundEven(rawLong, MIN_LONG, MAX_DIM);
        float rawShort = bootLong * (float) physical.shortSide() / physical.longSide();
        int bootShort = roundEven(rawShort, MIN_SHORT, MAX_DIM);
        return physical.isPortrait() ? new Size(bootShort, bootLong) : new Size(bootLong, bootShort);
    }

    /** Infers the nearest configured target percentage from an active temporary override size. */
    static int inferPercent(Size override) {
        if (override == null) return DEFAULT;
        float raw = EFFECTIVE_BASE_WIDTH * 100f / override.longSide();
        int snapped = Math.round(raw / STEP) * STEP;
        return Math.max(MIN, Math.min(MAX, snapped));
    }

    /** Estimates the default stock 3D render scale percentage on the given physical screen. */
    static int stockPercent(Size physical) {
        float ratio = Math.min(1f, EFFECTIVE_BASE_WIDTH / physical.longSide());
        return Math.round(ratio * 100f);
    }

    /** Estimates the 3D render pixel dimensions on full-screen landscape output. */
    static Size estimated3d(Size physical, int percent) {
        float scale = percent <= DEFAULT
                ? Math.min(1f, EFFECTIVE_BASE_WIDTH / physical.longSide())
                : percent / 100f;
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
