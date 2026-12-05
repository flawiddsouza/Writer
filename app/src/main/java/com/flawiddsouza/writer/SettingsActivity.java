package com.flawiddsouza.writer;

import android.content.Intent;
import android.os.Bundle;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.NavUtils;
import android.view.MenuItem;
import android.view.View;
import android.widget.TextView;

import com.flawiddsouza.writer.sync.SyncManager;

public class SettingsActivity extends AppCompatActivity implements SyncManager.Listener {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }

        // Set up click listeners for settings sections
        findViewById(R.id.settings_sync).setOnClickListener(v ->
                startActivity(new Intent(SettingsActivity.this, SettingsSyncActivity.class)));

        findViewById(R.id.settings_backup_restore).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(SettingsActivity.this, SettingsBackupRestoreActivity.class));
            }
        });

        findViewById(R.id.settings_privacy_mode).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(SettingsActivity.this, SettingsPrivacyModeActivity.class));
            }
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        SyncManager.addListener(this);
        onSyncStatusChanged();
    }

    @Override
    protected void onStop() {
        super.onStop();
        SyncManager.removeListener(this);
    }

    // who is signed in, so the row says whether sync is on without opening it
    @Override
    public void onSyncStatusChanged() {
        TextView status = findViewById(R.id.settings_sync_status);
        if (!SyncManager.getSignedIn()) {
            status.setText(R.string.sync_not_signed_in);
        } else if (SyncManager.getLastFailedAt() > SyncManager.getLastSyncedAt()) {
            status.setText(SyncManager.getEmail() + ". Last sync failed.");
        } else {
            status.setText(SyncManager.getEmail());
        }
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            NavUtils.navigateUpFromSameTask(this);
            return true;
        }
        return super.onOptionsItemSelected(item);
    }
}
