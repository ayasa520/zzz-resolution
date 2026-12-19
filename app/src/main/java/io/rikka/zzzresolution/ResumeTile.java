package io.rikka.zzzresolution;

import android.content.Intent;
import android.service.quicksettings.TileService;
import androidx.core.service.quicksettings.PendingIntentActivityWrapper;
import androidx.core.service.quicksettings.TileServiceCompat;

/** An explicit manual signal for devices where neither log source reports scene entry. */
public final class ResumeTile extends TileService {
    static final String TARGET = "io.rikka.zzzresolution.ResumeFromTile";

    @Override public void onClick() {
        if (isLocked()) unlockAndRun(this::resume);
        else resume();
    }

    private void resume() {
        // Opening the assistant first backgrounds the game before its display size changes.
        Intent intent = new Intent().setClassName(this, TARGET)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        TileServiceCompat.startActivityAndCollapse(this,
                new PendingIntentActivityWrapper(this, 0, intent, 0, false));
    }
}
