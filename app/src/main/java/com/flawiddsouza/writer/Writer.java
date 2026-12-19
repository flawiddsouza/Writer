package com.flawiddsouza.writer;

import android.app.Application;
import android.content.SharedPreferences;

import androidx.preference.PreferenceManager;

import com.flawiddsouza.writer.attachments.Attachments;
import com.flawiddsouza.writer.sync.SyncManager;

public class Writer extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        migratePrivacyFade();
        // before sync, which hands the upload queue its session
        Attachments.INSTANCE.init(this);
        SyncManager.init(this);
    }

    // 1.1.0's privacy mode had one fade slider, saved as Privacy_Meter_Value (0 to 255, how much
    // to fade). It is now the opacity effect, with the same range and meaning.
    private void migratePrivacyFade() {
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(this);
        if(!preferences.contains("Privacy_Meter_Value")) {
            return;
        }
        SharedPreferences.Editor editor = preferences.edit();
        if(!preferences.contains("Privacy_Mode_Opacity_Enabled")) {
            int fade = preferences.getInt("Privacy_Meter_Value", 0);
            editor.putBoolean("Privacy_Mode_Opacity_Enabled", fade > 0);
            editor.putInt("Privacy_Mode_Opacity_Value", fade);
        }
        editor.remove("Privacy_Meter_Value");
        editor.remove("Privacy_Mode_Color");
        editor.apply();
    }
}
