package io.rikka.zzzresolution;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.function.IntConsumer;

final class UpdateRelease {
    private static final String REPO = "ayasa520/zzz-resolution";
    static final String LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";
    static final String RELEASES = "https://github.com/" + REPO + "/releases";

    final String version;
    private final int[] numbers;
    private final String apkName;
    private final String apkUrl;

    UpdateRelease(String tag, boolean draft, boolean prerelease) throws IOException {
        if (draft || prerelease) throw new IOException("发布内容不是正式版");
        version = tag.startsWith("v") ? tag.substring(1) : tag;
        numbers = parseVersion(version);
        apkName = "ZzzResolution-" + version + ".apk";
        apkUrl = RELEASES + "/download/" + tag + "/" + apkName;
    }

    private static int[] parseVersion(String version) throws IOException {
        if (version != null && version.matches("[0-9]+\\.[0-9]+\\.[0-9]+")) {
            try {
                return Arrays.stream(version.split("\\.")).mapToInt(Integer::parseInt).toArray();
            } catch (NumberFormatException e) {
                throw new IOException("版本号超出范围", e);
            }
        }
        throw new IOException("无法识别版本号 " + version);
    }

    boolean newerThan(String installed) throws IOException {
        int[] current = parseVersion(installed);
        for (int i = 0; i < numbers.length; i++) {
            if (numbers[i] != current[i]) return numbers[i] > current[i];
        }
        return false;
    }

    boolean matchesApk(String name, String state) {
        return apkName.equals(name) && "uploaded".equals(state);
    }

    Apk apk(String url, long size, String digest) throws IOException {
        if (!apkUrl.equals(url) || size <= 0 || digest == null || !digest.matches("sha256:[0-9a-f]{64}"))
            throw new IOException("GitHub 暂未提供完整的正式版安装包信息");
        return new Apk(version, url, size, digest);
    }

    record Apk(String version, String url, long size, String digest) {
        void copyVerified(InputStream in, OutputStream out, IntConsumer progress)
                throws IOException, NoSuchAlgorithmException {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            long total = 0;
            int last = 0;
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                int n = in.read(buffer);
                if (n == -1) break;
                total += n;
                if (total > size) throw new IOException("更新包大小不符");
                sha.update(buffer, 0, n);
                out.write(buffer, 0, n);
                int percent = (int) (100 * total / size);
                if (percent != last) {
                    progress.accept(percent);
                    last = percent;
                }
            }
            if (total != size) throw new IOException("更新包大小不符");
            StringBuilder actual = new StringBuilder("sha256:");
            for (byte b : sha.digest()) {
                actual.append(Character.forDigit((b & 0xff) >>> 4, 16));
                actual.append(Character.forDigit(b & 15, 16));
            }
            if (!digest.contentEquals(actual)) throw new IOException("更新包校验和不符");
        }
    }
}
