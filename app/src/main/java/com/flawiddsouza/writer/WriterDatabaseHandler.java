package com.flawiddsouza.writer;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteDoneException;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import com.flawiddsouza.writer.sync.NoteStore;

import java.text.SimpleDateFormat;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

// The notes and categories on this device. Since version 3 every row also carries what Quick
// Note sync needs (see sync/NoteStore.kt): a sync_id shared with the server, the version the
// server last gave the row, a dirty flag for changes not pushed yet, and rev, which counts local
// writes. Times are UTC ISO strings, as in Quick Note. A note's category_id is the sync_id of
// its category, NULL for Main.
public class WriterDatabaseHandler extends SQLiteOpenHelper {

    private static final String TAG = "WriterDatabaseHandler";

    private static WriterDatabaseHandler sInstance;

    // Database Info
    private static final String DATABASE_NAME = "Writer";
    private static final int DATABASE_VERSION = 3;

    private static final String CREATE_ENTRIES = "CREATE TABLE entries ( _id INTEGER PRIMARY KEY, title TEXT NOT NULL, body TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, category_id TEXT, sync_id TEXT NOT NULL UNIQUE, version INTEGER NOT NULL DEFAULT 0, dirty INTEGER NOT NULL DEFAULT 1, rev INTEGER NOT NULL DEFAULT 1 );";
    private static final String CREATE_CATEGORIES = "CREATE TABLE categories ( _id INTEGER PRIMARY KEY, name TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, sync_id TEXT NOT NULL UNIQUE, version INTEGER NOT NULL DEFAULT 0, dirty INTEGER NOT NULL DEFAULT 1, rev INTEGER NOT NULL DEFAULT 1 );";
    // a row deleted here that the server still has, until the deletion is pushed
    private static final String CREATE_DELETED = "CREATE TABLE sync_deleted ( kind TEXT NOT NULL, sync_id TEXT NOT NULL, version INTEGER NOT NULL, rev INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(kind, sync_id) );";
    // the row as the server last had it, kept while a local change waits, for a three-way merge
    private static final String CREATE_BASES = "CREATE TABLE sync_bases ( kind TEXT NOT NULL, sync_id TEXT NOT NULL, title TEXT, content TEXT, category_id TEXT, name TEXT, PRIMARY KEY(kind, sync_id) );";
    // the pull position (seq) and the account the rows belong to
    private static final String CREATE_STATE = "CREATE TABLE sync_state ( key TEXT PRIMARY KEY, value TEXT );";

    public static synchronized WriterDatabaseHandler getInstance(Context context) {
        // Use the application context, which will ensure that you
        // don't accidentally leak an Activity's context.
        // See this article for more information: http://bit.ly/6LRzfx
        if (sInstance == null) {
            sInstance = new WriterDatabaseHandler(context.getApplicationContext());
        }
        return sInstance;
    }

    public WriterDatabaseHandler(Context context) {
        super(context, DATABASE_NAME, null, DATABASE_VERSION);
    }

    // Called when the database connection is being configured.
    // Configure database settings for things like foreign key support, write-ahead logging, etc.
    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.setLocale(Locale.getDefault());
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.beginTransaction();
        try {
            createTables(db);
            db.setTransactionSuccessful();
        }
        finally {
            db.endTransaction();
        }
    }

    private static void createTables(SQLiteDatabase db) {
        db.execSQL(CREATE_ENTRIES);
        db.execSQL(CREATE_CATEGORIES);
        db.execSQL(CREATE_DELETED);
        db.execSQL(CREATE_BASES);
        db.execSQL(CREATE_STATE);
    }

    // onUpgrade runs inside a transaction of its own
    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if(oldVersion < 2) {
            db.execSQL("CREATE TABLE categories ( _id INTEGER PRIMARY KEY, name TEXT NOT NULL, created_at TIMESTAMP DEFAULT (datetime(CURRENT_TIMESTAMP, 'localtime')), updated_at TIMESTAMP DEFAULT (datetime(CURRENT_TIMESTAMP, 'localtime')) );");
            db.execSQL("ALTER TABLE entries ADD COLUMN category_id INTEGER;");
        }
        if(oldVersion < 3) {
            upgradeToSync(db);
        }
    }

    // Rebuilds both tables in the version 3 shape: every row gets a sync_id and is dirty, so it
    // is pushed once an account is signed in, local times become UTC ISO strings, and a note's
    // category_id becomes its category's sync_id. _id values are kept.
    private static void upgradeToSync(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE entries RENAME TO entries_v2");
        db.execSQL("ALTER TABLE categories RENAME TO categories_v2");
        createTables(db);

        Map<Long, String> categorySyncIds = new HashMap<>();
        try (Cursor cursor = db.rawQuery("SELECT _id, name, created_at, updated_at FROM categories_v2", null)) {
            while (cursor.moveToNext()) {
                String syncId = NoteStore.newId();
                categorySyncIds.put(cursor.getLong(0), syncId);
                ContentValues values = new ContentValues();
                values.put("_id", cursor.getLong(0));
                values.put("name", cursor.getString(1));
                values.put("created_at", localTimeToIso(cursor.getString(2)));
                values.put("updated_at", localTimeToIso(cursor.getString(3)));
                values.put("sync_id", syncId);
                db.insertOrThrow("categories", null, values);
            }
        }

        try (Cursor cursor = db.rawQuery("SELECT _id, title, body, created_at, updated_at, category_id FROM entries_v2", null)) {
            while (cursor.moveToNext()) {
                ContentValues values = new ContentValues();
                values.put("_id", cursor.getLong(0));
                values.put("title", cursor.getString(1));
                values.put("body", cursor.getString(2));
                values.put("created_at", localTimeToIso(cursor.getString(3)));
                values.put("updated_at", localTimeToIso(cursor.getString(4)));
                // a note whose category no longer exists stays hidden, as it was
                values.put("category_id", cursor.isNull(5) ? null : categorySyncIds.getOrDefault(cursor.getLong(5), NoteStore.newId()));
                values.put("sync_id", NoteStore.newId());
                db.insertOrThrow("entries", null, values);
            }
        }

        db.execSQL("DROP TABLE entries_v2");
        db.execSQL("DROP TABLE categories_v2");
    }

    // "2024-02-20 18:30:00" in this device's time zone, as versions before 3 stored times
    private static String localTimeToIso(String localTime) {
        try {
            SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            return NoteStore.isoTime(format.parse(localTime));
        } catch (Exception e) {
            return NoteStore.now();
        }
    }

    //-----------------------Entries--------------------------

    // Insert a entry into the database
    // Returns whether the note is saved, or empty and so not kept
    public boolean addEntry(Entry entry) {
        if(!entry.title.isEmpty() || !entry.body.isEmpty()) {
            try {
                NoteStore.get(this).addNote(entry.title, entry.body, categorySyncId(entry.categoryId));
            } catch (Exception e) {
                Log.e(TAG, "Error while trying to add entry to database", e);
                return false;
            }
        }
        return true;
    }

    // get entry for given id from database
    public Entry getEntry(long id) {
        Entry thisEntry = new Entry();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor cursor = db.rawQuery("SELECT * FROM entries WHERE _id=?", new String[]{Long.toString(id)})) {
            if(cursor.getCount() == 1) {
                cursor.moveToFirst(); // select first row
                thisEntry.title = cursor.getString(cursor.getColumnIndexOrThrow("title"));
                thisEntry.body = cursor.getString(cursor.getColumnIndexOrThrow("body"));
                thisEntry.categorySyncId = cursor.getString(cursor.getColumnIndexOrThrow("category_id"));
                thisEntry.createdAt = NoteStore.parseIsoTime(cursor.getString(cursor.getColumnIndexOrThrow("created_at")));
                thisEntry.updatedAt = NoteStore.parseIsoTime(cursor.getString(cursor.getColumnIndexOrThrow("updated_at")));
            }
        } catch (Exception e) {
            Log.e(TAG, "Error while reading entry", e);
        }
        return thisEntry;
    }

    // A note's text alone, for its row in the note list, which reads it only for the rows it shows.
    // Empty when the note is gone, such as deleted by sync since the list was read.
    public String getEntryBody(long id) {
        try {
            return DatabaseUtils.stringForQuery(getReadableDatabase(), "SELECT body FROM entries WHERE _id=?", new String[]{Long.toString(id)});
        } catch (SQLiteDoneException e) {
            return "";
        }
    }

    // Saves what the editor holds. `opened` is the note as the editor loaded it, so a change that
    // came in from another device meanwhile is merged rather than overwritten. Returns whether it is saved.
    public boolean saveEditedEntry(long id, Entry opened, String title, String body) {
        try {
            NoteStore.get(this).saveEditedNote(id, opened.title, opened.body, opened.categorySyncId, title, body);
        } catch (Exception e) {
            Log.e(TAG, "Error while trying to save entry", e);
            return false;
        }
        return true;
    }

    // Delete entry from the database
    public void deleteEntry(long id) {
        try {
            NoteStore.get(this).deleteNote(id);
        } catch (Exception e) {
            Log.d(TAG, "Error while trying to delete entry from database", e);
        }
    }

    //-----------------------Categories--------------------------

    public String getCategoryName(long id) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor cursor = db.rawQuery("SELECT name FROM categories WHERE _id=?", new String[]{Long.toString(id)})) {
            if(cursor.moveToFirst()) {
                return cursor.getString(0);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error while reading category", e);
        }
        return null;
    }

    // the sync_id notes use to point at a category; null for Main (-1) or a category that is gone
    public String categorySyncId(long id) {
        if(id == -1) {
            return null;
        }
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT sync_id FROM categories WHERE _id=?", new String[]{Long.toString(id)})) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    public void addCategory(Category category) {
        if(!category.name.isEmpty()) {
            try {
                NoteStore.get(this).addCategory(category.name);
            } catch (Exception e) {
                Log.d(TAG, "Error while trying to add category to database", e);
            }
        }
    }

    public void updateCategory(long id, Category category) {
        if(!category.name.isEmpty()) {
            try {
                NoteStore.get(this).renameCategory(id, category.name);
            } catch (Exception e) {
                Log.d(TAG, "Error while trying to update category from database", e);
            }
        }
    }

    // removes the category and every note in it
    public void deleteCategory(long id) {
        try {
            NoteStore.get(this).deleteCategory(id);
        } catch (Exception e) {
            Log.d(TAG, "Error while trying to delete category from database", e);
        }
    }
}
