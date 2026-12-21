/*
 * Copyright 2026 Andrew Lee
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.search5.hg4j.internal.common;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Translator from Python byte-string regular expressions to {@link Pattern}.
 *
 * <p>The syntax is that of Python bytes patterns, and characters are 0 to 255 (bytes viewed as ISO-8859-1). The expression is
 * rewritten into a Java regular expression, closing the places where Java behaves differently: a line end is a single
 * {@code \n}; {@code \w}, {@code \d}, {@code \s}, {@code \b}, and case-insensitive matching are ASCII only; {@code \Z} matches
 * only at the end; named groups follow Python's rules. A look-behind of variable width, nested repetition, and an unknown
 * escape are errors. The conditional group {@code (?(1)a|b)} is not supported and is an error.
 *
 * @apiNote Matching is bounded: see {@link #DEFAULT_STEP_LIMIT} and {@code MAX_PATTERN_CHARS}. Exceeding a limit raises an
 *     {@link HgInputException} of kind {@code RESOURCE}; a malformed expression raises {@code INVALID_PATTERN}.
 * @implNote Recursive-descent parser with the levels alternation, sequence, repetition, atom. Each level returns the minimum
 *     and maximum width of what it parsed, which is how look-behind width is checked. The Java {@code MULTILINE} flag is never
 *     used, because {@code ^} and {@code $} are emitted by hand according to the {@code m} flag.
 */
public final class PyRegex {
    /** Longest accepted pattern text in characters. */
    static final int MAX_PATTERN_CHARS = 1 << 16;
    /**
     * Deepest accepted group nesting. Mercurial 7.2 accepts 200 levels and fails with an exception at 500; this class refuses
     * at 256 so that translation never depends on the thread stack.
     */
    static final int MAX_NESTING = 256;
    private static final int UNBOUNDED = -1;

    private final String src;
    private int pos;
    private int groupCount;
    private final Map<String, Integer> names = new HashMap<>();
    private final List<Integer> openGroups = new ArrayList<>();
    private int nesting;
    private final StringBuilder out = new StringBuilder();

    private boolean flagI;
    private boolean flagM;
    private boolean flagS;
    private boolean flagX;

    private PyRegex(String src) {
        this.src = src;
    }

    /**
     * Compiles a Python byte-string regular expression.
     *
     * @param pattern expression text; every character must be at most U+00FF
     * @throws HgInputException with kind {@code RESOURCE} if the text is longer than {@code MAX_PATTERN_CHARS}; with kind
     *     {@code INVALID_PATTERN} for any syntax error, a character above U+00FF, or a pattern Java cannot compile
     * @return the compiled pattern
     */
    public static Pattern compile(String pattern) {
        if (pattern.length() > MAX_PATTERN_CHARS) {
            throw new HgInputException(HgInputException.Kind.RESOURCE, "pattern too long");
        }
        for (int i = 0; i < pattern.length(); i++) {
            if (pattern.charAt(i) > 0xff) {
                throw HgInputException.invalid("invalid pattern (re): character above U+00FF");
            }
        }
        PyRegex t = new PyRegex(pattern);
        String java;
        try {
            java = t.translate();
        } catch (HgInputException e) {
            throw e;
        } catch (RuntimeException | StackOverflowError e) {
            throw HgInputException.invalid("invalid pattern (re)");
        }
        try {
            return Pattern.compile(java, Pattern.UNIX_LINES);
        } catch (PatternSyntaxException | StackOverflowError e) {
            throw HgInputException.invalid("invalid pattern (re)");
        }
    }

    private static HgInputException err(String why) {
        return HgInputException.invalid("invalid pattern (re): " + why);
    }

    private record Part(int min, int max) {}

    private String translate() {
        // global flags at the start of the pattern
        while (src.startsWith("(?", pos) && isGlobalFlagGroupAt(pos)) {
            int close = src.indexOf(')', pos);
            applyFlags(src.substring(pos + 2, close), true);
            pos = close + 1;
        }
        Part p = parseAlt(false);
        if (pos < src.length()) {
            throw err("unbalanced parenthesis");
        }
        StringBuilder head = new StringBuilder();
        if (flagI) {
            head.append("(?i)");
        }
        if (flagS) {
            head.append("(?s)");
        }
        // ^ and $ are emitted by hand according to the m flag, so Java's MULTILINE is not used
        if (p.min() < 0) {
            throw err("internal");
        }
        return head + out.toString();
    }

    private boolean isGlobalFlagGroupAt(int at) {
        int i = at + 2;
        int n = src.length();
        int start = i;
        while (i < n && "aiLmsux".indexOf(src.charAt(i)) >= 0) {
            i++;
        }
        return i > start && i < n && src.charAt(i) == ')';
    }

    /** Applies the flags of a global group, or the "on" part of a scoped group. */
    private void applyFlags(String flags, boolean global) {
        for (int i = 0; i < flags.length(); i++) {
            switch (flags.charAt(i)) {
                case 'i' -> flagI = true;
                case 'm' -> flagM = true;
                case 's' -> flagS = true;
                case 'x' -> flagX = true;
                case 'u' -> throw err("bad inline flags: cannot use 'u' flag with a bytes pattern");
                default -> { /* a, L: no effect on byte patterns */ }
            }
        }
        if (!global) {
            throw new IllegalStateException();
        }
    }

    // ---- parsing: alternation > sequence > repetition > atom ----

    private Part parseAlt(boolean inLookbehind) {
        if (++nesting > MAX_NESTING) {
            throw err("nesting too deep");
        }
        try {
            return parseAltBody(inLookbehind);
        } finally {
            nesting--;
        }
    }

    private Part parseAltBody(boolean inLookbehind) {
        int minAll = Integer.MAX_VALUE;
        int maxAll = 0;
        boolean unbounded = false;
        while (true) {
            Part s = parseSeq();
            minAll = Math.min(minAll, s.min());
            if (s.max() == UNBOUNDED) {
                unbounded = true;
            } else {
                maxAll = Math.max(maxAll, s.max());
            }
            if (pos < src.length() && src.charAt(pos) == '|') {
                pos++;
                out.append('|');
                continue;
            }
            break;
        }
        if (inLookbehind && (unbounded || minAll != maxAll)) {
            throw err("look-behind requires fixed-width pattern");
        }
        return new Part(minAll, unbounded ? UNBOUNDED : maxAll);
    }

    private Part parseSeq() {
        int min = 0;
        int max = 0;
        boolean first = true;
        while (pos < src.length()) {
            skipVerbose();
            if (pos >= src.length()) {
                break;
            }
            char c = src.charAt(pos);
            if (c == '|' || c == ')') {
                break;
            }
            int atomStart = out.length();
            Atom a = parseAtom(first);
            if (a == null) {
                continue; // flag group or comment
            }
            first = false;
            Part rep = parseRepeat(a, atomStart);
            min += rep.min();
            if (max != UNBOUNDED) {
                max = rep.max() == UNBOUNDED ? UNBOUNDED : max + rep.max();
            }
        }
        return new Part(min, max);
    }

    private void skipVerbose() {
        if (!flagX) {
            return;
        }
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == 0x0b) {
                pos++;
            } else if (c == '#') {
                while (pos < src.length() && src.charAt(pos) != '\n') {
                    pos++;
                }
            } else {
                break;
            }
        }
    }

    /** One atom: its width and whether it can be repeated. */
    private record Atom(int min, int max, boolean repeatable) {}

    private Part parseRepeat(Atom a, int atomStart) {
        skipVerbose();
        if (pos >= src.length()) {
            return new Part(a.min(), a.max());
        }
        char c = src.charAt(pos);
        int lo;
        int hi;
        if (c == '*') {
            lo = 0;
            hi = UNBOUNDED;
            pos++;
        } else if (c == '+') {
            lo = 1;
            hi = UNBOUNDED;
            pos++;
        } else if (c == '?') {
            lo = 0;
            hi = 1;
            pos++;
        } else if (c == '{') {
            int[] r = tryBraces();
            if (r == null) {
                return new Part(a.min(), a.max());
            }
            lo = r[0];
            hi = r[1];
        } else {
            return new Part(a.min(), a.max());
        }
        if (!a.repeatable()) {
            throw err("nothing to repeat");
        }
        if (hi != UNBOUNDED && hi < lo) {
            throw err("min repeat greater than max repeat");
        }
        String body = out.substring(atomStart);
        out.setLength(atomStart);
        out.append("(?:").append(body).append(')');
        out.append(lo == 0 && hi == UNBOUNDED ? "*" : lo == 1 && hi == UNBOUNDED ? "+" : lo == 0 && hi == 1 ? "?"
            : hi == UNBOUNDED ? "{" + lo + ",}" : lo == hi ? "{" + lo + "}" : "{" + lo + "," + hi + "}");
        if (pos < src.length() && (src.charAt(pos) == '?' || src.charAt(pos) == '+')) {
            out.append(src.charAt(pos));
            pos++;
        }
        skipVerbose();
        if (pos < src.length()) {
            char d = src.charAt(pos);
            if (d == '*' || d == '+' || d == '?' || (d == '{' && bracesAhead())) {
                throw err("multiple repeat");
            }
        }
        int pmin = a.min() * lo;
        int pmax = hi == UNBOUNDED ? (a.max() == 0 ? 0 : UNBOUNDED) : (a.max() == UNBOUNDED ? UNBOUNDED : a.max() * hi);
        return new Part(pmin, pmax);
    }

    private boolean bracesAhead() {
        int save = pos;
        int[] r = tryBraces();
        pos = save;
        return r != null;
    }

    /** If the text is of the form {@code {m,n}}, reads it and returns {lo, hi}; otherwise leaves the position unchanged and returns {@code null} (the brace is then a literal). */
    private int[] tryBraces() {
        int i = pos + 1;
        int n = src.length();
        if (i < n && src.charAt(i) == '}') {
            return null;
        }
        long lo = 0;
        long hi;
        int ds = i;
        while (i < n && isDigit(src.charAt(i))) {
            i++;
        }
        String loS = src.substring(ds, i);
        String hiS;
        if (i < n && src.charAt(i) == ',') {
            i++;
            int hs = i;
            while (i < n && isDigit(src.charAt(i))) {
                i++;
            }
            hiS = src.substring(hs, i);
        } else {
            hiS = loS;
        }
        if (i >= n || src.charAt(i) != '}') {
            return null;
        }
        i++;
        try {
            lo = loS.isEmpty() ? 0 : Long.parseLong(loS);
            hi = hiS.isEmpty() ? UNBOUNDED : Long.parseLong(hiS);
        } catch (NumberFormatException e) {
            throw err("the repetition number is too large");
        }
        if (lo > Integer.MAX_VALUE - 1 || hi > Integer.MAX_VALUE - 1) {
            throw err("the repetition number is too large");
        }
        pos = i;
        return new int[] {(int) lo, (int) hi};
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /** Renders one character as a Java hex escape ({@code \\xHH}), which removes any special meaning it has in a regular expression. */
    static String lit(int c) {
        return String.format("\\x%02x", c);
    }

    private Atom parseAtom(boolean first) {
        char c = src.charAt(pos);
        switch (c) {
            case '(':
                return parseGroup(first);
            case '[':
                return parseClass();
            case '.':
                pos++;
                out.append('.');
                return new Atom(1, 1, true);
            case '^':
                pos++;
                out.append(flagM ? "(?<![^\\n])" : "\\A");
                return new Atom(0, 0, false);
            case '$':
                pos++;
                out.append(flagM ? "(?=\\n|\\z)" : "(?=\\n?\\z)");
                return new Atom(0, 0, false);
            case '*', '+', '?':
                throw err("nothing to repeat");
            case '{': {
                int save = pos;
                int[] r = tryBraces();
                if (r != null) {
                    pos = save;
                    throw err("nothing to repeat");
                }
                pos++;
                out.append(lit('{'));
                return new Atom(1, 1, true);
            }
            case '\\':
                return parseEscape();
            default:
                pos++;
                out.append(lit(c));
                return new Atom(1, 1, true);
        }
    }

    private Atom parseEscape() {
        pos++;
        if (pos >= src.length()) {
            throw err("bad escape (end of pattern)");
        }
        char c = src.charAt(pos++);
        switch (c) {
            case 'A':
                out.append("\\A");
                return new Atom(0, 0, false);
            case 'Z':
                out.append("\\z");
                return new Atom(0, 0, false);
            case 'b':
                out.append("\\b");
                return new Atom(0, 0, false);
            case 'B':
                out.append("\\B");
                return new Atom(0, 0, false);
            case 'd', 'D', 's', 'S', 'w', 'W':
                out.append('\\').append(c);
                return new Atom(1, 1, true);
            default:
                break;
        }
        if (c >= '1' && c <= '9') {
            return digitEscape(c);
        }
        int ch = simpleEscape(c);
        out.append(lit(ch));
        return new Atom(1, 1, true);
    }

    private Atom digitEscape(char first) {
        int n = src.length();
        if (pos < n && isDigit(src.charAt(pos))) {
            char second = src.charAt(pos);
            if (isOct(first) && isOct(second) && pos + 1 < n && isOct(src.charAt(pos + 1))) {
                int v = Integer.parseInt("" + first + second + src.charAt(pos + 1), 8);
                if (v > 0xff) {
                    throw err("octal escape value outside of range 0-0o377");
                }
                pos += 2;
                out.append(lit(v));
                return new Atom(1, 1, true);
            }
            pos++;
            return groupRef(Integer.parseInt("" + first + second));
        }
        return groupRef(first - '0');
    }

    private Atom groupRef(int num) {
        if (num > groupCount || openGroups.contains(num)) {
            throw err(num > groupCount ? "invalid group reference " + num : "cannot refer to an open group");
        }
        out.append("(?:\\").append(num).append(')');
        return new Atom(0, UNBOUNDED, true);
    }

    private static boolean isOct(char c) {
        return c >= '0' && c <= '7';
    }

    /** Reads an escape that stands for one character (the same inside a class); {@code c} is the already-read character after the backslash. */
    private int simpleEscape(char c) {
        switch (c) {
            case 'a':
                return 7;
            case 'f':
                return 12;
            case 'n':
                return 10;
            case 'r':
                return 13;
            case 't':
                return 9;
            case 'v':
                return 11;
            case '\\':
                return '\\';
            case 'x': {
                if (pos + 2 > src.length() || !isHex(src.charAt(pos)) || !isHex(src.charAt(pos + 1))) {
                    throw err("incomplete escape \\x");
                }
                int v = Integer.parseInt(src.substring(pos, pos + 2), 16);
                pos += 2;
                return v;
            }
            case '0': {
                int v = 0;
                int cnt = 0;
                while (cnt < 2 && pos < src.length() && isOct(src.charAt(pos))) {
                    v = v * 8 + (src.charAt(pos) - '0');
                    pos++;
                    cnt++;
                }
                return v;
            }
            default:
                if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || isDigit(c)) {
                    throw err("bad escape \\" + c);
                }
                return c;
        }
    }

    private static boolean isHex(char c) {
        return isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private Atom parseClass() {
        pos++; // [
        StringBuilder cls = new StringBuilder("[");
        if (pos < src.length() && src.charAt(pos) == '^') {
            cls.append('^');
            pos++;
        }
        boolean firstItem = true;
        while (true) {
            if (pos >= src.length()) {
                throw err("unterminated character set");
            }
            char c = src.charAt(pos);
            if (c == ']' && !firstItem) {
                pos++;
                break;
            }
            firstItem = false;
            Object lo = classItem();
            if (pos + 1 < src.length() && src.charAt(pos) == '-' && src.charAt(pos + 1) != ']') {
                pos++;
                Object hi = classItem();
                if (!(lo instanceof Integer l) || !(hi instanceof Integer h)) {
                    throw err("bad character range");
                }
                if (l > h) {
                    throw err("bad character range");
                }
                cls.append(lit(l)).append('-').append(lit(h));
            } else if (lo instanceof Integer l) {
                cls.append(lit(l));
            } else {
                cls.append(lo);
            }
        }
        cls.append(']');
        out.append(cls);
        return new Atom(1, 1, true);
    }

    /** One item of a class: a character ({@code Integer}) or a set escape such as {@code \d} ({@code String}). */
    private Object classItem() {
        char c = src.charAt(pos++);
        if (c != '\\') {
            return (int) c;
        }
        if (pos >= src.length()) {
            throw err("bad escape (end of pattern)");
        }
        char e = src.charAt(pos++);
        switch (e) {
            case 'd', 'D', 's', 'S', 'w', 'W':
                return "\\" + e;
            case 'b':
                return 8;
            case 'A', 'Z', 'B':
                throw err("bad escape \\" + e);
            default:
                if (e >= '1' && e <= '9') {
                    if (pos + 1 < src.length() && isOct(e) && isOct(src.charAt(pos)) && isOct(src.charAt(pos + 1))) {
                        int v = Integer.parseInt("" + e + src.charAt(pos) + src.charAt(pos + 1), 8);
                        if (v > 0xff) {
                            throw err("octal escape value outside of range 0-0o377");
                        }
                        pos += 2;
                        return v;
                    }
                    throw err("bad escape \\" + e);
                }
                return simpleEscape(e);
        }
    }

    private Atom parseGroup(boolean first) {
        int open = pos;
        pos++; // (
        if (pos < src.length() && src.charAt(pos) == '?') {
            return parseSpecialGroup(open, first);
        }
        int num = ++groupCount;
        openGroups.add(num);
        out.append('(');
        Part p = parseAlt(false);
        closeParen();
        openGroups.remove((Integer) num);
        out.append(')');
        return new Atom(p.min(), p.max(), true);
    }

    private void closeParen() {
        if (pos >= src.length() || src.charAt(pos) != ')') {
            throw err("missing ), unterminated subpattern");
        }
        pos++;
    }

    private Atom parseSpecialGroup(int open, boolean first) {
        pos++; // ?
        if (pos >= src.length()) {
            throw err("unexpected end of pattern");
        }
        char k = src.charAt(pos++);
        switch (k) {
            case ':': {
                out.append("(?:");
                Part p = parseAlt(false);
                closeParen();
                out.append(')');
                return new Atom(p.min(), p.max(), true);
            }
            case '>': {
                out.append("(?>");
                Part p = parseAlt(false);
                closeParen();
                out.append(')');
                return new Atom(p.min(), p.max(), true);
            }
            case '#': {
                int close = src.indexOf(')', pos);
                if (close < 0) {
                    throw err("missing ), unterminated comment");
                }
                pos = close + 1;
                return null;
            }
            case '=', '!': {
                out.append("(?").append(k);
                parseAlt(false);
                closeParen();
                out.append(')');
                return new Atom(0, 0, true);
            }
            case '<': {
                if (pos >= src.length() || (src.charAt(pos) != '=' && src.charAt(pos) != '!')) {
                    throw err("unknown extension ?<" + (pos < src.length() ? src.charAt(pos) : ' '));
                }
                char kind = src.charAt(pos++);
                out.append("(?<").append(kind);
                parseAlt(true);
                closeParen();
                out.append(')');
                return new Atom(0, 0, true);
            }
            case 'P': {
                if (pos >= src.length()) {
                    throw err("unexpected end of pattern");
                }
                char q = src.charAt(pos++);
                if (q == '<') {
                    String name = readName('>');
                    if (names.containsKey(name)) {
                        throw err("redefinition of group name '" + name + "'");
                    }
                    int num = ++groupCount;
                    names.put(name, num);
                    openGroups.add(num);
                    out.append('(');
                    Part p = parseAlt(false);
                    closeParen();
                    openGroups.remove((Integer) num);
                    out.append(')');
                    return new Atom(p.min(), p.max(), true);
                }
                if (q == '=') {
                    String name = readName(')');
                    Integer num = names.get(name);
                    if (num == null) {
                        throw err("unknown group name '" + name + "'");
                    }
                    return groupRef(num);
                }
                throw err("unknown extension ?P" + q);
            }
            default:
                pos--;
                return parseFlagGroup(first);
        }
    }

    private String readName(char terminator) {
        int end = src.indexOf(terminator, pos);
        if (end < 0) {
            throw err("missing " + terminator + ", unterminated name");
        }
        String name = src.substring(pos, end);
        if (name.isEmpty()) {
            throw err("missing group name");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (i > 0 && isDigit(c));
            if (!ok) {
                throw err("bad character in group name '" + name + "'");
            }
        }
        pos = end + 1;
        return name;
    }

    /** Handles a scoped flag group {@code (?ims-x:...)}; a global flag group such as {@code (?i)} anywhere but the start is an error. */
    private Atom parseFlagGroup(boolean first) {
        int i = pos;
        int n = src.length();
        StringBuilder on = new StringBuilder();
        StringBuilder off = new StringBuilder();
        boolean neg = false;
        while (i < n && "aiLmsux-".indexOf(src.charAt(i)) >= 0) {
            char c = src.charAt(i++);
            if (c == '-') {
                if (neg) {
                    throw err("bad inline flags");
                }
                neg = true;
            } else if (neg) {
                if (c == 'a' || c == 'L' || c == 'u') {
                    throw err("bad inline flags: cannot turn off flags 'a', 'u' and 'L'");
                }
                off.append(c);
            } else {
                on.append(c);
            }
        }
        if (i >= n) {
            throw err("missing -, : or )");
        }
        char end = src.charAt(i);
        if (end == ')') {
            if (on.indexOf("u") >= 0) {
                throw err("bad inline flags: cannot use 'u' flag with a bytes pattern");
            }
            throw err("global flags not at the start of the expression");
        }
        if (end != ':') {
            throw err("unknown extension");
        }
        if (on.indexOf("u") >= 0) {
            throw err("bad inline flags: cannot use 'u' flag with a bytes pattern");
        }
        pos = i + 1;
        boolean sI = flagI;
        boolean sM = flagM;
        boolean sS = flagS;
        boolean sX = flagX;
        StringBuilder javaOn = new StringBuilder();
        StringBuilder javaOff = new StringBuilder();
        for (char c : on.toString().toCharArray()) {
            switch (c) {
                case 'i' -> {
                    flagI = true;
                    javaOn.append('i');
                }
                case 's' -> {
                    flagS = true;
                    javaOn.append('s');
                }
                case 'm' -> flagM = true;
                case 'x' -> flagX = true;
                default -> { /* a, L */ }
            }
        }
        for (char c : off.toString().toCharArray()) {
            switch (c) {
                case 'i' -> {
                    flagI = false;
                    javaOff.append('i');
                }
                case 's' -> {
                    flagS = false;
                    javaOff.append('s');
                }
                case 'm' -> flagM = false;
                case 'x' -> flagX = false;
                default -> throw err("bad inline flags");
            }
        }
        out.append("(?").append(javaOn);
        if (javaOff.length() > 0) {
            out.append('-').append(javaOff);
        }
        out.append(':');
        Part p = parseAlt(false);
        closeParen();
        out.append(')');
        flagI = sI;
        flagM = sM;
        flagS = sS;
        flagX = sX;
        return new Atom(p.min(), p.max(), true);
    }

    /** Default limit of steps (characters read) in one match; exceeding it raises an {@link HgInputException} of kind {@code RESOURCE}. */
    public static final long DEFAULT_STEP_LIMIT = 100_000_000L;

    private static final class StepLimit extends RuntimeException {
        private static final long serialVersionUID = 1L;

        StepLimit() {
            super(null, null, false, false);
        }
    }

    private static final class Counted implements CharSequence {
        private final CharSequence base;
        private final long limit;
        private long steps;

        Counted(CharSequence base, long limit) {
            this.base = base;
            this.limit = limit;
        }

        @Override
        public int length() {
            return base.length();
        }

        @Override
        public char charAt(int index) {
            if (++steps > limit) {
                throw new StepLimit();
            }
            return base.charAt(index);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new Counted(base.subSequence(start, end), limit - steps);
        }

        @Override
        public String toString() {
            return base.toString();
        }
    }

    /**
     * Performs one match.
     *
     * @param pattern pattern from {@link #compile}
     * @param text text to match
     * @param atStart if true the match must start at the beginning (like Python {@code re.match}), otherwise it may start
     *     anywhere (like {@code re.search})
     * @param stepLimit largest number of characters the engine may read
     * @throws HgInputException with kind {@code RESOURCE} if the step limit is exceeded or the engine's stack overflows
     * @implNote The text is wrapped in a counting {@link CharSequence}; the step limit stops catastrophic backtracking.
     * @return {@code true} if the pattern matches
     */
    public static boolean matches(Pattern pattern, CharSequence text, boolean atStart, long stepLimit) {
        try {
            java.util.regex.Matcher m = pattern.matcher(new Counted(text, stepLimit));
            return atStart ? m.lookingAt() : m.find();
        } catch (StepLimit | StackOverflowError e) {
            throw new HgInputException(HgInputException.Kind.RESOURCE, "regular expression step limit exceeded");
        }
    }
}
