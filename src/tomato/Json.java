package tomato;

import java.util.*;

/** Minimal JSON reader and writer. */
final class Json {
    private final String s; private int i, depth;
    private Json(String s) { this.s = s; }

    static Object parse(String text) {
        Json p = new Json(text);
        Object v = p.value();
        p.ws();
        if (p.i != p.s.length()) throw new IllegalArgumentException("trailing data");
        return v;
    }
    private void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
    private char peek() { ws(); if (i >= s.length()) throw new IllegalArgumentException("unexpected end"); return s.charAt(i); }
    private void expect(char c) { if (peek() != c) throw new IllegalArgumentException("expected " + c); i++; }
    private boolean comma() { if (peek() == ',') { i++; return true; } return false; }

    private Object value() {
        char c = peek();
        if (c == '"') return string();
        if (c == '{' || c == '[') {
            if (++depth > 32) throw new IllegalArgumentException("too deep");
            i++;
            Object out;
            if (c == '{') {
                var m = new LinkedHashMap<String, Object>();
                if (peek() != '}') do { String k = string(); expect(':'); m.put(k, value()); } while (comma());
                expect('}'); out = m;
            } else {
                var l = new ArrayList<>();
                if (peek() != ']') do { l.add(value()); } while (comma());
                expect(']'); out = l;
            }
            depth--;
            return out;
        }
        int start = i;
        while (i < s.length() && ",}] \n\r\t".indexOf(s.charAt(i)) < 0) i++;
        String t = s.substring(start, i);
        if (t.equals("true")) return true;
        if (t.equals("false")) return false;
        if (t.equals("null")) return null;
        if (t.matches("-?\\d{1,18}")) return Long.parseLong(t);
        return Double.parseDouble(t);
    }
    private String string() {
        expect('"');
        var b = new StringBuilder();
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') return b.toString();
            if (c != '\\') { b.append(c); continue; }
            char e = s.charAt(i++);
            switch (e) {
                case 'n' -> b.append('\n'); case 't' -> b.append('\t'); case 'r' -> b.append('\r');
                case 'b' -> b.append('\b'); case 'f' -> b.append('\f');
                case 'u' -> { b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; }
                default -> b.append(e);
            }
        }
        throw new IllegalArgumentException("unterminated string");
    }

    static String write(Object o) {
        if (o == null) return "null";
        if (o instanceof Number || o instanceof Boolean) return o.toString();
        if (o instanceof Map<?, ?> m) {
            var j = new StringJoiner(",", "{", "}");
            m.forEach((k, v) -> j.add(write(k.toString()) + ":" + write(v)));
            return j.toString();
        }
        if (o instanceof Collection<?> c) {
            var j = new StringJoiner(",", "[", "]");
            c.forEach(v -> j.add(write(v)));
            return j.toString();
        }
        var b = new StringBuilder("\"");
        for (char c : o.toString().toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 32) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }
}
