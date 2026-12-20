package io.rikka.zzzresolution;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuProvider;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

final class ShizukuGateway {
    private static final String TAG = "ShizukuGateway";

    static JSONObject execute(Context context, int user, String pkg, String action, int percent)
            throws Exception {
        int version = (int) context.getPackageManager().getPackageInfo(context.getPackageName(), 0)
                .getLongVersionCode();
        try (Binding first = new Binding(context, version); Binding retry = new Binding(context, version)) {
            IFileWorker worker = connect(first.bind(), () -> requestManager(context), retry::bind, 2000, 1200, 4500);
            // The transaction may have succeeded even if its response is lost.
            // Recovery only retries binding, never a game operation.
            return new JSONObject(worker.execute(user, pkg, action, percent));
        } catch (RemoteException | ExecutionException e) {
            throw new IOException("Shizuku 服务已断开，请重新读取确认状态", e);
        }
    }

    static <T> T connect(CompletableFuture<T> first, Supplier<CompletableFuture<Void>> wake,
                         Supplier<CompletableFuture<T>> rebind, int initialMs, int wakeMs, int retryMs)
            throws InterruptedException, ExecutionException, TimeoutException {
        try {
            return first.get(initialMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException slow) {
            // The server may be alive while the ROM blocks the manager's provider.
            // Let a slow first connection complete while the manager is starting.
            try {
                CompletableFuture.anyOf(first, wake.get()).get(wakeMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ignored) {
                // Older managers may not respond to the broadcast.
            }
            if (first.isDone()) return first.get();
            // A slow first service can still arrive after the retry has started.
            return first.applyToEither(rebind.get(), worker -> worker).get(retryMs, TimeUnit.MILLISECONDS);
        }
    }

    private static CompletableFuture<Void> requestManager(Context context) {
        CompletableFuture<Void> ready = new CompletableFuture<>();
        if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Shizuku 已断开或授权已取消，请重新读取");
        // Shizuku's package-scoped REQUEST_BINDER broadcast can start its manager
        // without opening an Activity. Treat the reply only as a readiness signal.
        // All privileged calls still go through the SDK's authorized UserService.
        Bundle data = new Bundle();
        data.putBinder("binder", new Binder() {
            @Override protected boolean onTransact(int code, Parcel in, Parcel out, int flags)
                    throws RemoteException {
                if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, in, out, flags);
                ready.complete(null);
                return true;
            }
        });
        try {
            context.sendBroadcast(new Intent("rikka.shizuku.intent.action.REQUEST_BINDER")
                    .setPackage(ShizukuProvider.MANAGER_APPLICATION_ID).putExtra("data", data));
        } catch (SecurityException blocked) {
            Log.w(TAG, "Manager unavailable", blocked);
            ready.complete(null);
        }
        return ready;
    }

    private static final class Binding implements ServiceConnection, AutoCloseable {
        private final CompletableFuture<IFileWorker> connected = new CompletableFuture<>();
        private final Shizuku.UserServiceArgs args;
        private boolean requested;

        Binding(Context context, int version) {
            args = new Shizuku.UserServiceArgs(new ComponentName(context, ShizukuFileService.class))
                    .daemon(false).processNameSuffix("scale_worker").tag("zzz-" + UUID.randomUUID())
                    .version(version);
        }

        CompletableFuture<IFileWorker> bind() {
            requested = true;
            Shizuku.bindUserService(args, this);
            return connected;
        }

        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (binder != null && binder.pingBinder()) connected.complete(IFileWorker.Stub.asInterface(binder));
            else onServiceDisconnected(name);
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            connected.completeExceptionally(new IOException("Shizuku 已断开，请重新读取状态"));
        }

        @Override public void close() {
            if (!requested) return;
            try { Shizuku.unbindUserService(args, this, true); }
            catch (RuntimeException e) { Log.w(TAG, "unbindUserService", e); }
        }
    }
}
