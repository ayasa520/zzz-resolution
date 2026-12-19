package io.rikka.zzzresolution;

public final class ShizukuFileService extends IFileWorker.Stub {
    @Override public synchronized String execute(int user, String pkg, String action, int percent, boolean taa) {
        return PixelWorker.execute(user, pkg, action, percent, taa);
    }

    @Override public synchronized void destroy() {
        System.exit(0);
    }
}
