package com.flawiddsouza.writer;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.os.Bundle;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.ActionBar.LayoutParams;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.PreferenceManager;
import android.view.KeyEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.Toast;

import com.flawiddsouza.writer.attachments.EditorAttachments;
import com.flawiddsouza.writer.attachments.NoteEditText;

public class EditorActivity extends AppCompatActivity {

    private EditText title;
    private NoteEditText editText;
    private android.view.View scanlinesOverlay;
    private android.view.View chromaticOverlay;
    private boolean edit;
    private long activeCategory;
    private long id;
    WriterDatabaseHandler handler;
    Entry thisEntry;
    private EditorAttachments attachments;
    // the note's text while this screen is stopped (NoteDrafts), found again by a key in the saved state
    private NoteDrafts drafts;
    private String draftKey;
    private static final String STATE_DRAFT = "draft";
    // the draft itself, compressed, only when its file could not be written
    private static final String STATE_DRAFT_PACKED = "draftPacked";
    // Half of what Android's message for a stopped screen's state holds, with the fields' own parts
    // beside it. Room for a note of about 290,000 characters, both as it is now and as it was opened.
    private static final int DRAFT_PACKED_BYTES = 250_000;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_editor);

        ActionBar actionBar = getSupportActionBar();
        View view = getLayoutInflater().inflate(R.layout.custom_action_bar, null);
        actionBar.setDisplayShowTitleEnabled(false);
        actionBar.setDisplayShowHomeEnabled(false);
        actionBar.setDisplayShowCustomEnabled(true);
        LayoutParams layoutParams = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT); // Why? See: http://stackoverflow.com/a/23399652/4932305
        actionBar.setCustomView(view, layoutParams);

        title = (EditText) view.findViewById(R.id.actionBarTitle);
        editText = (NoteEditText) findViewById(R.id.editText);
        scanlinesOverlay = findViewById(R.id.scanlines_overlay);
        chromaticOverlay = findViewById(R.id.chromatic_overlay);
        handler = WriterDatabaseHandler.getInstance(this);
        // registers the photo picker, which has to happen before the activity starts
        attachments = new EditorAttachments(this, editText, (ImageButton) view.findViewById(R.id.attachButton));

        Bundle bundle = getIntent().getExtras();
        edit = bundle.getBoolean("edit");
        activeCategory = bundle.getLong("activeCategory");

        // A screen made again, such as after Android ended Writer in the background, gets the
        // note's text from its draft, before Android restores the fields: the note's field then
        // finds its cursor and its place in that text, and the title brings back its own text.
        drafts = NoteDrafts.of(this);
        draftKey = savedInstanceState == null ? null : savedInstanceState.getString(STATE_DRAFT);
        NoteDraft draft = null;
        if(draftKey != null) {
            // the state holds the text only when the file could not be written, and is then the newer one
            byte[] packed = savedInstanceState.getByteArray(STATE_DRAFT_PACKED);
            draft = packed == null ? drafts.load(draftKey) : NoteDrafts.unpack(packed);
        }
        if(draftKey == null) {
            draftKey = NoteDrafts.newKey();
        }
        if(draft != null) {
            editText.setText(draft.body);
        }

        if(edit) {
            id = bundle.getLong("id");
            if(draft != null) {
                // the note as first opened, not as it is now, so a change synced in meanwhile is
                // merged with what was typed rather than lost (see saveEditedEntry)
                thisEntry = new Entry();
                thisEntry.title = savedInstanceState.getString("openedTitle");
                thisEntry.body = draft.openedBody;
                thisEntry.categorySyncId = savedInstanceState.getString("openedCategorySyncId");
            } else {
                // also a screen made again whose draft is gone: the note as it is saved
                thisEntry = handler.getEntry(id);
                if(thisEntry.title == null) {
                    Toast.makeText(this, "This note was deleted on another device.", Toast.LENGTH_LONG).show();
                    finish();
                    return;
                }
                title.setText(thisEntry.title);
                editText.setText(thisEntry.body);
                editText.setSelection(editText.getText().length()); // Place cursor at the end of text
            }
        }

        // Privacy Mode
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(this);
        // pictures in the note fade with its text
        int attachmentAlpha = 255;
        if(preferences.getBoolean("Privacy_Mode_Boolean", false)) {
            boolean opacityEnabled = preferences.getBoolean("Privacy_Mode_Opacity_Enabled", false);
            boolean shadowEnabled = preferences.getBoolean("Privacy_Mode_Shadow_Enabled", false);
            boolean scanlinesEnabled = preferences.getBoolean("Privacy_Mode_Scanlines_Enabled", false);
            boolean chromaticEnabled = preferences.getBoolean("Privacy_Mode_Chromatic_Enabled", false);
            int opacityIntensity = preferences.getInt("Privacy_Mode_Opacity_Value", 128);
            int shadowIntensity = preferences.getInt("Privacy_Mode_Shadow_Value", 128);
            int scanlinesIntensity = preferences.getInt("Privacy_Mode_Scanlines_Value", 50);
            int chromaticIntensity = preferences.getInt("Privacy_Mode_Chromatic_Value", 30);

            // Reset shadow first
            title.setShadowLayer(0, 0, 0, android.graphics.Color.TRANSPARENT);
            editText.setShadowLayer(0, 0, 0, android.graphics.Color.TRANSPARENT);

            // Calculate text and shadow alpha
            int textAlpha = 255;
            int shadowAlpha = 0;

            if (opacityEnabled && !shadowEnabled) {
                // Only opacity: reduce text transparency
                textAlpha = 255 - opacityIntensity;
            } else if (shadowEnabled && !opacityEnabled) {
                // Only shadow: transparent text with shadow
                textAlpha = 0;
                shadowAlpha = 60 + (int)(shadowIntensity / 2.8f); // 60-150 range
            } else if (opacityEnabled && shadowEnabled) {
                // Both: text is transparent, opacity controls shadow transparency
                textAlpha = 0;
                int baseShadowAlpha = 60 + (int)(shadowIntensity / 2.8f);
                shadowAlpha = (int)(baseShadowAlpha * (255 - opacityIntensity) / 255.0f);
            }
            attachmentAlpha = textAlpha > 0 ? textAlpha : shadowAlpha;

            // Apply shadow if enabled
            if (shadowEnabled && shadowAlpha > 0) {
                float shadowRadius = 2 + (shadowIntensity / 40f); // 2-8 range (more blur)
                float shadowOffset = 0.5f + (shadowIntensity / 200f); // 0.5-1.8 range (less offset)

                // white like the title text, which sits on the dark action bar
                title.setShadowLayer(
                    shadowRadius,
                    shadowOffset,
                    shadowOffset,
                    android.graphics.Color.argb(shadowAlpha, 255, 255, 255)
                );
                editText.setShadowLayer(
                    shadowRadius,
                    shadowOffset,
                    shadowOffset,
                    android.graphics.Color.argb(shadowAlpha, 0, 0, 0)
                );
            }

            // Apply final text color
            // the title stays white on the dark action bar (custom_action_bar.xml)
            title.setTextColor(android.graphics.Color.argb(textAlpha, 255, 255, 255));
            editText.setTextColor(android.graphics.Color.argb(textAlpha, 0, 0, 0));

            // Apply scanlines if enabled
            if (scanlinesEnabled) {
                ScanlinesDrawable scanlinesDrawable = new ScanlinesDrawable(scanlinesIntensity);
                scanlinesOverlay.setBackground(scanlinesDrawable);
                scanlinesOverlay.setVisibility(android.view.View.VISIBLE);
            } else {
                scanlinesOverlay.setVisibility(android.view.View.GONE);
            }

            // Apply chromatic aberration if enabled
            if (chromaticEnabled) {
                ChromaticAberrationDrawable chromaticDrawable = new ChromaticAberrationDrawable(chromaticIntensity);
                chromaticOverlay.setBackground(chromaticDrawable);
                chromaticOverlay.setVisibility(android.view.View.VISIBLE);
            } else {
                chromaticOverlay.setVisibility(android.view.View.GONE);
            }
        }

        attachments.start(attachmentAlpha);

        // Handle back button press
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                String entryTitle = title.getText().toString();
                String entryBody = editText.getText().toString();

                boolean saved;
                if(!edit) {
                    Entry newEntry = new Entry();
                    newEntry.title = entryTitle;
                    newEntry.body = entryBody;
                    newEntry.categoryId = activeCategory;
                    saved = handler.addEntry(newEntry);
                } else {
                    // emptying a note deletes it
                    saved = handler.saveEditedEntry(id, thisEntry, entryTitle, entryBody);
                }
                if(!saved) {
                    // closing now would lose what was typed
                    new AlertDialog.Builder(EditorActivity.this)
                            .setTitle("Could not save this note")
                            .setMessage("Your phone may be out of storage. Your text is still here. Free up some space, then go back again to save it.")
                            .setPositiveButton("Keep editing", null)
                            .setNegativeButton("Discard changes", (dialog, which) -> close())
                            .show();
                    return;
                }
                close();
            }

            private void close() {
                drafts.delete(draftKey);
                finish();
            }
        });
    }

    // Ctrl+I attaches an image or video, only while Writer can attach
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if(attachments != null && attachments.handleKey(event)) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        // When the phone turns or the theme switches, the state stays inside Writer, so it may be of
        // any size. Otherwise Android carries it, up to a limit that ends the app (NoteDrafts).
        boolean carried = !isChangingConfigurations();
        editText.setKeepsLongHistory(!carried);
        super.onSaveInstanceState(outState);
        boolean opened = edit && thisEntry != null;
        outState.putString(STATE_DRAFT, draftKey);
        NoteDraft draft = new NoteDraft(editText.getText().toString(), opened ? thisEntry.body : null);
        if(!drafts.save(draftKey, draft)) {
            // The disk is full. For a note too long even when compressed, a file from an earlier stop
            // stays: older typing brings back more than the saved note does.
            byte[] packed = NoteDrafts.pack(draft);
            if(!carried || packed.length <= DRAFT_PACKED_BYTES) {
                outState.putByteArray(STATE_DRAFT_PACKED, packed);
            }
        }
        if(opened) {
            outState.putString("openedTitle", thisEntry.title);
            outState.putString("openedCategorySyncId", thisEntry.categorySyncId);
        }
    }
}
