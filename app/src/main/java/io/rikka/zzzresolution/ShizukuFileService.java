package io.rikka.zzzresolution;

public final class ShizukuFileService extends IFileWorker.Stub {
    @Override public synchronized String execute(int user, String pkg, String action, int percent) {
        return PixelWorker.execute(user, pkg, action, percent);
    }

    @Override public synchronized void destroy() {
        System.exit(0);
    }
}
