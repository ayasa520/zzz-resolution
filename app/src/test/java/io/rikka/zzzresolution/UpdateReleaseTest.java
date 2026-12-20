package io.rikka.zzzresolution;

import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.*;

public class UpdateReleaseTest {
    private static final String NAME = "ZzzResolution-0.3.3.apk";
    private static final String URL = "https://github.com/ayasa520/zzz-resolution/releases/download/v0.3.3/" + NAME;
    private static final String DIGEST = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    private static UpdateRelease release(String tag) throws IOException {
        return new UpdateRelease(tag, false, false);
    }

    @Test public void comparesAllVersionNumbers() throws Exception {
        assertTrue(release("v1.10.0").newerThan("1.9.99"));
        assertTrue(release("0.3.4").newerThan("0.3.3"));
        assertFalse(release("v0.3.3").newerThan("0.3.3"));
        assertFalse(release("v0.3.3").newerThan("1.8.0"));
        assertFalse(release("v1.99.99").newerThan("2.0.0"));
    }

    @Test public void rejectsUnofficialOrMalformedVersions() {
        assertThrows(IOException.class, () -> new UpdateRelease("v0.3.3", true, false));
        assertThrows(IOException.class, () -> new UpdateRelease("v0.3.3", false, true));
        for (String version : List.of("0.3.3-beta", "1.6", "0.3.3.0", "0.3.9999999999")) {
            assertThrows(IOException.class, () -> release(version));
            assertThrows(IOException.class, () -> release("v2.0.0").newerThan(version));
        }
    }

    @Test public void onlyAcceptsTheUploadedOfficialApkForThisTag() throws Exception {
        UpdateRelease release = release("v0.3.3");
        assertTrue(release.matchesApk(NAME, "uploaded"));
        assertFalse(release.matchesApk(NAME, "starter"));
        for (String name : List.of("release-0.3.3.json", "SHA256SUMS", "ZzzResolution-0.3.3-test.apk",
                "ZzzResolution-0.3.2.apk", "ZzzResolution-debug.apk", "app-release.apk"))
            assertFalse(release.matchesApk(name, "uploaded"));
        assertThrows(IOException.class, () -> release.apk(URL + ".test", 3, DIGEST));
        assertThrows(IOException.class, () -> release.apk(URL.replace("v0.3.3", "v0.3.2"), 3, DIGEST));
        assertThrows(IOException.class, () -> release.apk(URL, 0, DIGEST));
        assertThrows(IOException.class, () -> release.apk(URL, 3, null));
        assertThrows(IOException.class, () -> release.apk(URL, 3, "sha256:abc"));
    }

    private static ByteArrayInputStream input(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test public void verifiesLengthAndSha256BeforeAcceptingDownload() throws Exception {
        UpdateRelease.Apk apk = release("v0.3.3").apk(URL, 3, DIGEST);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Integer> progress = new ArrayList<>();
        apk.copyVerified(input("abc"), out, progress::add);
        assertEquals("abc", out.toString("UTF-8"));
        assertEquals(List.of(100), progress);
        for (String download : List.of("ab", "abcd", "abd"))
            assertThrows(IOException.class, () -> apk.copyVerified(input(download), out, progress::add));
    }

    @Test public void cancellationStopsTransfer() throws Exception {
        UpdateRelease.Apk apk = release("v0.3.3").apk(URL, 3, DIGEST);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedIOException.class, () -> apk.copyVerified(input("abc"), out, n -> fail()));
            assertEquals(0, out.size());
        } finally {
            Thread.interrupted();
        }
    }
}
