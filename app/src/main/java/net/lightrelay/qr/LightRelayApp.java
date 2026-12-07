package net.lightrelay.qr;

import android.app.Application;
import com.google.android.material.color.DynamicColors;

public final class LightRelayApp extends Application {
    private Inbox inbox;

    Inbox inbox() {
        if (inbox == null) inbox = new Inbox(getFilesDir());
        return inbox;
    }

    @Override public void onCreate() {
        super.onCreate();
        DynamicColors.applyToActivitiesIfAvailable(this);
    }
}
