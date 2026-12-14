package com.kang.manhuale;
/** Stub: only the user-facing exception the comic parsers throw. */
public final class TextBookParser {
    public static class UnsupportedBookException extends Exception {
        public UnsupportedBookException(String msg) { super(msg); }
    }
}
