package com.flawiddsouza.writer;

import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.MergeCursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.view.ContextMenu;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Toast;

import com.flawiddsouza.writer.attachments.AttachmentFormat;
import com.flawiddsouza.writer.sync.SyncManager;

import java.text.SimpleDateFormat;

public class MainActivity extends AppCompatActivity implements SyncManager.Listener {

    WriterDatabaseHandler handler;
    EntryCursorAdapter entryCursorAdapter;

    private boolean searchClicked = false;
    private EditText searchEditText;

    private CategoryCursorAdapter categoryCursorAdapter;

    private long activeCategory = -1;

    private static final String STATE_ACTIVE_CATEGORY = "activeCategory";
    // the search box's text, there only while the search is open
    private static final String STATE_SEARCH = "search";
    // on the intent of a list that Writer started itself (handsOnToOwnList)
    private static final String EXTRA_OWN_LIST = "ownList";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState == null && isTaskRoot()) {
            // A list that starts new at the bottom of its task has no note open over it, so a
            // draft still there belongs to an editor Android dropped, such as when Writer was
            // swiped away. A list started over an open note, as an installer's Open button does,
            // is not at the bottom, and that note's draft stays. So it does when Writer has a
            // second window, whose list says nothing about the note open in the first.
            if (getSystemService(ActivityManager.class).getAppTasks().size() == 1) {
                NoteDrafts.of(this).deleteAll();
            }
        }
        if (handsOnToOwnList(savedInstanceState)) {
            return;
        }
        setContentView(R.layout.activity_main);

        handler = WriterDatabaseHandler.getInstance(this); // init handler

        Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);

        // Android may end this screen while a note is open over it, and makes it again on Back:
        // the category and the search come back from what onSaveInstanceState kept, before the
        // first query, so the list is the same one and the ListView finds its place in it again.
        String search = null;
        if (savedInstanceState != null) {
            activeCategory = savedInstanceState.getLong(STATE_ACTIVE_CATEGORY, -1);
            if (activeCategory != -1 && handler.categorySyncId(activeCategory) == null) {
                // deleted meanwhile, such as by sync
                activeCategory = -1;
            }
            search = savedInstanceState.getString(STATE_SEARCH);
        }

        ListView mainListView = findViewById(R.id.mainListView);
        entryCursorAdapter = new EntryCursorAdapter(this, search == null ? createEntriesCursor() : createEntriesCursorFiltered(search));
        mainListView.setAdapter(entryCursorAdapter);
        if (search != null) {
            showSearch(search);
        }

        // Back leaves Writer with the list as it is, its category and search kept. Android does so
        // by itself only for a screen the launcher started, and closes this one (handsOnToOwnList).
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (isTaskRoot()) {
                    moveTaskToBack(true);
                } else {
                    finish();
                }
            }
        });

        mainListView.setTextFilterEnabled(true);

        entryCursorAdapter.setFilterQueryProvider(searchQuery -> createEntriesCursorFiltered(searchQuery));

        mainListView.setOnItemClickListener((parent, view, position, id) -> editNote(id));
        registerForContextMenu(mainListView); // Register the ListView for Context menu

        // Categories Drawer
        ListView drawerListView = findViewById(R.id.navList);
        drawerListView.setOnItemClickListener((parent, view, position, id) -> changeCategory(id));
        registerForContextMenu(drawerListView);
        categoryCursorAdapter = new CategoryCursorAdapter(this, createCategoriesCursor());
        drawerListView.setAdapter(categoryCursorAdapter);

        DrawerLayout mDrawerLayout = findViewById(R.id.drawer_layout);
        mDrawerLayout.addDrawerListener(new DrawerLayout.DrawerListener() {

            @Override
            public void onDrawerSlide(View drawerView, float slideOffset) {
                //Called when a drawer's position changes.
            }

            @Override
            public void onDrawerOpened(View drawerView) {
                findViewById(R.id.drawer_holder).bringToFront();
                mDrawerLayout.requestLayout();
            }

            @Override
            public void onDrawerClosed(View drawerView) {
                // Called when a drawer has settled in a completely closed state.
            }

            @Override
            public void onDrawerStateChanged(int newState) {
                // Called when the drawer motion state changes. The new state will be one of STATE_IDLE, STATE_DRAGGING or STATE_SETTLING.
            }
        });
    }

    // Android shows a start-up window whenever it makes again a screen that the launcher or the
    // system started, such as this list on Back once it has ended Writer's process with a note
    // open. A theme can switch that window off only for a screen an app started
    // (android:windowDisablePreview). So a list started from outside starts one of Writer's own
    // and ends before it shows anything: the list that stays is always one Writer started, and
    // Back from a note keeps the note on screen until the list is drawn. Returns whether it did.
    private boolean handsOnToOwnList(Bundle savedInstanceState) {
        Uri referrer = getReferrer();
        boolean own = getIntent().getBooleanExtra(EXTRA_OWN_LIST, false) || (referrer != null && getPackageName().equals(referrer.getHost()));
        if (own || savedInstanceState != null) {
            return false;
        }
        // the same action and category, so the launcher's icon keeps finding this task
        startActivity(new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).putExtra(EXTRA_OWN_LIST, true));
        finish();
        overridePendingTransition(0, 0);
        return true;
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        // Inflate the menu; this adds items to the action bar if it is present.
        getMenuInflater().inflate(R.menu.menu_main, menu);

        MenuItem search = menu.findItem(R.id.action_search);
        MenuItem cancelSearch = menu.findItem(R.id.action_cancel_search);

        if (searchClicked) {
            search.setVisible(false);
            cancelSearch.setVisible(true);
        } else {
            cancelSearch.setVisible(false);
            search.setVisible(true);
        }

        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();

        if (id == R.id.action_settings) {
            Intent intent = new Intent(this, SettingsActivity.class);
            startActivity(intent);
            return true;
        }

        if(id == R.id.action_search) {
            EditText editText = showSearch("");

            editText.requestFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            imm.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT);

            return true;
        }

        if(id == R.id.action_cancel_search) {
            searchClicked = false;
            invalidateOptionsMenu();

            // close soft keyboard
            View view = this.getCurrentFocus();
            if (view != null) {
                InputMethodManager imm = (InputMethodManager)getSystemService(Context.INPUT_METHOD_SERVICE);
                imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
            }

            entryCursorAdapter.swapCursor(createEntriesCursor()); // reset adapter to unfiltered query

            getSupportActionBar().setDisplayShowCustomEnabled(false);
            getSupportActionBar().setDisplayShowTitleEnabled(true);
        }

        return super.onOptionsItemSelected(item);
    }

    // Puts the search box in the action bar, holding `text`. The list is not filtered here: typing
    // does that, and a caller that passes text has filtered the list by it already.
    private EditText showSearch(String text) {
        searchClicked = true;
        invalidateOptionsMenu();

        getSupportActionBar().setDisplayShowTitleEnabled(false);

        EditText editText = new EditText(MainActivity.this);
        searchEditText = editText;
        // The limit Android itself sets for a field of one line, which this box is not. A longer text,
        // such as a note pasted here, is one SQLite refuses to search for from 50,000 bytes on, and
        // too large for the saved state (onSaveInstanceState).
        editText.setFilters(new InputFilter[]{new InputFilter.LengthFilter(5000)});
        editText.setText(text);
        editText.setSelection(text.length());

        editText.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence charSequence, int i, int i1, int i2) {

            }

            @Override
            public void onTextChanged(CharSequence charSequence, int i, int i1, int i2) {
//                    Toast.makeText(MainActivity.this, editText.getText().toString(), Toast.LENGTH_LONG).show();
                entryCursorAdapter.getFilter().filter(editText.getText().toString());
            }

            @Override
            public void afterTextChanged(Editable editable) {

            }
        });

        editText.setTextColor(Color.WHITE);
        editText.setBackgroundColor(Color.TRANSPARENT);

        getSupportActionBar().setCustomView(editText);
        getSupportActionBar().setDisplayShowCustomEnabled(true);

        editText.getLayoutParams().width = LinearLayout.LayoutParams.MATCH_PARENT;

        return editText;
    }

    // The search box is made in code, so Android keeps nothing of it by itself. The list's place
    // and the open drawer are kept by their own views.
    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putLong(STATE_ACTIVE_CATEGORY, activeCategory);
        if (searchClicked && searchEditText != null) {
            outState.putString(STATE_SEARCH, searchEditText.getText().toString());
        }
    }

    @Override
    public void onResume()
    {
        super.onResume();
        refreshLists();
        showSignedOutReason();
    }

    @Override
    protected void onStart() {
        super.onStart();
        SyncManager.addListener(this);
    }

    @Override
    protected void onStop() {
        super.onStop();
        SyncManager.removeListener(this);
    }

    // a sign-out that happens while this screen is open, such as at startup
    @Override
    public void onSyncStatusChanged() {
        showSignedOutReason();
    }

    // notes or categories changed by sync, from another device
    @Override
    public void onRowsChanged() {
        refreshLists();
    }

    // Reads both lists again, keeping the category and the search in effect. A category deleted
    // elsewhere falls back to Main.
    private void refreshLists() {
        categoryCursorAdapter.swapCursor(createCategoriesCursor());
        if(activeCategory != -1 && handler.categorySyncId(activeCategory) == null) {
            activeCategory = -1;
        }
        if(searchClicked && searchEditText != null) {
            entryCursorAdapter.getFilter().filter(searchEditText.getText().toString());
        } else {
            entryCursorAdapter.swapCursor(createEntriesCursor());
        }
    }

    // Sync stopped on its own, such as after the password was changed on another device. Said
    // once here; the Sync screen keeps saying it until the next sign in.
    private void showSignedOutReason() {
        String reason = SyncManager.signedOutReasonToShow();
        if(reason == null) {
            return;
        }
        SyncManager.signedOutReasonShown();
        new AlertDialog.Builder(this)
                .setTitle("Sync stopped")
                .setMessage(reason)
                .setPositiveButton("Sign in", (dialog, which) -> startActivity(new Intent(this, SettingsSyncActivity.class)))
                .setNegativeButton("Not now", null)
                .show();
    }

    @Override
    public void onCreateContextMenu(ContextMenu menu, View view, ContextMenu.ContextMenuInfo menuInfo)
    {
        super.onCreateContextMenu(menu, view, menuInfo);
        AdapterView.AdapterContextMenuInfo info = (AdapterView.AdapterContextMenuInfo) menuInfo;
        if(view.getId() == R.id.navList) {
            if(info.id != -1) { // only if the long pressed category isn't `Main`
                menu.add(0, view.getId(), 0, "Rename");
                menu.add(0, view.getId(), 0, "Delete");
            }
        } else if(view.getId() == R.id.mainListView) {
            menu.add(1, view.getId(), 0, "Details");
            menu.add(1, view.getId(), 0, "Copy"); // groupId, itemId, order, title
            menu.add(1, view.getId(), 0, "Share");
            menu.add(1, view.getId(), 0, "Delete");
        }
    }

    @Override
    public boolean onContextItemSelected(MenuItem item){
        AdapterView.AdapterContextMenuInfo activeListItem = (AdapterView.AdapterContextMenuInfo) item.getMenuInfo();
        if(item.getGroupId() == 0) {
            if (item.getTitle() == "Rename") {
                renameCategory(activeListItem.id);
            } else if (item.getTitle() == "Delete") {
                String name;
                int notes;
                try (Cursor category = handler.getReadableDatabase().rawQuery(
                        "SELECT name, (SELECT COUNT(*) FROM entries WHERE category_id = categories.sync_id) FROM categories WHERE _id = ?",
                        new String[] { Long.toString(activeListItem.id) })) {
                    if (!category.moveToFirst()) {
                        categoryRemovedBySync();
                        return true;
                    }
                    name = category.getString(0);
                    notes = category.getInt(1);
                }
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Delete \"" + name + "\"?")
                        .setMessage("Its " + notes + (notes == 1 ? " note is" : " notes are") + " deleted with it. Notes in other categories are not affected." + deletedEverywhere(notes == 1 ? "The category and its note are" : "The category and its notes are"))
                        .setPositiveButton("Delete", (dialog, whichButton) -> {
                            handler.deleteCategory(activeListItem.id);
                            categoryCursorAdapter.swapCursor(createCategoriesCursor());
                            if(activeCategory == activeListItem.id) { // if the deleted category is the active category, then
                                activeCategory = -1;
                                entryCursorAdapter.swapCursor(createEntriesCursor());
                            }
                            Toast.makeText(MainActivity.this, "Category Deleted", Toast.LENGTH_SHORT).show();
                        })
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
            }
        } else if(item.getGroupId() == 1) {
            Entry thisEntry = handler.getEntry(activeListItem.id);
            if (thisEntry.title == null) { // deleted by sync while the menu was open
                Toast.makeText(this, "This note was deleted on another device.", Toast.LENGTH_SHORT).show();
                return true;
            }
            if (item.getTitle() == "Details") {
                SimpleDateFormat DATE_FORMAT = new SimpleDateFormat("dd-MMM-yy hh:mm a");
                new AlertDialog.Builder(this)
                        .setMessage("Created on: " + DATE_FORMAT.format(thisEntry.createdAt) + '\n' + "Updated on: " + DATE_FORMAT.format(thisEntry.updatedAt))
                        .show();
            } else if (item.getTitle() == "Copy") {
                ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                ClipData clip;
                if (!thisEntry.title.isEmpty()) {
                    clip = ClipData.newPlainText("A Note", thisEntry.title + '\n' + thisEntry.body);
                } else {
                    clip = ClipData.newPlainText("A Note", thisEntry.body);
                }
                clipboard.setPrimaryClip(clip);
                Toast.makeText(MainActivity.this, "Note Copied", Toast.LENGTH_SHORT).show();
            } else if (item.getTitle() == "Share") {
                Intent sendIntent = new Intent();
                sendIntent.setAction(Intent.ACTION_SEND);
                if (!thisEntry.title.isEmpty()) {
                    sendIntent.putExtra(Intent.EXTRA_SUBJECT, thisEntry.title);
                    sendIntent.putExtra(Intent.EXTRA_TEXT, thisEntry.body);
                } else {
                    sendIntent.putExtra(Intent.EXTRA_TEXT, thisEntry.body);
                }
                sendIntent.setType("text/plain");
                startActivity(Intent.createChooser(sendIntent, "Share Note"));
            } else if (item.getTitle() == "Delete") {
                // named as the list shows it, so a reference line's key never shows
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(thisEntry.title.isEmpty() ? "Delete this note?" : "Delete \"" + AttachmentFormat.INSTANCE.withoutKeys(thisEntry.title) + "\"?")
                        .setMessage(SyncManager.getSignedIn() ? deletedEverywhere("It is").trim() : null)
                        .setPositiveButton("Delete", (dialog, whichButton) -> {
                            handler.deleteEntry(activeListItem.id);
                            entryCursorAdapter.swapCursor(createEntriesCursor());
                            Toast.makeText(MainActivity.this, "Note Deleted", Toast.LENGTH_SHORT).show();
                        })
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
            }
        }
        return false;
    }

    // a deletion syncs, so it also removes the notes from Quick Note and the account's other devices
    private String deletedEverywhere(String subject) {
        if (!SyncManager.getSignedIn()) {
            return "";
        }
        return " " + subject + " also deleted in Quick Note and on every device signed in to " + SyncManager.getEmail() + ".";
    }

    public void createNote(View view) {
        Intent intent = new Intent(this, EditorActivity.class);
        intent.putExtra("edit", false);
        intent.putExtra("activeCategory", activeCategory);
        startActivity(intent);
    }

    public void editNote(long id) {
        Intent intent = new Intent(this, EditorActivity.class);
        intent.putExtra("edit", true);
        intent.putExtra("id", id);
        startActivity(intent);
    }

    public Cursor createEntriesCursor() {
        SQLiteDatabase db = handler.getReadableDatabase();
        if (activeCategory == -1) {
            return db.rawQuery("SELECT " + EntryCursorAdapter.COLUMNS + " FROM entries WHERE category_id IS NULL ORDER BY updated_at DESC", null);
        } else {
            return db.rawQuery("SELECT " + EntryCursorAdapter.COLUMNS + " FROM entries WHERE category_id = (SELECT sync_id FROM categories WHERE _id = ?) ORDER BY updated_at DESC", new String[]{ Long.toString(activeCategory) });
        }
    }

    // never matches the key inside a reference line (NoteSearch)
    public Cursor createEntriesCursorFiltered(CharSequence searchString) {
        return NoteSearch.search(handler.getReadableDatabase(), activeCategory, searchString.toString(), EntryCursorAdapter.COLUMNS);
    }

    public Cursor createCategoriesCursor() {
        SQLiteDatabase db = handler.getReadableDatabase();
        Cursor cursor = db.rawQuery("SELECT * FROM categories ORDER BY created_at ASC", null);
        MatrixCursor matrixCursor = new MatrixCursor(new String[] { "_id", "name" });
        matrixCursor.addRow(new Object[] { -1, "Main" });
        MergeCursor mergeCursor = new MergeCursor(new Cursor[] { matrixCursor, cursor });
        return mergeCursor;
    }

    public void addCategory(View view) {
        EditText txtBox = new EditText(this);
        txtBox.setSingleLine();
        // we use a FrameLayout to add left and right margin to the EditText
        FrameLayout container = new FrameLayout(this);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        float dpi = getApplicationContext().getResources().getDisplayMetrics().density;
        params.leftMargin = (int) (20 * dpi);
        params.rightMargin = (int) (20 * dpi);
        txtBox.setLayoutParams(params);
        container.addView(txtBox);
        AlertDialog inputDialog = new AlertDialog.Builder(this)
                .setTitle("Enter Category Name")
                .setView(container)
                .setPositiveButton("Add", (dialog, whichButton) -> {
                    String name = txtBox.getText().toString();
                    Category newCategory = new Category();
                    newCategory.name = txtBox.getText().toString();
                    handler.addCategory(newCategory);
                    categoryCursorAdapter.swapCursor(createCategoriesCursor());
                })
                .setNegativeButton("Cancel", (dialog, whichButton) -> dialog.dismiss())
                .create();
        inputDialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        inputDialog.show();
    }

    // A category sync removed while its menu was open: deleted on another device, or joined with
    // the account's category of the same name.
    private void categoryRemovedBySync() {
        Toast.makeText(this, "Sync removed this category.", Toast.LENGTH_SHORT).show();
    }

    public void renameCategory(long id) {
        String categoryName = handler.getCategoryName(id);
        if (categoryName == null) {
            categoryRemovedBySync();
            return;
        }
        EditText txtBox = new EditText(this);
        txtBox.setSingleLine();
        txtBox.setText(categoryName);
        // we use a FrameLayout to add left and right margin to the EditText
        FrameLayout container = new FrameLayout(this);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        float dpi = getApplicationContext().getResources().getDisplayMetrics().density;
        params.leftMargin = (int) (20 * dpi);
        params.rightMargin = (int) (20 * dpi);
        txtBox.setLayoutParams(params);
        container.addView(txtBox);
        AlertDialog inputDialog = new AlertDialog.Builder(this)
                .setTitle("Rename Category")
                .setView(container)
                .setPositiveButton("Rename", (dialog, whichButton) -> {
                    if (handler.getCategoryName(id) == null) {
                        categoryRemovedBySync();
                        return;
                    }
                    String name = txtBox.getText().toString();
                    Category renamedCategory = new Category();
                    renamedCategory.name = txtBox.getText().toString();
                    handler.updateCategory(id, renamedCategory);
                    categoryCursorAdapter.swapCursor(createCategoriesCursor());
                })
                .setNegativeButton("Cancel", (dialog, whichButton) -> dialog.dismiss())
                .create();
        inputDialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        inputDialog.show();
    }

    private void changeCategory(long id) {
        activeCategory = id;
        entryCursorAdapter.swapCursor(createEntriesCursor());
        DrawerLayout drawer = findViewById(R.id.drawer_layout);
        drawer.closeDrawers();
    }
}
