package nebulaserver.json;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Json {
    private static final int MAX_DOCUMENT_BYTES = 32 * 1024 * 1024;

    private Json() {
    }

    public static Object parse(Path file) throws IOException {
        long size = Files.size(file);
        if (size > MAX_DOCUMENT_BYTES) {
            throw new IOException("JSON file is too large: " + file);
        }
        return parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    public static Object parse(String input) throws IOException {
        Parser parser = new Parser(input);
        Object value = parser.readValue();
        parser.skipWhitespace();
        if (!parser.atEnd()) {
            throw parser.error("Unexpected trailing content");
        }
        return value;
    }

    public static String stringify(Object value) {
        StringBuilder output = new StringBuilder();
        writeValue(output, value);
        return output.toString();
    }

    private static void writeValue(StringBuilder output, Object value) {
        if (value == null) {
            output.append("null");
        } else if (value instanceof String string) {
            writeString(output, string);
        } else if (value instanceof Boolean || value instanceof BigDecimal
                || value instanceof Integer || value instanceof Long) {
            output.append(value);
        } else if (value instanceof Map<?, ?> map) {
            output.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("JSON object keys must be strings");
                }
                if (!first) {
                    output.append(',');
                }
                first = false;
                writeString(output, key);
                output.append(':');
                writeValue(output, entry.getValue());
            }
            output.append('}');
        } else if (value instanceof List<?> list) {
            output.append('[');
            for (int index = 0; index < list.size(); index++) {
                if (index != 0) {
                    output.append(',');
                }
                writeValue(output, list.get(index));
            }
            output.append(']');
        } else {
            throw new IllegalArgumentException("Unsupported JSON value: " + value.getClass().getName());
        }
    }

    private static void writeString(StringBuilder output, String value) {
        output.append('"');
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> output.append("\\\"");
                case '\\' -> output.append("\\\\");
                case '\b' -> output.append("\\b");
                case '\f' -> output.append("\\f");
                case '\n' -> output.append("\\n");
                case '\r' -> output.append("\\r");
                case '\t' -> output.append("\\t");
                default -> {
                    if (Character.isHighSurrogate(character) && index + 1 < value.length()
                            && Character.isLowSurrogate(value.charAt(index + 1))) {
                        output.append(character).append(value.charAt(++index));
                    } else if (character < 0x20 || Character.isSurrogate(character)) {
                        output.append(String.format("\\u%04x", (int) character));
                    } else {
                        output.append(character);
                    }
                }
            }
        }
        output.append('"');
    }

    private static final class Parser {
        private final String input;
        private int position;

        private Parser(String input) {
            this.input = input;
        }

        private Object readValue() throws IOException {
            skipWhitespace();
            if (atEnd()) {
                throw error("Expected a JSON value");
            }
            return switch (input.charAt(position)) {
                case '{' -> readObject();
                case '[' -> readArray();
                case '"' -> readString();
                case 't' -> readLiteral("true", Boolean.TRUE);
                case 'f' -> readLiteral("false", Boolean.FALSE);
                case 'n' -> readLiteral("null", null);
                default -> readNumber();
            };
        }

        private Map<String, Object> readObject() throws IOException {
            position++;
            skipWhitespace();
            Map<String, Object> object = new LinkedHashMap<>();
            if (readIf('}')) {
                return object;
            }
            while (true) {
                skipWhitespace();
                if (atEnd() || input.charAt(position) != '"') {
                    throw error("Expected an object key");
                }
                String key = readString();
                skipWhitespace();
                if (!readIf(':')) {
                    throw error("Expected ':' after object key");
                }
                Object value = readValue();
                if (object.containsKey(key)) {
                    throw error("Duplicate object key: " + key);
                }
                object.put(key, value);
                skipWhitespace();
                if (readIf('}')) {
                    return object;
                }
                if (!readIf(',')) {
                    throw error("Expected ',' or '}'");
                }
            }
        }

        private List<Object> readArray() throws IOException {
            position++;
            skipWhitespace();
            List<Object> array = new ArrayList<>();
            if (readIf(']')) {
                return array;
            }
            while (true) {
                array.add(readValue());
                skipWhitespace();
                if (readIf(']')) {
                    return array;
                }
                if (!readIf(',')) {
                    throw error("Expected ',' or ']'");
                }
            }
        }

        private String readString() throws IOException {
            position++;
            StringBuilder value = new StringBuilder();
            while (!atEnd()) {
                char character = input.charAt(position++);
                if (character == '"') {
                    return value.toString();
                }
                if (character < 0x20) {
                    throw error("Unescaped control character in string");
                }
                if (character != '\\') {
                    value.append(character);
                    continue;
                }
                if (atEnd()) {
                    throw error("Incomplete escape sequence");
                }
                char escape = input.charAt(position++);
                switch (escape) {
                    case '"', '\\', '/' -> value.append(escape);
                    case 'b' -> value.append('\b');
                    case 'f' -> value.append('\f');
                    case 'n' -> value.append('\n');
                    case 'r' -> value.append('\r');
                    case 't' -> value.append('\t');
                    case 'u' -> value.append(readUnicodeEscape());
                    default -> throw error("Invalid escape sequence");
                }
            }
            throw error("Unterminated string");
        }

        private char readUnicodeEscape() throws IOException {
            if (position + 4 > input.length()) {
                throw error("Incomplete Unicode escape");
            }
            int value = 0;
            for (int index = 0; index < 4; index++) {
                char character = input.charAt(position++);
                int digit = character >= '0' && character <= '9' ? character - '0'
                        : character >= 'a' && character <= 'f' ? character - 'a' + 10
                        : character >= 'A' && character <= 'F' ? character - 'A' + 10 : -1;
                if (digit < 0) {
                    throw error("Invalid Unicode escape");
                }
                value = (value << 4) | digit;
            }
            return (char) value;
        }

        private Object readNumber() throws IOException {
            int start = position;
            readIf('-');
            if (!readIf('0')) {
                readDigits();
            }
            if (readIf('.')) {
                readDigits();
            }
            if (readIf('e') || readIf('E')) {
                if (!readIf('+')) {
                    readIf('-');
                }
                readDigits();
            }
            if (start == position) {
                throw error("Expected a JSON value");
            }
            try {
                return new BigDecimal(input.substring(start, position));
            } catch (NumberFormatException exception) {
                throw error("Invalid number");
            }
        }

        private void readDigits() throws IOException {
            int start = position;
            while (!atEnd() && input.charAt(position) >= '0' && input.charAt(position) <= '9') {
                position++;
            }
            if (start == position) {
                throw error("Expected a digit");
            }
        }

        private Object readLiteral(String literal, Object value) throws IOException {
            if (!input.startsWith(literal, position)) {
                throw error("Invalid JSON literal");
            }
            position += literal.length();
            return value;
        }

        private void skipWhitespace() {
            while (!atEnd() && switch (input.charAt(position)) {
                case ' ', '\t', '\r', '\n' -> true;
                default -> false;
            }) {
                position++;
            }
        }

        private boolean readIf(char expected) {
            if (!atEnd() && input.charAt(position) == expected) {
                position++;
                return true;
            }
            return false;
        }

        private boolean atEnd() {
            return position >= input.length();
        }

        private IOException error(String message) {
            return new IOException(message + " at character " + position);
        }
    }
}
