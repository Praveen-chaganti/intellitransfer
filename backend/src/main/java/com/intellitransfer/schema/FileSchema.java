package com.intellitransfer.schema;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public record FileSchema(Format format, String delimiter, String recordElement, List<Column> fields) {
    public enum Format { CSV, JSON, XML, FIXED }
    public enum Type { STRING, INTEGER, DECIMAL, BOOLEAN, DATE }
    public enum Classification { GENERAL, IDENTIFIER, FINANCIAL, SENSITIVE }
    public record Column(String name, Type type, boolean required, Integer width, Classification classification) {}

    public void check() {
        if (format == null || fields == null || fields.isEmpty() || fields.size() > 256) {
            throw new IllegalArgumentException("Provide a format and between 1 and 256 columns.");
        }
        if (format == Format.CSV && (delimiter == null || delimiter.length() != 1
                || ",;\t|".indexOf(delimiter.charAt(0)) < 0)) {
            throw new IllegalArgumentException("Choose a comma, semicolon, tab or pipe delimiter.");
        }
        if (format == Format.XML && !xmlName(recordElement)) {
            throw new IllegalArgumentException("Provide a valid XML record element.");
        }
        Set<String> names = new HashSet<>();
        for (Column column : fields) {
            if (column == null || column.name() == null || column.name().isBlank() || column.name().length() > 160
                    || column.type() == null || column.classification() == null || !names.add(column.name())) {
                throw new IllegalArgumentException("Each field needs a unique name, type and classification.");
            }
            if (format == Format.XML && !xmlName(column.name())) throw new IllegalArgumentException("Invalid XML field name.");
            if (format == Format.FIXED && (column.width() == null || column.width() < 1 || column.width() > 4096)) {
                throw new IllegalArgumentException("Fixed-width columns require widths between 1 and 4096.");
            }
        }
    }

    private static boolean xmlName(String name) {
        return name != null && name.matches("[A-Za-z_][A-Za-z0-9_.-]{0,159}");
    }
}
