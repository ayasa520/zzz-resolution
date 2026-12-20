package io.rikka.zzzresolution;

import android.app.Application;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.text.format.Formatter;
import android.util.Log;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.MutableLiveData;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

public final class AppUpdate extends AndroidViewModel {
    enum Step { CHECKING, CURRENT, AVAILABLE, DOWNLOADING, READY, ERROR }
    record State(Step step, String message, int progress) {}

    final MutableLiveData<State> state = new MutableLiveData<>();
    final File apk;
    private Thread worker;
    private UpdateRelease.Apk asset;
    private volatile boolean cancelled;

    public AppUpdate(Application app) {
        super(app);
        apk = new File(app.getCacheDir(), "updates/assistant.apk");
        check();
    }

    void check() {
        state.setValue(new State(Step.CHECKING, "正在检查 GitHub 正式版…", 0));
        worker = new Thread(() -> {
            try {
                fetchRelease();
            } catch (Exception e) {
                failed("检查更新失败", e);
            }
        }, "CheckAppUpdate");
        worker.start();
    }

    private void failed(String action, Exception e) {
        if (cancelled) return;
        Log.w("AppUpdate", action, e);
        String reason = e instanceof UnknownHostException || e instanceof SocketTimeoutException
                ? "无法连接 GitHub，请检查网络后重试" : e.getMessage();
        state.postValue(new State(Step.ERROR, reason == null ? action : action + "\n" + reason, 0));
    }

    private static HttpURLConnection connect(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setUseCaches(false);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(20000);
        connection.setRequestProperty("User-Agent", "ZzzResolution-Android");
        return connection;
    }

    private static InputStream response(HttpURLConnection connection) throws IOException {
        int code = connection.getResponseCode();
        if (code == 403 || code == 429) throw new IOException("GitHub 暂时限制访问，请稍后重试");
        if (code != 200) throw new IOException("GitHub 请求失败（HTTP " + code + "）");
        return connection.getInputStream();
    }

    private void fetchRelease() throws Exception {
        Application app = getApplication();
        String installed = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
        HttpURLConnection connection = connect(UpdateRelease.LATEST);
        JSONObject release;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(response(connection), StandardCharsets.UTF_8))) {
            StringBuilder json = new StringBuilder();
            for (String line; (line = reader.readLine()) != null;) {
                if (cancelled) return;
                if (json.length() + line.length() > 2_000_000) throw new IOException("发布信息过大");
                json.append(line);
            }
            release = new JSONObject(json.toString());
        } finally {
            connection.disconnect();
        }

        UpdateRelease latest = new UpdateRelease(release.getString("tag_name"),
                release.getBoolean("draft"), release.getBoolean("prerelease"));
        if (!latest.newerThan(installed)) {
            state.postValue(new State(Step.CURRENT, "当前版本 " + installed + "\nGitHub 最新正式版 " + latest.version, 0));
            return;
        }

        JSONArray assets = release.getJSONArray("assets");
        JSONObject apkFile = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject file = assets.getJSONObject(i);
            if (latest.matchesApk(file.getString("name"), file.getString("state"))) {
                apkFile = file;
                break;
            }
        }
        if (apkFile == null) throw new IOException("发布页暂未提供正式版 APK");
        asset = latest.apk(apkFile.optString("browser_download_url"), apkFile.optLong("size"), apkFile.optString("digest"));
        String notes = release.isNull("body") ? "" : release.getString("body").trim()
                .replaceAll("(?m)^#+ +", "").replace("**", "").replace("`", "");
        String summary = installed + "  →  " + latest.version + "    ·    " + Formatter.formatFileSize(app, asset.size());
        state.postValue(new State(Step.AVAILABLE, notes.isEmpty() ? summary : summary + "\n\n" + notes, 0));
    }

    void download() {
        state.setValue(new State(Step.DOWNLOADING, "正在下载 " + asset.version(), 0));
        worker = new Thread(() -> {
            try {
                downloadApk();
            } catch (Exception e) {
                failed("更新包下载或校验失败", e);
            }
        }, "DownloadAppUpdate");
        worker.start();
    }

    private void downloadApk() throws Exception {
        File temp = File.createTempFile("update-", ".apk", getApplication().getCacheDir());
        try {
            HttpURLConnection connection = connect(asset.url());
            try (InputStream in = response(connection); OutputStream out = Files.newOutputStream(temp.toPath())) {
                asset.copyVerified(in, out, percent -> state.postValue(new State(Step.DOWNLOADING,
                        "正在下载 " + asset.version() + "  ·  " + percent + "%", percent)));
            } finally {
                connection.disconnect();
            }
            if (cancelled) return;
            verifyApk(temp);
            if (cancelled) return;
            Files.createDirectories(apk.getParentFile().toPath());
            Files.move(temp.toPath(), apk.toPath(), StandardCopyOption.REPLACE_EXISTING);
            state.postValue(new State(Step.READY, "版本 " + asset.version() + " 已下载并通过校验。", 100));
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    private void verifyApk(File file) throws Exception {
        PackageManager pm = getApplication().getPackageManager();
        PackageInfo current = pm.getPackageInfo(getApplication().getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        PackageInfo update = pm.getPackageArchiveInfo(file.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
        if (update == null || !current.packageName.equals(update.packageName)
                || !asset.version().equals(update.versionName) || update.getLongVersionCode() <= current.getLongVersionCode())
            throw new IOException("APK 包名或版本不匹配，无法更新");
        Signature[] signers = current.signingInfo == null ? null : current.signingInfo.getApkContentsSigners();
        if (signers == null || signers.length == 0 || update.signingInfo == null
                || !Arrays.equals(signers, update.signingInfo.getApkContentsSigners()))
            throw new IOException("APK 签名与当前助手不一致，无法覆盖安装");
    }

    @Override protected void onCleared() {
        cancelled = true;
        worker.interrupt();
    }
}
