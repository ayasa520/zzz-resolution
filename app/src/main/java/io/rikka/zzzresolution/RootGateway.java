package io.rikka.zzzresolution;

import android.content.Context;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.json.JSONObject;

final class RootGateway {
    private static final String ROOT_STARTED = "ZZZ_ROOT_OK";

    static JSONObject execute(Context context, int user, String pkg, String action, int percent, boolean taa)
            throws Exception {
        String safePkg = PixelWorker.validatePackage(pkg);
        String apk = context.getApplicationInfo().sourceDir.replace("'", "'\\''");
        String command = "echo " + ROOT_STARTED + "; export CLASSPATH='" + apk + "'; set --; "
                + "if [ ! -d /data/user/" + user + "/" + safePkg + " ] && [ -x /system/bin/nsenter ]; "
                + "then set -- /system/bin/nsenter -t 1 -m --; fi; "
                + "exec \"$@\" /system/bin/app_process /system/bin "
                + PixelWorker.class.getName() + " " + user + " " + safePkg + " " + action + " " + percent
                + (taa ? " taa" : " off");
        Process proc = startSu(context, command);
        StringBuilder output = new StringBuilder();
        try (BufferedReader lines = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = lines.readLine()) != null) output.append(line).append('\n');
        }
        int code = proc.waitFor();
        boolean rootStarted = false;
        StringBuilder detail = new StringBuilder();
        for (String line : output.toString().split("\\R")) {
            if (line.equals(ROOT_STARTED)) {
                rootStarted = true;
                continue;
            }
            if (code == 0 && line.startsWith(PixelWorker.PREFIX)) {
                return new JSONObject(line.substring(PixelWorker.PREFIX.length()));
            }
            if (!line.isEmpty()) {
                if (detail.length() > 0) detail.append('\n');
                detail.append(line);
            }
        }
        String info = detail.toString().trim();
        if (!rootStarted) {
            if (info.isEmpty() || isRootDeniedText(info)) {
                throw new IOException(context.getString(R.string.err_root_denied));
            }
            throw new IOException(context.getString(R.string.err_root_exec_failed, info));
        }
        if (!info.isEmpty()) throw new IOException(context.getString(R.string.err_root_exec_failed, info));
        throw new IOException(context.getString(R.string.err_root_no_output));
    }

    private static Process startSu(Context context, String command) throws IOException {
        IOException firstError = null;
        IOException lastError = null;
        for (String binary : new String[]{"su", "/system/bin/su", "/sbin/su"}) {
            try {
                return new ProcessBuilder(binary, "-c", command).redirectErrorStream(true).start();
            } catch (IOException e) {
                if (firstError == null) firstError = e;
                lastError = e;
            }
        }
        if (isSuUnavailable(firstError) || isSuUnavailable(lastError)) {
            throw new IOException(context.getString(R.string.err_root_denied), firstError);
        }
        throw firstError;
    }

    private static boolean isSuUnavailable(Throwable error) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            String msg = cur.getMessage();
            if (msg != null && (msg.contains("Permission denied")
                    || msg.contains("No such file or directory")
                    || msg.contains("error=13")
                    || msg.contains("error=2"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRootDeniedText(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("permission denied")
                || lower.contains("not allowed")
                || lower.contains("denied");
    }
}
