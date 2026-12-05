package com.flawiddsouza.writer;

import java.util.Date;

public class Entry {
    public String title;
    public String body;
    // the category a new note goes in: its _id, -1 for Main
    public Long categoryId;
    // the category a saved note is in: its sync_id, null for Main
    public String categorySyncId;
    public Date createdAt;
    public Date updatedAt;
}
