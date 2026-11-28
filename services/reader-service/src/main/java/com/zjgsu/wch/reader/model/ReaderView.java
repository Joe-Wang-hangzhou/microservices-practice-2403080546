package com.zjgsu.wch.reader.model;

/**
 * Public projection of a reader account that omits password hashes.
 */
public record ReaderView(Long id, String name, String username, String role, boolean active) {
    public static ReaderView from(Reader reader) {
        return new ReaderView(reader.id, reader.name, reader.username, reader.role, reader.active);
    }
}
