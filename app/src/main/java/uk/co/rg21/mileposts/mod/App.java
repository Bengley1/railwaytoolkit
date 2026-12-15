package uk.co.rg21.mileposts.mod;

import android.app.Application;

/**
 * Runs first in every process the app has - the map's and the recorder's - and starts the
 * rolling log there, so nothing either does goes unrecorded.
 */
public class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        String name = Application.getProcessName();
        String proc = name != null && name.endsWith(":recorder") ? "recorder" : "app";
        LogKeeper.start(this, proc);
    }
}
