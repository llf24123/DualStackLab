package com.dualstack.lab;

import java.io.IOException;

/** Only JSON whitespace is rewritten. Never round a number, decode an escape or merge object members. */
final class JsonLayout {
    private final String source;
    private final boolean pretty;
    private final StringBuilder out = new StringBuilder();
    private int pos;

    static String format(String source, boolean pretty) throws IOException {
        JsonLayout parser = new JsonLayout(source, pretty);
        parser.space();
        if (!parser.at('{') && !parser.at('[')) throw new IOException("内容不是 JSON 对象或数组");
        parser.value(0);
        parser.space();
        if (parser.pos != source.length()) throw parser.invalid();
        return parser.out.toString();
    }
    private JsonLayout(String source, boolean pretty) { this.source = source; this.pretty = pretty; }
    private boolean at(char c) { return pos < source.length() && source.charAt(pos) == c; }
    private boolean take(char c) { if (!at(c)) return false; pos++; return true; }
    private void space() {
        while (pos < source.length() && " \n\r\t".indexOf(source.charAt(pos)) >= 0) pos++;
    }
    private void line(int depth) throws IOException {
        if (!pretty) return;
        // Bound the expansion of deeply nested, densely packed arrays.
        if (out.length() + depth * 2L > source.length() * 8L + 1024 * 1024)
            throw new IOException("缩进后的内容过大，未修改原文");
        out.append('\n');
        for (int i = 0; i < depth; i++) out.append("  ");
    }
    private void value(int depth) throws IOException {
        if (depth > 192) throw new IOException("JSON 嵌套层级过深，未修改原文");
        if (at('{') || at('[')) {
            boolean object = at('{');
            char end = object ? '}' : ']';
            out.append(source.charAt(pos++));
            space();
            if (take(end)) { out.append(end); return; }
            for (;;) {
                line(depth + 1);
                if (object) {
                    string(); space();
                    if (!take(':')) throw invalid();
                    out.append(pretty ? ": " : ":"); space();
                }
                value(depth + 1); space();
                if (take(end)) { line(depth); out.append(end); return; }
                if (!take(',')) throw invalid();
                out.append(','); space();
            }
        }
        if (at('"')) { string(); return; }
        for (String literal : LITERALS) if (source.startsWith(literal, pos)) {
            pos += literal.length(); out.append(literal); return;
        }
        int start = pos;
        take('-');
        if (!take('0')) digits();
        if (take('.')) digits();
        if (take('e') || take('E')) {
            if (!take('+')) take('-');
            digits();
        }
        out.append(source, start, pos);
    }
    private static final String[] LITERALS = {"true", "false", "null"};
    private void digits() throws IOException {
        int start = pos;
        while (pos < source.length() && source.charAt(pos) >= '0' && source.charAt(pos) <= '9') pos++;
        if (start == pos) throw invalid();
    }
    private void string() throws IOException {
        int start = pos;
        if (!take('"')) throw invalid();
        while (pos < source.length()) {
            char c = source.charAt(pos++);
            if (c == '"') { out.append(source, start, pos); return; }
            if (c < 32) throw invalid();
            if (c != '\\') continue;
            if (take('u')) {
                for (int i = 0; i < 4; i++) {
                    if (pos >= source.length() || "0123456789abcdefABCDEF".indexOf(source.charAt(pos)) < 0) throw invalid();
                    pos++;
                }
            } else if (pos >= source.length() || "\"\\/bfnrt".indexOf(source.charAt(pos++)) < 0) throw invalid();
        }
        throw invalid();
    }
    private IOException invalid() {
        int line = 1, col = 1;
        for (int i = 0; i < pos; i++) {
            if (source.charAt(i) == '\n') { line++; col = 1; } else col++;
        }
        return new IOException("JSON 格式有误，第 " + line + " 行第 " + col + " 列附近，未修改原文");
    }
}
