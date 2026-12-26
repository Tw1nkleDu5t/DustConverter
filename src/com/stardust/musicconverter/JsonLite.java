package com.stardust.musicconverter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal dependency-free JSON parser for NCM metadata. */
final class JsonLite {
    private final String s;
    private int p;

    private JsonLite(String s) { this.s = s; }

    static Object parse(String text) throws Exception {
        JsonLite j = new JsonLite(text);
        j.ws();
        Object v = j.value();
        j.ws();
        if (j.p != j.s.length()) throw new Exception("Trailing JSON content");
        return v;
    }

    static Map<String, Object> object(String text) throws Exception {
        Object o = parse(text);
        if (!(o instanceof Map)) throw new Exception("Expected JSON object");
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) o;
        return m;
    }

    private void ws() {
        while (p < s.length() && Character.isWhitespace(s.charAt(p))) p++;
    }

    private boolean eat(char c) {
        ws();
        if (p < s.length() && s.charAt(p) == c) { p++; return true; }
        return false;
    }

    private void expect(char c) throws Exception {
        if (!eat(c)) throw new Exception("Expected '" + c + "' at " + p);
    }

    private Object value() throws Exception {
        ws();
        if (p >= s.length()) throw new Exception("Unexpected end of JSON");
        char c = s.charAt(p);
        if (c == '{') return objectValue();
        if (c == '[') return arrayValue();
        if (c == '"') return stringValue();
        if (c == 't' && s.startsWith("true", p)) { p += 4; return Boolean.TRUE; }
        if (c == 'f' && s.startsWith("false", p)) { p += 5; return Boolean.FALSE; }
        if (c == 'n' && s.startsWith("null", p)) { p += 4; return null; }
        return numberValue();
    }

    private Map<String, Object> objectValue() throws Exception {
        expect('{');
        Map<String, Object> m = new LinkedHashMap<>();
        if (eat('}')) return m;
        do {
            String key = stringValue();
            expect(':');
            m.put(key, value());
        } while (eat(','));
        expect('}');
        return m;
    }

    private List<Object> arrayValue() throws Exception {
        expect('[');
        List<Object> a = new ArrayList<>();
        if (eat(']')) return a;
        do {
            int before = p;
            try {
                a.add(value());
            } catch (Exception bad) {
                // One malformed element must not cost us the whole document: resynchronize
                // at the next separator instead of discarding every sibling entry.
                p = before;
                skipValue();
            }
        } while (eat(','));
        expect(']');
        return a;
    }

    /** Tolerant skip of one JSON value, used to recover from a malformed array element. */
    private void skipValue() throws Exception {
        ws();
        if (p >= s.length()) throw new Exception("Unexpected end of JSON");
        char c = s.charAt(p);
        if (c == '"') { skipString(); return; }
        if (c == '{' || c == '[') {
            int depth = 0;
            boolean inStr = false, esc = false;
            while (p < s.length()) {
                char ch = s.charAt(p++);
                if (inStr) {
                    if (esc) esc = false;
                    else if (ch == '\\') esc = true;
                    else if (ch == '"') inStr = false;
                } else if (ch == '"') inStr = true;
                else if (ch == '{' || ch == '[') depth++;
                else if (ch == '}' || ch == ']') { if (--depth == 0) return; }
            }
            throw new Exception("Unterminated JSON container");
        }
        while (p < s.length() && ",]}".indexOf(s.charAt(p)) < 0
                && !Character.isWhitespace(s.charAt(p))) p++;
    }

    private void skipString() {
        p++;                       // opening quote
        boolean esc = false;
        while (p < s.length()) {
            char ch = s.charAt(p++);
            if (esc) esc = false;
            else if (ch == '\\') esc = true;
            else if (ch == '"') return;
        }
    }

    private String stringValue() throws Exception {
        expect('"');
        StringBuilder b = new StringBuilder();
        while (p < s.length()) {
            char c = s.charAt(p++);
            if (c == '"') return b.toString();
            if (c == '\\') {
                if (p >= s.length()) break;
                char e = s.charAt(p++);
                switch (e) {
                    case '"': b.append('"'); break;
                    case '\\': b.append('\\'); break;
                    case '/': b.append('/'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case 'n': b.append('\n'); break;
                    case 'r': b.append('\r'); break;
                    case 't': b.append('\t'); break;
                    case 'u':
                        if (p + 4 > s.length()) throw new Exception("Bad unicode escape");
                        b.append((char) Integer.parseInt(s.substring(p, p + 4), 16));
                        p += 4;
                        break;
                    default: throw new Exception("Bad escape: " + e);
                }
            } else {
                b.append(c);
            }
        }
        throw new Exception("Unterminated JSON string");
    }

    private Object numberValue() throws Exception {
        int start = p;
        while (p < s.length() && "+-0123456789.eE".indexOf(s.charAt(p)) >= 0) p++;
        if (start == p) throw new Exception("Bad JSON number at " + p);
        String t = s.substring(start, p);
        if (t.indexOf('.') >= 0 || t.indexOf('e') >= 0 || t.indexOf('E') >= 0)
            return Double.valueOf(t);
        return Long.valueOf(t);
    }

    static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof String ? (String) v : "";
    }

    static long num(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        return 0;
    }
}
