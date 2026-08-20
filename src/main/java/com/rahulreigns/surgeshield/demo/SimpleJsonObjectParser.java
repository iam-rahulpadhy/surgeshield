package com.rahulreigns.surgeshield.demo;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Minimal, allocation-bounded parser for flat JSON request objects used by the Demo HTTP API.
 *
 * <p>Rejects nested objects/arrays, unescaped control characters, duplicate keys, and trailing tokens.
 */
final class SimpleJsonObjectParser {
    private final String input;
    private int pos;

    private SimpleJsonObjectParser(String input) {
        this.input = input;
    }

    static Map<String, Object> parseObject(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("Request body must be a JSON object");
        }
        SimpleJsonObjectParser parser = new SimpleJsonObjectParser(json);
        Map<String, Object> map = parser.readObject();
        parser.skipWhitespace();
        if (parser.pos != parser.input.length()) {
            throw new IllegalArgumentException("Unexpected trailing characters in JSON body");
        }
        return map;
    }

    private Map<String, Object> readObject() {
        skipWhitespace();
        expect('{');
        Map<String, Object> map = new LinkedHashMap<>();
        skipWhitespace();
        if (peek('}')) {
            pos++;
            return map;
        }
        while (true) {
            skipWhitespace();
            String key = readString();
            if (map.containsKey(key)) {
                throw new IllegalArgumentException("Duplicate JSON field: " + key);
            }
            skipWhitespace();
            expect(':');
            skipWhitespace();
            Object value = readScalar();
            map.put(key, value);
            skipWhitespace();
            if (peek(',')) {
                pos++;
                continue;
            }
            if (peek('}')) {
                pos++;
                break;
            }
            throw new IllegalArgumentException("Expected ',' or '}' at position " + pos);
        }
        return map;
    }

    private Object readScalar() {
        if (pos >= input.length()) {
            throw new IllegalArgumentException("Unexpected end of JSON");
        }
        char ch = input.charAt(pos);
        if (ch == '"') {
            return readString();
        }
        if (ch == '{' || ch == '[') {
            throw new IllegalArgumentException("Nested objects or arrays are not supported");
        }
        if (ch == 't' && input.startsWith("true", pos)) {
            pos += 4;
            return Boolean.TRUE;
        }
        if (ch == 'f' && input.startsWith("false", pos)) {
            pos += 5;
            return Boolean.FALSE;
        }
        if (ch == 'n' && input.startsWith("null", pos)) {
            pos += 4;
            return null;
        }
        return readNumber();
    }

    private Number readNumber() {
        int start = pos;
        if (peek('-')) {
            pos++;
        }
        int digitsStart = pos;
        while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
            pos++;
        }
        if (pos == digitsStart) {
            throw new IllegalArgumentException("Invalid number at position " + start);
        }
        boolean isFloat = false;
        if (pos < input.length() && input.charAt(pos) == '.') {
            isFloat = true;
            pos++;
            int fracStart = pos;
            while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                pos++;
            }
            if (pos == fracStart) {
                throw new IllegalArgumentException("Invalid decimal fraction at position " + start);
            }
        }
        String token = input.substring(start, pos);
        try {
            if (isFloat) {
                return Double.parseDouble(token);
            }
            return Long.parseLong(token);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Numeric literal out of range: " + token, e);
        }
    }

    private String readString() {
        expect('"');
        StringBuilder sb = new StringBuilder();
        while (pos < input.length()) {
            char ch = input.charAt(pos++);
            if (ch == '"') {
                return sb.toString();
            }
            if (ch < 0x20) {
                throw new IllegalArgumentException("Unescaped control character in JSON string");
            }
            if (ch == '\\') {
                if (pos >= input.length()) {
                    throw new IllegalArgumentException("Unterminated escape sequence");
                }
                char esc = input.charAt(pos++);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (pos + 4 > input.length()) {
                            throw new IllegalArgumentException("Invalid unicode escape");
                        }
                        int code = Integer.parseInt(input.substring(pos, pos + 4), 16);
                        sb.append((char) code);
                        pos += 4;
                    }
                    default -> throw new IllegalArgumentException("Unsupported escape sequence: \\" + esc);
                }
            } else {
                sb.append(ch);
            }
        }
        throw new IllegalArgumentException("Unterminated JSON string");
    }

    private void skipWhitespace() {
        while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) {
            pos++;
        }
    }

    private boolean peek(char expected) {
        return pos < input.length() && input.charAt(pos) == expected;
    }

    private void expect(char expected) {
        if (pos >= input.length() || input.charAt(pos) != expected) {
            throw new IllegalArgumentException("Expected '" + expected + "' at position " + pos);
        }
        pos++;
    }
}
