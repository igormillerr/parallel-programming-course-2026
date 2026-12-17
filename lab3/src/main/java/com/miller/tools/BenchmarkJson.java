package com.miller.tools;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** JSON for the experiment plan and artifacts, without adding runtime dependencies. */
final class BenchmarkJson {
    private final String source;
    private int position;

    private BenchmarkJson(String source) {
        this.source = source;
    }

    static Object parse(String source) {
        BenchmarkJson parser = new BenchmarkJson(source);
        Object result = parser.value();
        parser.space();

        if (parser.position != source.length()) {
            throw parser.error("trailing content");
        }

        return result;
    }

    static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("expected JSON object");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        for (var entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException("expected string key");
            }

            result.put(key, entry.getValue());
        }

        return result;
    }

    static String write(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String string) {
            StringBuilder result = new StringBuilder("\"");
            for (char character : string.toCharArray()) {
                switch (character) {
                    case '"' -> {
                        result.append("\\\"");
                    }
                    case '\\' -> {
                        result.append("\\\\");
                    }
                    case '\n' -> {
                        result.append("\\n");
                    }
                    case '\r' -> {
                        result.append("\\r");
                    }
                    case '\t' -> {
                        result.append("\\t");
                    }
                    default -> {
                        if (character < 32) {
                            result.append(String.format("\\u%04x", (int) character));
                        }
                        else {
                            result.append(character);
                        }
                    }
                }
            }

            return result.append('"').toString();
        }
        if (value instanceof Boolean) {
            return value.toString();
        }
        if (value instanceof Number number) {
            if (!Double.isFinite(number.doubleValue())) {
                throw new IllegalArgumentException("non-finite JSON number");
            }

            if (number instanceof BigDecimal decimal) {
                return decimal.toPlainString();
            }

            return number.toString();
        }
        if (value instanceof Map<?, ?> map) {
            List<String> entries = new ArrayList<>();
            for (var entry : map.entrySet()) {
                entries.add(write(entry.getKey().toString()) + ":" + write(entry.getValue()));
            }

            return "{" + String.join(",", entries) + "}";
        }
        if (value instanceof List<?> list) {
            List<String> entries = new ArrayList<>();
            for (Object entry : list) {
                entries.add(write(entry));
            }

            return "[" + String.join(",", entries) + "]";
        }

        throw new IllegalArgumentException("unsupported JSON value: " + value.getClass());
    }

    private Object value() {
        space();
        if (position == source.length()) {
            throw error("missing value");
        }

        return switch (source.charAt(position)) {
            case '{' -> {
                yield object();
            }
            case '[' -> {
                yield array();
            }
            case '"' -> {
                yield string();
            }
            case 't' -> {
                yield literal("true", true);
            }
            case 'f' -> {
                yield literal("false", false);
            }
            case 'n' -> {
                yield literal("null", null);
            }
            default -> {
                yield number();
            }
        };
    }

    private Map<String, Object> object() {
        position++;
        Map<String, Object> result = new LinkedHashMap<>();
        if (take('}')) {
            return result;
        }

        do {
            space();
            String key = string();
            expect(':');
            if (result.containsKey(key)) {
                throw error("duplicate key " + key);
            }

            result.put(key, value());
        } while (take(','));

        expect('}');
        return result;
    }

    private List<Object> array() {
        position++;
        List<Object> result = new ArrayList<>();
        if (take(']')) {
            return result;
        }

        do {
            result.add(value());
        } while (take(','));

        expect(']');
        return result;
    }

    private String string() {
        expect('"');
        StringBuilder result = new StringBuilder();
        while (position < source.length()) {
            char character = source.charAt(position++);
            if (character == '"') {
                return result.toString();
            }
            if (character < 32) {
                throw error("unescaped control character");
            }
            if (character != '\\') {
                result.append(character);
                continue;
            }
            if (position == source.length()) {
                throw error("incomplete escape");
            }

            char escaped = source.charAt(position++);
            switch (escaped) {
                case '"', '\\', '/' -> {
                    result.append(escaped);
                }
                case 'b' -> {
                    result.append('\b');
                }
                case 'f' -> {
                    result.append('\f');
                }
                case 'n' -> {
                    result.append('\n');
                }
                case 'r' -> {
                    result.append('\r');
                }
                case 't' -> {
                    result.append('\t');
                }
                case 'u' -> {
                    if (position + 4 > source.length()) {
                        throw error("incomplete unicode escape");
                    }

                    try {
                        result.append((char) Integer.parseInt(source.substring(position, position + 4), 16));
                    }
                    catch (NumberFormatException invalid) {
                        throw error("invalid unicode escape");
                    }

                    position += 4;
                }
                default -> {
                    throw error("unknown escape");
                }
            }
        }

        throw error("unterminated string");
    }

    private Object literal(String text, Object value) {
        if (!source.startsWith(text, position)) {
            throw error("invalid literal");
        }

        position += text.length();
        return value;
    }

    private BigDecimal number() {
        int start = position;
        while (position < source.length() && isNumberCharacter(source.charAt(position))) {
            position++;
        }

        String token = source.substring(start, position);
        if (!token.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")) {
            throw error("invalid number");
        }

        return new BigDecimal(token).stripTrailingZeros();
    }

    private static boolean isNumberCharacter(char character) {
        return (character >= '0' && character <= '9') || "-+.eE".indexOf(character) >= 0;
    }

    private boolean take(char character) {
        space();
        if (position < source.length() && source.charAt(position) == character) {
            position++;
            return true;
        }

        return false;
    }

    private void expect(char character) {
        if (!take(character)) {
            throw error("expected " + character);
        }
    }

    private void space() {
        while (position < source.length() && " \t\r\n".indexOf(source.charAt(position)) >= 0) {
            position++;
        }
    }

    private IllegalArgumentException error(String message) {
        return new IllegalArgumentException(message + " at JSON offset " + position);
    }
}
