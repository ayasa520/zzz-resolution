package io.rikka.zzzresolution;

interface IFileWorker {
    void destroy() = 16777114;
    String execute(int user, String pkg, String action, int percent, boolean taa) = 1;
}
