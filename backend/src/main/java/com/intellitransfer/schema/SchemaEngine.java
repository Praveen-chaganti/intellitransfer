package com.intellitransfer.schema;

import static com.intellitransfer.schema.FileSchema.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.IntStream;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVPrinter;
import org.springframework.stereotype.Component;

@Component
public class SchemaEngine {
    private static final int PROFILE_ROWS = 100;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final ObjectMapper json;

    public SchemaEngine(ObjectMapper json) {
        this.json = json;
    }

    public FileSchema infer(String sample, Format override, List<Integer> widths) throws IOException {
        String clean = sample.replaceFirst("^\uFEFF", "");
        String trimmed = clean.stripLeading();
        Format format = override != null ? override : trimmed.startsWith("<") ? Format.XML :
                trimmed.startsWith("[") || trimmed.startsWith("{") ? Format.JSON : Format.CSV;
        String delimiter = format == Format.CSV ? detectDelimiter(clean) : null;
        String recordElement = format == Format.XML ? detectRecord(clean) : null;
        List<Column> skeleton = format == Format.FIXED ? fixedColumns(widths) : List.of();
        FileSchema layout = new FileSchema(format, delimiter, recordElement, skeleton);

        List<Map<String, String>> rows = new ArrayList<>();
        read(new BufferedReader(new StringReader(clean)), layout, rows::add, PROFILE_ROWS);
        if (rows.isEmpty()) throw new IllegalArgumentException("The sample needs at least one data record.");

        var names = new java.util.LinkedHashSet<String>();
        rows.forEach(row -> names.addAll(row.keySet()));
        Map<String, Integer> indexes = new LinkedHashMap<>();
        skeleton.forEach(column -> indexes.put(column.name(), column.width()));
        List<Column> fields = names.stream().map(name -> {
            List<String> values = rows.stream().map(row -> row.get(name)).filter(Objects::nonNull)
                    .filter(value -> !value.isBlank()).toList();
            return new Column(name, typeOf(name, values), values.size() == rows.size(),
                    indexes.get(name), classify(name));
        }).toList();
        FileSchema schema = new FileSchema(format, delimiter, recordElement, fields);
        schema.check();
        return schema;
    }

    public void validate(InputStream input, FileSchema schema, boolean denySensitive) throws IOException {
        schema.check();
        var utf8 = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT);
        try (var reader = new BufferedReader(new InputStreamReader(input, utf8))) {
            reader.mark(1);
            if (reader.read() != 0xFEFF) reader.reset();
            var approved = new java.util.HashSet<>(schema.fields().stream().map(Column::name).toList());
            var ordered = schema.fields().stream().map(Column::name).toList();
            int count = read(reader, schema, row -> {
                if (!approved.containsAll(row.keySet())
                        || schema.format() == Format.CSV && !ordered.equals(List.copyOf(row.keySet()))) {
                    throw new IllegalArgumentException("The file structure differs from the approved schema.");
                }
                for (Column column : schema.fields()) {
                    String value = row.get(column.name());
                    if (value == null || value.isBlank()) {
                        if (column.required()) throw new IllegalArgumentException("A required column is missing or empty.");
                    } else if (denySensitive && column.classification() == Classification.SENSITIVE) {
                        throw new IllegalArgumentException("The file contains a field blocked by the external data policy.");
                    } else if (!matches(column.type(), value)) {
                        throw new IllegalArgumentException("A field does not match its approved type.");
                    }
                }
            }, Integer.MAX_VALUE);
            if (count == 0) throw new IllegalArgumentException("The file contains no data records.");
        }
    }

    public byte[] synthetic(FileSchema schema) throws IOException {
        var row = new LinkedHashMap<String, String>();
        schema.fields().forEach(column -> row.put(column.name(), testValue(column)));
        byte[] sample = switch (schema.format()) {
            case CSV -> {
                var text = new StringWriter();
                try (var csv = new CSVPrinter(text, csv(schema).get())) {
                    csv.printRecord(row.keySet());
                    csv.printRecord(row.values());
                }
                yield text.toString().getBytes(StandardCharsets.UTF_8);
            }
            case JSON -> {
                var object = json.createObjectNode();
                for (Column column : schema.fields()) {
                    String value = row.get(column.name());
                    if (value.isEmpty()) continue;
                    switch (column.type()) {
                        case BOOLEAN -> object.put(column.name(), Boolean.parseBoolean(value));
                        case INTEGER -> object.put(column.name(), Long.parseLong(value));
                        case DECIMAL -> object.put(column.name(), new BigDecimal(value));
                        default -> object.put(column.name(), value);
                    }
                }
                yield json.writeValueAsBytes(List.of(object));
            }
            case XML -> {
                var text = new StringBuilder("<").append(schema.recordElement()).append(">");
                row.forEach((key, value) -> text.append("<").append(key).append(">").append(value)
                        .append("</").append(key).append(">"));
                yield text.append("</").append(schema.recordElement()).append(">").toString().getBytes(StandardCharsets.UTF_8);
            }
            case FIXED -> {
                var text = new StringBuilder();
                schema.fields().forEach(column -> {
                    String value = row.get(column.name());
                    text.append(value).append(" ".repeat(column.width() - value.length()));
                });
                var unique = new StringBuilder();
                for (int index = 0; index < 128; index++) unique.append(text).append(RANDOM.nextBoolean() ? '\n' : '\r');
                yield unique.toString().getBytes(StandardCharsets.UTF_8);
            }
        };
        if (schema.format() == Format.FIXED) return sample;
        var unique = new java.io.ByteArrayOutputStream();
        unique.writeBytes(sample);
        // Trailing whitespace preserves the schema and makes even numeric-only test files unpredictable.
        String whitespace = schema.format() == Format.CSV ? "\r\n" : " \t\r\n";
        for (int index = 0; index < 192; index++) unique.write(whitespace.charAt(RANDOM.nextInt(whitespace.length())));
        return unique.toByteArray();
    }

    private static String testValue(Column column) {
        if (column.classification() == Classification.SENSITIVE && !column.required()) return "";
        String value = switch (column.type()) {
            case STRING -> "test-" + UUID.randomUUID().toString().substring(0, 8);
            case INTEGER -> "1";
            case DECIMAL -> "1";
            case BOOLEAN -> "true";
            case DATE -> "2000-01-01";
        };
        if (column.width() == null || column.width() >= value.length()) return value;
        if (column.type() == Type.STRING) return value.substring(0, column.width());
        if (column.type() == Type.BOOLEAN) return "1";
        throw new IllegalArgumentException("A fixed-width field is too narrow for its selected type.");
    }

    private int read(BufferedReader reader, FileSchema schema, java.util.function.Consumer<Map<String, String>> accept,
                     int max) throws IOException {
        return switch (schema.format()) {
            case CSV -> readCsv(reader, schema, accept, max);
            case JSON -> readJson(reader, accept, max);
            case XML -> readXml(reader, schema.recordElement(), accept, max);
            case FIXED -> readFixed(reader, schema, accept, max);
        };
    }

    private static CSVFormat.Builder csv(FileSchema schema) {
        return CSVFormat.DEFAULT.builder().setDelimiter(schema.delimiter().charAt(0)).setIgnoreEmptyLines(true);
    }

    private static int readCsv(BufferedReader reader, FileSchema schema,
                               java.util.function.Consumer<Map<String, String>> accept, int max) throws IOException {
        try (CSVParser parser = csv(schema).setHeader().setSkipHeaderRecord(true).get().parse(reader)) {
            int count = 0;
            for (var record : parser) {
                if (!record.isConsistent()) throw new IllegalArgumentException("A CSV record has the wrong number of columns.");
                accept.accept(new LinkedHashMap<>(record.toMap()));
                if (++count == max) break;
            }
            return count;
        } catch (java.io.UncheckedIOException error) {
            throw error.getCause();
        }
    }

    private int readJson(BufferedReader reader, java.util.function.Consumer<Map<String, String>> accept, int max)
            throws IOException {
        try (JsonParser parser = json.createParser(reader)) {
            parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            JsonToken start = parser.nextToken();
            int count = 0;
            if (start == JsonToken.START_ARRAY) {
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    accept.accept(flatJson(parser));
                    if (++count == max) return count;
                }
            } else if (start == JsonToken.START_OBJECT) {
                accept.accept(flatJson(parser));
                count++;
            } else {
                throw new IllegalArgumentException("Expected a JSON object or array of objects.");
            }
            if (parser.nextToken() != null) throw new IllegalArgumentException("Unexpected data after the JSON document.");
            return count;
        }
    }

    private Map<String, String> flatJson(JsonParser parser) throws IOException {
        if (parser.currentToken() != JsonToken.START_OBJECT) throw new IllegalArgumentException("Expected a flat JSON record.");
        Map<String, String> row = new LinkedHashMap<>();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            if (parser.currentToken() != JsonToken.FIELD_NAME || row.size() >= 256) {
                throw new IllegalArgumentException("Invalid JSON record.");
            }
            String name = parser.currentName();
            JsonToken value = parser.nextToken();
            if (value == null || !value.isScalarValue()) throw new IllegalArgumentException("JSON fields must be scalar.");
            row.put(name, value == JsonToken.VALUE_NULL ? null : parser.getValueAsString());
        }
        return row;
    }

    private static XMLInputFactory xml() {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return factory;
    }

    private static String detectRecord(String sample) throws IOException {
        try {
            var reader = xml().createXMLStreamReader(new StringReader(sample));
            try {
                List<String> stack = new ArrayList<>();
                while (reader.hasNext()) {
                    int token = reader.next();
                    if (token == XMLStreamConstants.START_ELEMENT) {
                        stack.add(reader.getLocalName());
                        if (stack.size() == 3) return stack.get(1);
                    } else if (token == XMLStreamConstants.END_ELEMENT) {
                        if (stack.size() == 2) return stack.getFirst();
                    } else if (token == XMLStreamConstants.DTD) {
                        throw new IllegalArgumentException("XML document types are prohibited.");
                    }
                }
            } finally {
                reader.close();
            }
        } catch (XMLStreamException error) {
            throw new IOException("Invalid XML sample.", error);
        }
        throw new IllegalArgumentException("The XML sample needs a record and fields.");
    }

    private static int readXml(BufferedReader input, String record, java.util.function.Consumer<Map<String, String>> accept,
                               int max) throws IOException {
        try {
            var reader = xml().createXMLStreamReader(input);
            try {
                int depth = 0;
                int count = 0;
                boolean rootRecord = false;
                while (reader.hasNext()) {
                    int event = reader.next();
                    if (event == XMLStreamConstants.DTD) throw new IllegalArgumentException("XML document types are prohibited.");
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        depth++;
                        if (depth == 1) rootRecord = record.equals(reader.getLocalName());
                        if (rootRecord || depth == 2 && record.equals(reader.getLocalName())) {
                            accept.accept(xmlRow(reader));
                            depth--;
                            if (++count == max) return count;
                        } else if (depth > 1) {
                            throw new IllegalArgumentException("The XML record element differs from the approved schema.");
                        }
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        depth--;
                    } else if (event == XMLStreamConstants.CHARACTERS && !reader.isWhiteSpace()) {
                        throw new IllegalArgumentException("Unexpected text outside XML records.");
                    }
                }
                return count;
            } finally {
                reader.close();
            }
        } catch (XMLStreamException error) {
            throw new IOException("Invalid XML file.", error);
        }
    }

    private static Map<String, String> xmlRow(javax.xml.stream.XMLStreamReader reader) throws XMLStreamException {
        Map<String, String> row = new LinkedHashMap<>();
        if (reader.getAttributeCount() > 0) throw new IllegalArgumentException("XML record attributes are unsupported.");
        while (reader.hasNext()) {
            int token = reader.next();
            if (token == XMLStreamConstants.END_ELEMENT) return row;
            if (token == XMLStreamConstants.START_ELEMENT) {
                String field = reader.getLocalName();
                if (row.size() >= 256 || reader.getAttributeCount() > 0 || row.containsKey(field)) {
                    throw new IllegalArgumentException("XML fields must be unique scalar elements without attributes.");
                }
                row.put(field, reader.getElementText());
            } else if (token == XMLStreamConstants.CHARACTERS && !reader.isWhiteSpace()) {
                throw new IllegalArgumentException("Unexpected XML record text.");
            }
        }
        throw new IllegalArgumentException("Incomplete XML record.");
    }

    private static int readFixed(BufferedReader input, FileSchema schema,
                                 java.util.function.Consumer<Map<String, String>> accept, int max) throws IOException {
        int expected = schema.fields().stream().mapToInt(Column::width).sum();
        int count = 0;
        for (String line; (line = input.readLine()) != null; ) {
            if (line.length() != expected) throw new IllegalArgumentException("A fixed-width record has an unexpected length.");
            int offset = 0;
            Map<String, String> row = new LinkedHashMap<>();
            for (Column field : schema.fields()) {
                row.put(field.name(), line.substring(offset, offset += field.width()).strip());
            }
            accept.accept(row);
            if (++count == max) break;
        }
        return count;
    }

    private static List<Column> fixedColumns(List<Integer> widths) {
        if (widths == null || widths.isEmpty() || widths.size() > 256 || widths.stream()
                .anyMatch(width -> width == null || width < 1 || width > 4096)) {
            throw new IllegalArgumentException("Enter widths for each fixed-width column.");
        }
        return IntStream.range(0, widths.size()).mapToObj(i ->
                new Column("field_" + (i + 1), Type.STRING, false, widths.get(i), Classification.GENERAL)).toList();
    }

    private static String detectDelimiter(String sample) {
        boolean quoted = false;
        int[] counts = new int[4];
        String options = ",;\t|";
        for (int i = 0; i < sample.length(); i++) {
            char ch = sample.charAt(i);
            if (ch == '"') quoted = !quoted;
            if (quoted) continue;
            if (ch == '\n' || ch == '\r') break;
            int index = options.indexOf(ch);
            if (index >= 0) counts[index]++;
        }
        int best = 0;
        for (int i = 1; i < counts.length; i++) if (counts[i] > counts[best]) best = i;
        return String.valueOf(options.charAt(best));
    }

    private static Classification classify(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.matches(".*(ssn|passport|password|secret|email|phone|birth|card_number|account_number).*")) {
            return Classification.SENSITIVE;
        }
        if (lower.matches(".*(amount|balance|currency|price).*")) return Classification.FINANCIAL;
        if (lower.endsWith("id") || lower.endsWith("_code")) return Classification.IDENTIFIER;
        return Classification.GENERAL;
    }

    private static Type typeOf(String name, List<String> values) {
        if (values.isEmpty() || classify(name) == Classification.IDENTIFIER
                || values.stream().anyMatch(value -> value.matches("0[0-9]+"))) return Type.STRING;
        for (Type type : List.of(Type.INTEGER, Type.DECIMAL, Type.BOOLEAN, Type.DATE)) {
            if (values.stream().allMatch(value -> matches(type, value))) return type;
        }
        return Type.STRING;
    }

    private static boolean matches(Type type, String value) {
        String text = value.strip();
        return switch (type) {
            case STRING -> true;
            case INTEGER -> text.matches("[+-]?[0-9]+");
            case DECIMAL -> {
                try { new BigDecimal(text); yield true; }
                catch (NumberFormatException error) { yield false; }
            }
            case BOOLEAN -> text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false") || text.equals("0") || text.equals("1");
            case DATE -> {
                try { LocalDate.parse(text); yield true; }
                catch (DateTimeParseException error) { yield false; }
            }
        };
    }
}
