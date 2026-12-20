# Invoked by class name through /system/bin/app_process under Root.
-keep class io.rikka.zzzresolution.PixelWorker {
    public static void main(java.lang.String[]);
}

# Instantiated by Shizuku UserService via reflection and AIDL.
-keep class io.rikka.zzzresolution.ShizukuFileService {
    public <init>();
    public *;
}
-keep class io.rikka.zzzresolution.IFileWorker { *; }
-keep class io.rikka.zzzresolution.IFileWorker$* { *; }

# Keep Shizuku API & Provider classes.
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }

# Detached per-game task owner, started with the installed APK on its class path.
-keep class io.rikka.zzzresolution.TaskWatcher {
    public static void main(java.lang.String[]);
}
