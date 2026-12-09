package com.intellitransfer.schema;

import java.util.HashSet;
import java.util.List;
import java.util.TreeMap;

record SchemaDefinition(String name, String format, String description, String sourceReference, List<Layout> layouts) {
    enum DataType { STRING, INTEGER, DECIMAL, BOOLEAN, DATE, TIME, DATETIME, OBJECT, ARRAY, BINARY, UNKNOWN }
    enum Requirement { REQUIRED, OPTIONAL, CONDITIONAL, UNKNOWN }
    enum Sensitivity { YES, NO, REVIEW }

    record Layout(String name, String selector, String description, Integer recordLength, List<Field> fields) {}

    record Field(String name, DataType type, String description, Requirement required, Sensitivity pii, Sensitivity pci,
                 String valueFormat, Integer start, Integer end) {}

    void check() {
        text(name, "Schema name", 160, true);
        text(format, "File format", 100, true);
        text(description, "Schema description", 2000, false);
        text(sourceReference, "Source reference", 1000, false);
        if (layouts == null || layouts.isEmpty() || layouts.size() > 32) {
            throw new IllegalArgumentException("Include between 1 and 32 record layouts.");
        }

        var names = new HashSet<String>();
        int count = 0;
        for (Layout layout : layouts) {
            if (layout == null) throw new IllegalArgumentException("Every record layout needs a name.");
            text(layout.name(), "Layout name", 160, true);
            if (!names.add(layout.name().strip())) throw new IllegalArgumentException("Record layout names must be unique.");
            text(layout.selector(), "Record selector", 400, false);
            text(layout.description(), "Record description", 2000, false);
            if (layout.recordLength() != null && (layout.recordLength() < 1 || layout.recordLength() > 1_000_000)) {
                throw new IllegalArgumentException("Record length must be between 1 and 1,000,000.");
            }
            if (layout.fields() == null || layout.fields().isEmpty()) {
                throw new IllegalArgumentException("Add at least one field to each record layout.");
            }
            count += layout.fields().size();
            if (count > 2000) throw new IllegalArgumentException("A schema can contain up to 2,000 fields.");
            checkFields(layout);
        }
    }

    private static void checkFields(Layout layout) {
        var names = new HashSet<String>();
        var positions = new TreeMap<Integer, Integer>();
        for (Field field : layout.fields()) {
            if (field == null) throw new IllegalArgumentException("Every field needs a name.");
            text(field.name(), "Field name", 200, true);
            if (!names.add(field.name().strip())) throw new IllegalArgumentException("Field names must be unique within a layout.");
            text(field.description(), "Field description", 2000, false);
            text(field.valueFormat(), "Field value format", 400, false);
            if (field.type() == null || field.required() == null || field.pii() == null || field.pci() == null) {
                throw new IllegalArgumentException("Every field needs a type, required status, and PII and PCI flags.");
            }
            if (field.start() == null && field.end() == null) continue;
            if (field.start() == null || field.end() == null || field.start() < 1 || field.end() < field.start()
                    || field.end() > 1_000_000 || layout.recordLength() != null && field.end() > layout.recordLength()) {
                throw new IllegalArgumentException("Field positions must be a valid 1-based range within the record.");
            }
            var previous = positions.floorEntry(field.start());
            var next = positions.ceilingEntry(field.start());
            if (previous != null && previous.getValue() >= field.start() || next != null && next.getKey() <= field.end()) {
                throw new IllegalArgumentException("Field positions in a record layout must not overlap.");
            }
            positions.put(field.start(), field.end());
        }
    }

    private static void text(String value, String label, int limit, boolean required) {
        if (required && (value == null || value.isBlank()) || value != null && value.length() > limit) {
            throw new IllegalArgumentException(label + " must " + (required ? "be present and " : "") + "use at most " + limit + " characters.");
        }
    }
}
