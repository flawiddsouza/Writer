package com.flawiddsouza.writer;

import android.app.Application;

import com.flawiddsouza.writer.sync.SyncManager;

public class Writer extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        SyncManager.init(this);
    }
}
