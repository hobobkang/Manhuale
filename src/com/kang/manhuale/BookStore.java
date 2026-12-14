package com.kang.manhuale;
/** Minimal book record (no sync fields). */
public final class BookStore {
    public static class Book {
        public String id = "";        // uri string
        public String title = "";
        public String sourceFolder = "";
        public String format = "";
        public long size;
        public String path = "";      // real file path when derivable, else ""
        public long addedAt;          // first scanned into this library
        public long updatedAt;        // last read (最近閱讀 sort)
    }
}
