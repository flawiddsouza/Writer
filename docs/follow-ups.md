# Follow-ups

Known problems and unchecked cases left for later. Remove an entry once it is done.

## 2026-12-31: note list, pictures and unsaved typing

Found while reviewing the change that keeps an open note's unsaved typing in a file (`NoteDrafts`).
All are open. Each was read from the code and not reproduced, unless it says otherwise.

- **Unsaved typing in a very long note is lost when the storage is full.** The draft file cannot be
  written, and the copy in the screen's state is left out above 250,000 bytes compressed, about
  290,000 characters. Steps: full storage, type in such a note, press Home, then let Android end
  Writer, or turn the phone before coming back. The note shows as last saved, or as an older draft.
  A device test covers the size limit. Next: keep a draft that could not be written in memory while
  Writer runs, which covers turning the phone.
- **An editor still open in one window can write its draft again after another window signed out of an
  encrypted account.** The note's text then stays in Writer's private storage until the list next
  starts new. Next: have `NoteDrafts.save` refuse once the account was cleared.
- **A note renamed on another device can get its old title back.** This needs the draft to be missing,
  as in the two cases above: the title field brings back its own text, and Back saves it. Next: keep
  the title as opened in the saved state and compare with that in `EditorActivity.onCreate`.
- **A synced title over 5,000 characters is cut when its note is opened and closed in Writer.** Android
  cuts the text of a one-line field there, and Back saves what the field shows. Older than this change.
  Next: compare the title on Back with what the field was given, not with the note's own title.
- **A picture already seen can turn into "Connect to load" while offline.** Steps: open the note while
  the storage is full, or with a video over 250 MB just uploaded, go offline, scroll more than a screen
  away and back. Next: in `AttachmentEditor`, let a picture go only when its first part is in the cache.
- **Pasting a full-length title about 20 times could make the screen's state too large**, since the
  title field has no limit on its undo history. Next: give it the limit `NoteEditText` has.
- **Local note ids can be used again.** `entries._id` has no `AUTOINCREMENT`, so when sync deletes the
  newest note while it is open and adds another, Back merges the typing into the new note. Usually that
  makes a conflict copy. When both notes had only a title, the typing goes into the other note. Older
  than this change. Next: check on Back that the row is still the note that was opened.
- **The Up arrow in Settings starts a new list, so the category and search are lost.** Android's Back
  keeps them. Older than this change. Next: make Up in `SettingsActivity` do what Back does.
- **Deleting a note or switching category during a search shows the whole list, while the search text
  stays.** Older than this change. Next: have both paths in `MainActivity` run the current search again.
- **Scrolling could wait for a running search in a very large collection.** Rows read their text on the
  main thread, over the same database connection as the search. Not seen or timed. Next: time scrolling
  while typing a search with 3,000 long notes.
- **Android 14 and 15 were never run.** The white start-up window after Back was only checked on an
  Android 16 emulator, and the hand-on in `MainActivity` matters most on 14 and 15. Next: run the
  Back check from AGENTS.md on an Android 14 emulator.
- **One typed letter was lost once in a 180,000-character note.** On a busy emulator, right after Android
  had ended Writer and the note came back, "RRR" was typed and Back pressed about two seconds later. The
  note was saved with "RR". The typing from before the end was whole. Thirteen repeats of the same steps
  kept every letter, nine in the new version and four in the one before, so the cause is unknown. Next: if
  it shows again, log what the keyboard sends to `NoteEditText` until Back.

## 2027-01-01: typing in a long note

Measured on an emulator with a release build while fixing the typing lag.

- **Each picture or video below the cursor adds about 0.15 ms to every letter.** With 100 of them below
  the cursor a letter took 17 ms, with 10 it took 5 ms, against 3 ms with none. Android tells the text
  layout about every span a letter moves, and it lays out each attachment's line again. By the code,
  not measured, the same goes for each emoji that the phone's own font lacks. Next: only if notes with
  that many turn up, keep those spans from the layout's listener while they only move.
- **Typing in one very long paragraph is slower.** A letter in a paragraph of 50,000 characters without
  a line break took 28 ms, 43 ms before the fix. Android lays out the whole paragraph again. No fix known.
