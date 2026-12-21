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

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.HashSet;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Evaluator of the fileset language {@code set:}.
 *
 * <p>An expression is evaluated against one revision, and the result is the files of that revision that match it.
 * Operators: {@code not}/{@code !}, {@code and}/{@code &}, {@code or}/{@code |}/{@code +}, {@code -}, and parentheses. Binding is
 * strongest for {@code not}; {@code and} and {@code -} share one level and associate to the left; {@code or} binds weakest.
 * An unknown name or a syntax error is an {@link HgInputException} raised before the expression is evaluated.
 *
 * @apiNote Limits: expression nesting depth 1000; one regular expression match is limited to 10^8 steps, and exceeding it is
 *     a {@code RESOURCE} error that names only the file. {@code grep} on a file larger than 32 MiB matches over 32 MiB windows
 *     that overlap by 1 MiB, so a single match longer than 1 MiB may be missed.
 * @implNote Parsing, reduction, and the preparation pass use explicit stacks instead of recursion, so deeply nested
 *     expressions do not consume call-stack depth; a {@link StackOverflowError} during evaluation is still mapped to a
 *     {@code RESOURCE} error. Names and pattern prefixes are validated in a fixed order (see {@code Parser.prepare}); when an expression has more than one
 *     error, the one reported can differ from Mercurial 7.2, which reports a bad quoted pattern first (kept on purpose: the order
     * is a by-product of Mercurial's staged analysis, the set of rejected expressions is the same, and no data is at stake). The read buffer
 *     for {@code grep} grows only as far as the file needs, so a repository with many small files does not allocate a full
 *     window per file.
 */
public final class Filesets {
    private static final int MAX_DEPTH = 1000;
    private static final int GREP_WINDOW = 32 << 20;
    private static final int GREP_OVERLAP = 1 << 20;
    private static final int READ_BUF = 64 * 1024;

    private Filesets() {}

    /** View of the one revision an expression is evaluated against. File names are bytes. */
    public interface Revision {
        /**
         * Returns the paths of all files of this revision.
         *
         * @return the paths as bytes
         */
        List<byte[]> paths();

        /**
         * Returns the flag of the file.
         *
         * @param path path of a file of this revision
         * @return {@code ""}, {@code "x"} (executable), or {@code "l"} (symbolic link)
         */
        String flag(byte[] path);

        /**
         * Returns the size of the file content.
         *
         * @param path path of a file of this revision
         * @return size in bytes
         * @throws IOException if the size cannot be read
         */
        long size(byte[] path) throws IOException;

        /**
         * Opens the file content as a stream.
         *
         * @param path path of a file of this revision
         * @return the stream; the caller closes it
         * @throws IOException if the content cannot be read
         */
        InputStream open(byte[] path) throws IOException;

        /**
         * Returns an identifier that is equal for equal contents; used for comparisons.
         *
         * @param path path of a file of this revision
         * @return the identifier
         * @throws IOException if the content cannot be read
         */
        String contentId(byte[] path) throws IOException;

        /**
         * Returns the copy source of a file.
         *
         * @param path path of a file of this revision
         * @return the source path from the copy record of this revision, or {@code null} if there is none
         */
        byte @Nullable [] copySource(byte[] path);

        /**
         * Returns the first parent.
         *
         * @return the parent; for a revision without a parent, a revision without files
         */
        Revision parent();

        /**
         * Finds a revision by a name that denotes one revision (number, node, bookmark, tag, branch, or {@code null}).
         *
         * @param name the name
         * @return the revision
         * @throws HgInputException if none is found
         */
        Revision resolve(String name);
    }

    /**
     * Parses an expression and returns a matcher that selects the files of the revision that fit it.
     *
     * <p>Parsing and name checks happen at once; evaluation happens once, the first time the matcher is asked.
     *
     * @param expression fileset expression
     * @param revision revision to evaluate against
     * @param root repository root from which pattern files such as {@code listfile:} are read; if {@code null}, pattern files are an error
     * @return the matcher; it evaluates lazily on first use
     * @throws HgInputException for a syntax error, an unknown name, or (from the matcher) an exceeded limit
     */
    public static FileMatcher matcher(String expression, Revision revision, @Nullable Path root) {
        Parser p = new Parser(latin1(expression), root);
        Node tree = p.parseAll();
        Parser.prepare(tree, root);
        return new FileMatcher() {
            private @Nullable Set<String> result;

            @Override
            public boolean matches(byte[] path) {
                Set<String> r = result;
                if (r == null) {
                    r = evaluateTop(tree, revision, root);
                    result = r;
                }
                return r.contains(new String(path, StandardCharsets.ISO_8859_1));
            }
        };
    }

    private static Set<String> evaluateTop(Node tree, Revision revision, @Nullable Path root) {
        try {
            Ctx c = new Ctx(revision, revision.parent(), null);
            return new Eval(root).eval(tree, c);
        } catch (StackOverflowError e) {
            throw new HgInputException(HgInputException.Kind.RESOURCE, "expression too deeply nested");
        } catch (UncheckedIOException e) {
            throw new HgInputException(HgInputException.Kind.RESOURCE, "cannot read file content", e);
        }
    }

    /**
     * Term of an expression handed to another condition language that shares the grammar (the LFS tracking expression).
     * Terms come in postfix order (operands first), so evaluating them needs no call depth.
     */
    public sealed interface Term {
        /**
         * A pattern.
         *
         * @param text the pattern text, including the prefix
         * @param kind the prefix kind written as {@code kind:text} outside quotes, or {@code null} if none
         */
        record Pattern(String text, @Nullable String kind) implements Term {}

        /**
         * A predicate call.
         *
         * @param name predicate name
         * @param args one entry per argument: its text if the argument is an unprefixed word or a quoted string, otherwise {@code null}
         */
        record Call(String name, List<@Nullable String> args) implements Term {}

        /**
         * An operation.
         *
         * @param op {@code '!'} (takes the one term before it), or {@code '&'}, {@code '-'}, {@code '|'} (take the two terms before it)
         */
        record Operator(char op) implements Term {}

        /** The place after {@code kind:} where something other than text follows; the caller rejects it. */
        record NotAString() implements Term {}

        /** A comma list in expression position; the caller rejects it in the same order as an unknown name. */
        record CommaList() implements Term {}
    }

    /**
     * Parses only the grammar of an expression and returns its terms in postfix order; the meaning of patterns and
     * predicates is left to the caller. The arguments of a call are not expanded into terms.
     *
     * @param latin1Expression expression text, bytes viewed as ISO-8859-1
     * @return the terms in postfix order
     * @throws HgInputException for a syntax error, the same kind as for {@code set:}
     */
    public static List<Term> terms(String latin1Expression) {
        Node tree = new Parser(latin1Expression, null).parseAll();
        List<Term> out = new ArrayList<>();
        java.util.ArrayDeque<Object> stack = new java.util.ArrayDeque<>();
        stack.push(tree);
        while (!stack.isEmpty()) {
            Object top = stack.pop();
            if (top instanceof Term t) {
                out.add(t);
            } else if (top instanceof Not x) {
                stack.push(new Term.Operator('!'));
                stack.push(x.a());
            } else if (top instanceof Bin b) {
                stack.push(new Term.Operator(b.op()));
                stack.push(b.b());
                stack.push(b.a());
            } else if (top instanceof Pat p) {
                out.add(new Term.Pattern(p.text, p.kind));
            } else if (top instanceof ListNode) {
                out.add(new Term.CommaList());
            } else if (top instanceof BadPattern) {
                out.add(new Term.NotAString());
            } else if (top instanceof Call c) {
                List<@Nullable String> args = new ArrayList<>();
                for (Node a : c.args()) {
                    args.add(a instanceof Pat p && p.kind == null ? p.text : null);
                }
                out.add(new Term.Call(c.name(), args));
            }
        }
        return out;
    }

    private static String latin1(String text) {
        return new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
    }

    private static HgInputException err(String message) {
        return HgInputException.invalid("parse error: " + message);
    }

    // ---- syntax tree ----

    private sealed interface Node permits Pat, BadPattern, Not, Bin, ListNode, Call {}

    /** A pattern. {@code Parser.prepare} compiles only those in expression position (text in function arguments is not a pattern). */
    private static final class Pat implements Node {
        private final String text;
        /** Prefix kind written as {@code kind:text} outside quotes, otherwise {@code null}. */
        private final @Nullable String kind;
        private @Nullable FileMatcher matcher;
        /** Expression inside a quoted {@code 'set:...'} text; evaluated once more. */
        private @Nullable Node nested;

        Pat(String text, @Nullable String kind) {
            this.text = text;
            this.kind = kind;
        }

        String text() {
            return text;
        }
    }

    /** Nothing but text follows {@code kind:}. Reported when the expression positions are scanned, not as a syntax error. */
    private record BadPattern() implements Node {}

    private record Not(Node a) implements Node {}

    /** {@code op} is {@code '&'} (and, minus) or {@code '|'} (or). */
    private record Bin(char op, Node a, Node b) implements Node {}

    private record ListNode(List<Node> items) implements Node {}

    /** A predicate call. Name and argument checks and the decoding of arguments are done by {@link Parser#prepare}. */
    private static final class Call implements Node {
        private final String name;
        private final List<Node> args;
        private @Nullable Object compiled;

        Call(String name, List<Node> args, @Nullable Object compiled) {
            this.name = name;
            this.args = args;
            this.compiled = compiled;
        }

        String name() {
            return name;
        }

        List<Node> args() {
            return args;
        }

        @Nullable Object compiled() {
            return compiled;
        }
    }

    // ---- tokenizing and parsing ----

    private enum T {
        SYMBOL, STRING, LP, RP, COMMA, MINUS, NOT, AND, OR, COLON, END
    }

    /** {@code at} is the position in the expression bytes (for a quoted string, the start of its content). */
    private record Tok(T type, String text, int at) {}

    /** A syntax error that, like Mercurial, reports the offending position. */
    private static HgInputException errAt(int at, String message) {
        return HgInputException.invalid("parse error at " + at + ": " + message);
    }

    private static final class Parser {
        private final String src;
        private final @Nullable Path root;
        private final List<Tok> toks = new ArrayList<>();
        private int pos;
        private int depth;

        Parser(String src, @Nullable Path root) {
            this.src = src;
            this.root = root;
            lex();
        }

        private static boolean symbolChar(char c) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '.'
                || c == '*' || c == '{' || c == '}' || c == '[' || c == ']' || c == '?' || c == '/' || c == '\\' || c >= 0x80;
        }

        private void lex() {
            int i = 0;
            int n = src.length();
            while (i < n) {
                char c = src.charAt(i);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    i++;
                } else if (c == '(') {
                    toks.add(new Tok(T.LP, "(", i));
                    i++;
                } else if (c == ')') {
                    toks.add(new Tok(T.RP, ")", i));
                    i++;
                } else if (c == ',') {
                    toks.add(new Tok(T.COMMA, ",", i));
                    i++;
                } else if (c == '-') {
                    toks.add(new Tok(T.MINUS, "-", i));
                    i++;
                } else if (c == '!') {
                    toks.add(new Tok(T.NOT, "!", i));
                    i++;
                } else if (c == '&') {
                    toks.add(new Tok(T.AND, "&", i));
                    i++;
                } else if (c == '|' || c == '+') {
                    toks.add(new Tok(T.OR, String.valueOf(c), i));
                    i++;
                } else if (c == ':') {
                    toks.add(new Tok(T.COLON, ":", i));
                    i++;
                } else if (c == '\'' || c == '"' || (c == 'r' && i + 1 < n && (src.charAt(i + 1) == '\'' || src.charAt(i + 1) == '"'))) {
                    boolean raw = c == 'r';
                    if (raw) {
                        i++;
                    }
                    int content = i + 1;
                    FilesetStringLiteral.Result lit;
                    try {
                        lit = FilesetStringLiteral.read(src, i, raw);
                    } catch (IllegalArgumentException e) {
                        throw err(e.getMessage());
                    }
                    if (lit.end() < 0) {
                        throw errAt(content, "unterminated string");
                    }
                    i = lit.end();
                    toks.add(new Tok(T.STRING, lit.value(), content));
                } else if (symbolChar(c)) {
                    int j = i;
                    while (j < n && symbolChar(src.charAt(j))) {
                        j++;
                    }
                    String s = src.substring(i, j);
                    int at = i;
                    i = j;
                    switch (s) {
                        case "and" -> toks.add(new Tok(T.AND, s, at));
                        case "or" -> toks.add(new Tok(T.OR, s, at));
                        case "not" -> toks.add(new Tok(T.NOT, s, at));
                        default -> toks.add(new Tok(T.SYMBOL, s, at));
                    }
                } else {
                    throw errAt(i, "syntax error");
                }
            }
            toks.add(new Tok(T.END, "", n));
        }

        private Tok peek() {
            return toks.get(pos);
        }

        private Tok next() {
            return toks.get(pos++);
        }

        /**
         * One open group (the whole expression, a parenthesis, or the arguments of a function). It has one slot per binding level
         * for the left value, folded from the strongest: {@code nots} (not), {@code factor} (and, minus), {@code term} (or),
         * {@code items} (comma). A list of groups is stacked instead of the call stack, so deep nesting uses no extra stack.
         */
        private static final class Group {
            final @Nullable String function;
            @Nullable List<Node> items;
            @Nullable Node term;
            @Nullable Node factor;
            char factorOp;
            int nots;
            /** The operand being read is an expression after {@code kind:}, not text. */
            boolean notAString;

            Group(@Nullable String function) {
                this.function = function;
            }
        }

        private final java.util.ArrayDeque<Group> outer = new java.util.ArrayDeque<>();
        private Group group = new Group(null);

        /** Filled when the whole expression is closed. */
        private @Nullable Node finished;

        Node parseAll() {
            descend();
            Node value = null;
            while (finished == null) {
                value = reduce(value != null ? value : operand());
            }
            Node tree = finished;
            if (misuse != null) {
                throw err(misuse);
            }
            return tree;
        }

        /** An error reported only when there is no syntax error outside parentheses (calling a non-text, or using it as a prefix). */
        private @Nullable String misuse;

        /** One level of nesting (not, an opening parenthesis, the right side of a binary operator); undone when the value is folded. */
        private void descend() {
            if (++depth > MAX_DEPTH) {
                throw new HgInputException(HgInputException.Kind.RESOURCE, "expression too deeply nested");
            }
        }

        private void open(@Nullable String function) {
            outer.push(group);
            group = new Group(function);
            descend();
        }

        private boolean accept(T type) {
            if (peek().type() != type) {
                return false;
            }
            pos++;
            return true;
        }

        /**
         * Folds after one operand is obtained, up to the next operator. Returns {@code null} when an operator is met and the next
         * operand is needed; returns the value when the group closes and yields an operand of the enclosing group.
         */
        private @Nullable Node reduce(Node value) {
            // only an operator or a closing parenthesis may follow an operand; anything else is rejected with the text Mercurial 7.2 reports
            Tok after = peek();
            switch (after.type()) {
                case AND, MINUS, OR, COMMA, RP, END -> {
                }
                case NOT -> throw errAt(after.at(), "not an infix: " + after.text());
                case LP, COLON -> {
                    next();
                    if (misuse == null) {
                        misuse = "not a symbol";
                    }
                    if (after.type() == T.COLON) {
                        return null;
                    }
                    if (accept(T.RP)) {
                        return reduce(value);
                    }
                    open(null);
                    return null;
                }
                case SYMBOL, STRING -> throw errAt(after.at(), outer.isEmpty() ? "invalid token"
                    : "unexpected token: " + after.type().name().toLowerCase(Locale.ROOT));
            }
            Group g = group;
            Node v = value;
            if (g.notAString) {
                v = new BadPattern();
                g.notAString = false;
            }
            for (; g.nots > 0; g.nots--) {
                v = new Not(v);
                depth--;
            }
            if (g.factor != null) {
                v = new Bin(g.factorOp, g.factor, v);
                g.factor = null;
                depth--;
            }
            boolean and = peek().type() == T.AND;
            if (accept(T.AND) || accept(T.MINUS)) {
                g.factor = v;
                g.factorOp = and ? '&' : '-';
                descend();
                return null;
            }
            if (g.term != null) {
                v = new Bin('|', g.term, v);
                g.term = null;
                depth--;
            }
            if (accept(T.OR)) {
                g.term = v;
                descend();
                return null;
            }
            if (g.items != null) {
                g.items.add(v);
                depth--;
            }
            if (accept(T.COMMA)) {
                if (g.items == null) {
                    g.items = new ArrayList<>();
                    g.items.add(v);
                }
                descend();
                return null;
            }
            return close(g.items == null ? v : new ListNode(g.items));
        }

        /** Closes the current group at {@code )} or at the end. */
        private @Nullable Node close(Node body) {
            depth--;
            if (outer.isEmpty()) {
                if (peek().type() != T.END) {
                    throw errAt(peek().at(), "invalid token");
                }
                finished = body;
                return null;
            }
            String function = group.function;
            Tok closing = next();
            if (closing.type() != T.RP) {
                throw errAt(closing.at(), "unexpected token: end");
            }
            group = outer.pop();
            if (function == null) {
                return body; // a list in expression position is rejected when scanning
            }
            return new Call(function, body instanceof ListNode l ? l.items() : List.of(body), null);
        }

        private static final Set<String> KINDS = Set.of("re", "glob", "path", "filepath", "relpath", "relglob", "relre",
            "rootglob", "rootfilesin", "listfile", "listfile0", "include", "subinclude");

        private Node operand() {
            while (true) {
            if (accept(T.NOT)) {
                group.nots++;
                descend();
                continue;
            }
            if (accept(T.LP)) {
                if (peek().type() == T.RP) {
                    throw err("missing argument");
                }
                open(null);
                continue;
            }
            if (peek().type() == T.SYMBOL && toks.get(pos + 1).type() == T.LP) {
                String name = next().text();
                pos++;
                if (accept(T.RP)) {
                    return new Call(name, new ArrayList<>(), null);
                }
                open(name);
                continue;
            }
            Tok t = next();
            switch (t.type()) {
                case SYMBOL: {
                    if (!accept(T.COLON)) {
                        return new Pat(t.text(), null);
                    }
                    int parentheses = 0;
                    while (toks.get(pos + parentheses).type() == T.LP) {
                        parentheses++; // the text after a prefix may be wrapped in parentheses (path:(a))
                    }
                    Tok v = toks.get(pos + parentheses);
                    if (parentheses > 0 && v.type() == T.RP) {
                        pos += parentheses;
                        for (; parentheses > 0; parentheses--) {
                            if (!accept(T.RP)) {
                                throw errAt(peek().at(), "unexpected token: end");
                            }
                        }
                        return new BadPattern();
                    }
                    if (!plainText(parentheses)) {
                        group.notAString = true;
                        continue;
                    }
                    pos += 2 * parentheses + 1;
                    return new Pat(t.text() + ":" + v.text(), t.text());
                }
                case STRING:
                    return new Pat(t.text(), null);
                case MINUS: {
                    Tok n = peek();
                    switch (n.type()) {
                        case SYMBOL, STRING, LP, NOT, MINUS -> throw err("can't use negate operator in this context");
                        default -> throw errAt(n.at(), "not a prefix: " + (n.type() == T.END ? "end" : n.text()));
                    }
                }
                default:
                    throw errAt(t.at(), "not a prefix: " + (t.type() == T.END ? "end" : t.text()));
            }
            }
        }

        /** Tells whether the current position is exactly one word or quoted string wrapped in {@code parentheses} levels of parentheses (a call is not). */
        private boolean plainText(int parentheses) {
            Tok v = toks.get(pos + parentheses);
            if (v.type() != T.SYMBOL && v.type() != T.STRING) {
                return false;
            }
            if (parentheses == 0) {
                return v.type() == T.STRING || toks.get(pos + 1).type() != T.LP;
            }
            for (int i = 1; i <= parentheses; i++) {
                if (toks.get(pos + parentheses + i).type() != T.RP) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Checks and compiles the patterns and predicates in expression position; errors are raised before evaluation.
         *
         * <p>Scans three times: prefix kinds, unknown names (and lists in expression position), then patterns and arguments, each
         * pass from left to right. When an expression has several errors, Mercurial 7.2 can report another one first (observed:
         * an invalid quoted pattern such as {@code 're:('} or an unreadable {@code listfile:} before any unknown name or prefix
         * kind, a {@code size} argument before an {@code eol} argument, and the errors inside a quoted {@code set:} text before
         * the names that follow it). Which expressions are rejected is the same.
         * Arguments of predicates that take text are not expression positions and are not scanned. The inner expressions of
         * {@code revs} and {@code status} are checked separately, after their revisions are resolved.
         */
        static void prepare(Node tree, @Nullable Path root) {
            walk(tree, n -> {
                if (n instanceof BadPattern) {
                    throw err("pattern must be a string");
                } else if (n instanceof Pat p) {
                    requireKnownKind(p);
                } else if (n instanceof Call c && c.name().equals("subrepo") && c.args().size() == 1
                    && c.args().get(0) instanceof Pat p) {
                    requireKnownKind(p);
                }
            });
            walk(tree, n -> {
                if (n instanceof ListNode) {
                    throw err("can't use a list in this context");
                }
                if (n instanceof Call c && !Functions.known(c.name())) {
                    throw err("unknown identifier: " + c.name());
                }
            });
            walk(tree, n -> {
                if (n instanceof Pat p && p.text().startsWith("set:")) {
                    Node inner = new Parser(p.text().substring(4), root).parseAll();
                    prepare(inner, root);
                    p.nested = inner;
                } else if (n instanceof Pat p) {
                    p.matcher = FilePatterns.forFileset(root, p.text(), null);
                } else if (n instanceof Call c) {
                    c.compiled = Functions.compile(c.name(), c.args());
                }
            });
        }

        /** Visits the nodes in expression position once each, from the left; uses a hand-built stack so deep expressions do not deepen the call stack. */
        private static void walk(Node tree, java.util.function.Consumer<Node> visit) {
            java.util.ArrayDeque<Node> stack = new java.util.ArrayDeque<>();
            stack.push(tree);
            while (!stack.isEmpty()) {
                Node n = stack.pop();
                visit.accept(n);
                if (n instanceof Not x) {
                    stack.push(x.a());
                } else if (n instanceof Bin b) {
                    stack.push(b.b());
                    stack.push(b.a());
                }
            }
        }
    }

    private static void requireKnownKind(Pat p) {
        if (p.kind != null && !Parser.KINDS.contains(p.kind)) {
            throw err("invalid pattern kind: " + p.kind);
        }
    }

    // ---- predicates ----

    private static final class Functions {
        private static final Set<String> NO_ARG = Set.of("added", "modified", "clean", "removed", "copied", "tracked", "binary",
            "exec", "symlink", "portable", "unknown", "ignored", "missing", "deleted", "resolved", "unresolved", "hgignore");

        private static final Set<String> WITH_ARGS = Set.of("size", "eol", "encoding", "grep", "subrepo", "revs", "status");

        static boolean known(String name) {
            return NO_ARG.contains(name) || WITH_ARGS.contains(name);
        }

        /** Checks and decodes the arguments into a value used by evaluation. */
        static @Nullable Object compile(String name, List<Node> args) {
            if (NO_ARG.contains(name)) {
                if (!args.isEmpty()) {
                    throw err(name + " takes no arguments");
                }
                return null;
            }
            switch (name) {
                case "size": {
                    String t = text(args, "size requires an expression");
                    return parseSize(t);
                }
                case "eol": {
                    String t = text(args, "eol requires a style name");
                    return t;
                }
                case "encoding": {
                    String t = text(args, "encoding requires an encoding name");
                    Charset cs = TextDecoding.lookup(t);
                    if (cs == null) {
                        throw HgInputException.invalid("unknown encoding '" + t + "'");
                    }
                    return cs;
                }
                case "grep": {
                    String t = text(args, "grep requires a pattern");
                    try {
                        return PyRegex.compile(t);
                    } catch (HgInputException e) {
                        if (e.kind() == HgInputException.Kind.RESOURCE) {
                            throw e;
                        }
                        throw HgInputException.invalid("parse error: invalid match pattern: " + e.getMessage());
                    }
                }
                case "subrepo":
                    if (args.size() > 1) {
                        throw err("subrepo takes at most one argument");
                    }
                    if (args.size() == 1 && !(args.get(0) instanceof Pat)) {
                        throw err("subrepo requires a pattern or no arguments");
                    }
                    return null;
                case "revs":
                    if (args.size() != 2) {
                        throw err("revs takes two arguments");
                    }
                    argText(args.get(0), "first argument to revs must be a revision");
                    return null;
                case "status":
                    if (args.size() != 3) {
                        throw err("status takes three arguments");
                    }
                    argText(args.get(0), "first argument to status must be a revision");
                    argText(args.get(1), "second argument to status must be a revision");
                    return null;
                default:
                    throw err("unknown identifier: " + name);
            }
        }

        /** For a predicate that takes one text: a wrong count or a non-text (an expression, a prefixed pattern) is rejected with the same message. */
        private static String text(List<Node> args, String missing) {
            if (args.size() != 1) {
                throw err(missing);
            }
            return argText(args.get(0), missing);
        }

        static String argText(Node n, String message) {
            if (n instanceof Pat p && p.kind == null) {
                return p.text();
            }
            throw err(message);
        }
    }

    /** Size condition: a closed range. */
    private record SizeRange(long lo, long hi) {}

    /**
     * Decodes the argument text of {@code size(...)} into the closed range {@code {lower, upper}}, with the meaning of
     * {@code hg help filesets.size}; a missing upper bound is {@link Long#MAX_VALUE}. The small language of LFS uses the
     * same meaning.
     *
     * @param argument text such as {@code 1k}, {@code >10mb}, {@code <=5}, or {@code 1-2m}
     * @return {@code {lower, upper}} in bytes, both inclusive
     * @throws HgInputException if the text cannot be decoded
     */
    public static long[] sizeRange(String argument) {
        SizeRange r = parseSize(argument);
        return new long[] {r.lo(), r.hi()};
    }

    private static SizeRange parseSize(String expr) {
        String s = expr.strip();
        if (s.isEmpty()) {
            throw err("couldn't parse size: " + expr);
        }
        int dash = s.indexOf('-');
        if (dash >= 0) {
            long a = sizeValue(s.substring(0, dash), expr)[0];
            long b = sizeValue(s.substring(dash + 1), expr)[0];
            return new SizeRange(a, b);
        }
        if (s.startsWith("<=")) {
            return new SizeRange(0, sizeValue(s.substring(2), expr)[0]);
        }
        if (s.startsWith("<")) {
            return new SizeRange(0, sizeValue(s.substring(1), expr)[0] - 1);
        }
        if (s.startsWith(">=")) {
            return new SizeRange(sizeValue(s.substring(2), expr)[0], Long.MAX_VALUE);
        }
        if (s.startsWith(">")) {
            return new SizeRange(sizeValue(s.substring(1), expr)[0] + 1, Long.MAX_VALUE);
        }
        long[] v = sizeValue(s, expr);
        return new SizeRange(v[0], v[1]);
    }

    private static final Pattern SIZE_VALUE = Pattern.compile(
        "^(\\d+)?(\\.(\\d+))?\\s*(b|kb|k|mb|m|gb|g)?$", Pattern.CASE_INSENSITIVE);

    /** Returns {lower bound, upper bound when written as a single value}; both ends are reduced to bytes. */
    private static long[] sizeValue(String text, String whole) {
        Matcher m = SIZE_VALUE.matcher(text.strip());
        // a number is \d+, \d+.\d+, or .\d+ only; a fraction without a unit is an error
        if (!m.matches() || m.group(1) == null && m.group(3) == null || m.group(3) != null && m.group(4) == null) {
            throw err("couldn't parse size: " + whole);
        }
        long unit = 1;
        String u = m.group(4) == null ? "" : m.group(4).toLowerCase(Locale.ROOT);
        switch (u) {
            case "k", "kb" -> unit = 1L << 10;
            case "m", "mb" -> unit = 1L << 20;
            case "g", "gb" -> unit = 1L << 30;
            default -> unit = 1;
        }
        String intPart = m.group(1) == null ? "0" : m.group(1);
        String frac = m.group(3) == null ? "" : m.group(3);
        BigDecimal v = new BigDecimal(intPart + (frac.isEmpty() ? "" : "." + frac));
        long a = bytesOf(v, unit);
        if (unit == 1) {
            // one value in bytes is exactly that value; no file matches a fractional byte
            return new long[] {a, frac.isEmpty() ? a : a - 1};
        }
        // a single value: up to just before the value with its last written digit raised by one
        BigDecimal step = BigDecimal.ONE.movePointLeft(frac.length());
        long b = bytesOf(v.add(step), unit) - 1;
        return new long[] {a, b};
    }

    private static final BigDecimal LARGEST_SIZE = BigDecimal.valueOf(Long.MAX_VALUE - 1);

    /** Multiplies the value by the unit and reduces it to bytes; a value larger than any file stays at the largest value instead of wrapping. */
    private static long bytesOf(BigDecimal v, long unit) {
        return v.multiply(BigDecimal.valueOf(unit)).min(LARGEST_SIZE).longValue();
    }

    // ---- evaluation ----

    /**
     * Evaluation context. {@code universe} holds the files the result may select (those of the first revision); {@code rev} and
     * {@code parent} are the revision and the base that predicates look at. {@code revs()} and {@code status()} change only the
     * revision and the base and leave the universe unchanged.
     */
    private static final class Ctx {
        final Revision rev;
        final Revision parent;
        private @Nullable TreeSet<String> universe;
        private @Nullable Set<String> revPaths;
        private @Nullable Set<String> parentPaths;

        Ctx(Revision rev, Revision parent, @Nullable TreeSet<String> universe) {
            this.rev = rev;
            this.parent = parent;
            this.universe = universe;
        }

        TreeSet<String> universe() {
            TreeSet<String> u = universe;
            if (u == null) {
                u = pathSet(rev);
                universe = u;
                revPaths = u;
            }
            return u;
        }

        boolean revHas(String s) {
            Set<String> r = revPaths;
            if (r == null) {
                r = pathSet(rev);
                revPaths = r;
            }
            return r.contains(s);
        }

        boolean parentHas(String s) {
            Set<String> r = parentPaths;
            if (r == null) {
                r = pathSet(parent);
                parentPaths = r;
            }
            return r.contains(s);
        }

        private static TreeSet<String> pathSet(Revision r) {
            TreeSet<String> out = new TreeSet<>();
            for (byte[] p : r.paths()) {
                out.add(new String(p, StandardCharsets.ISO_8859_1));
            }
            return out;
        }
    }

    private static byte[] bytes(String p) {
        return p.getBytes(StandardCharsets.ISO_8859_1);
    }

    @FunctionalInterface
    private interface FileTest {
        boolean test(String path) throws IOException;
    }

    private static final class Eval {
        private final @Nullable Path root;

        Eval(@Nullable Path root) {
            this.root = root;
        }

        Set<String> eval(Node n, Ctx c) {
            if (n instanceof Pat p) {
                Node nested = p.nested;
                if (nested != null) {
                    return eval(nested, c);
                }
                FileMatcher m = p.matcher;
                if (m == null) {
                    throw new IllegalStateException();
                }
                return filter(c, s -> m.matches(bytes(s)));
            }
            if (n instanceof Not x) {
                Set<String> inner = eval(x.a(), c);
                TreeSet<String> out = new TreeSet<>(c.universe());
                out.removeAll(inner);
                return out;
            }
            if (n instanceof Bin b) {
                Set<String> l = eval(b.a(), c);
                Set<String> r = eval(b.b(), c);
                TreeSet<String> out = new TreeSet<>(l);
                switch (b.op()) {
                    case '|' -> out.addAll(r);
                    case '&' -> out.retainAll(r);
                    default -> out.removeAll(r);
                }
                return out;
            }
            if (n instanceof Call call) {
                return call(call, c);
            }
            throw new IllegalStateException();
        }

        private static Set<String> filter(Ctx c, FileTest t) {
            TreeSet<String> out = new TreeSet<>();
            try {
                for (String s : c.universe()) {
                    if (t.test(s)) {
                        out.add(s);
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return out;
        }

        private Set<String> call(Call call, Ctx c) {
            Revision rev = c.rev;
            switch (call.name()) {
                case "added":
                    return filter(c, s -> c.revHas(s) && !c.parentHas(s));
                case "modified":
                    return filter(c, s -> c.revHas(s) && c.parentHas(s) && !same(c, s));
                case "clean":
                    return filter(c, s -> c.revHas(s) && c.parentHas(s) && same(c, s));
                case "removed":
                    return filter(c, s -> !c.revHas(s) && c.parentHas(s));
                case "copied":
                    return filter(c, s -> c.revHas(s) && rev.copySource(bytes(s)) != null);
                case "tracked":
                    return filter(c, c::revHas);
                case "unknown", "ignored", "missing", "deleted", "resolved", "unresolved", "hgignore", "subrepo":
                    return new TreeSet<>();
                case "exec":
                    return filter(c, s -> c.revHas(s) && rev.flag(bytes(s)).equals("x"));
                case "symlink":
                    return filter(c, s -> c.revHas(s) && rev.flag(bytes(s)).equals("l"));
                case "binary":
                    return filter(c, s -> c.revHas(s) && scan(rev, s, true).nul);
                case "portable": {
                    Set<String> clashing = caseClashes(Ctx.pathSet(c.rev));
                    return filter(c, s -> c.revHas(s) && portable(s) && !clashes(s, clashing));
                }
                case "size": {
                    SizeRange r = (SizeRange) call.compiled();
                    return filter(c, s -> {
                        if (!c.revHas(s)) {
                            return false;
                        }
                        long sz = rev.size(bytes(s));
                        return sz >= r.lo() && sz <= r.hi();
                    });
                }
                case "eol": {
                    // "win" is another name for "dos" (observed on Mercurial 7.2)
                    String style = "win".equals(call.compiled()) ? "dos" : (String) call.compiled();
                    return filter(c, s -> {
                        if (!c.revHas(s) || !(style.equals("dos") || style.equals("unix") || style.equals("mac"))) {
                            return false;
                        }
                        Scan sc = scan(rev, s, false);
                        return !sc.nul && (style.equals("dos") ? sc.dos : style.equals("unix") ? sc.unix : sc.mac);
                    });
                }
                case "encoding": {
                    Charset cs = (Charset) call.compiled();
                    return filter(c, s -> c.revHas(s) && decodes(rev, s, cs));
                }
                case "grep": {
                    Pattern p = (Pattern) call.compiled();
                    return filter(c, s -> c.revHas(s) && grep(rev, s, p));
                }
                case "revs": {
                    Revision other = resolve(rev, call.args().get(0));
                    Parser.prepare(call.args().get(1), root);
                    return eval(call.args().get(1), new Ctx(other, other.parent(), c.universe()));
                }
                case "status": {
                    // an empty revision text is reported before any revision is resolved
                    if (((Pat) call.args().get(0)).text().isEmpty()) {
                        throw err("first argument to status must be a revision");
                    }
                    if (((Pat) call.args().get(1)).text().isEmpty()) {
                        throw err("second argument to status must be a revision");
                    }
                    Revision base = resolve(rev, call.args().get(0));
                    Revision target = resolve(rev, call.args().get(1));
                    Parser.prepare(call.args().get(2), root);
                    return eval(call.args().get(2), new Ctx(target, base, c.universe()));
                }
                default:
                    throw new IllegalStateException(call.name());
            }
        }

        private static Revision resolve(Revision rev, Node name) {
            String text = ((Pat) name).text();
            if (text.isEmpty()) {
                throw err("empty query");
            }
            return rev.resolve(text);
        }

        private static boolean same(Ctx c, String s) throws IOException {
            byte[] p = bytes(s);
            return c.rev.flag(p).equals(c.parent.flag(p)) && c.rev.contentId(p).equals(c.parent.contentId(p));
        }

        /**
         * {@code portable()}, following Mercurial 7.2 as observed: no control character or {@link #FORBIDDEN} character
         * anywhere in the path, no segment split at {@code /} ends with {@code \\}, and every piece split at {@code /} and
         * {@code \\} must be a usable name.
         */
        private static boolean portable(String path) {
            if (path.endsWith("/") || path.chars().anyMatch(c -> c < ' ' || FORBIDDEN.indexOf(c) >= 0)) {
                return false;
            }
            for (String segment : path.split("/", -1)) {
                if (segment.endsWith("\\")) {
                    return false;
                }
                for (String piece : segment.split("\\\\")) {
                    if (!portablePiece(piece)) {
                        return false;
                    }
                }
            }
            return true;
        }

        /** Returns the file paths and folder prefixes (in folded spelling) that have a counterpart which is equal when folded but spelled differently; such names collide on case-insensitive file systems. */
        private static Set<String> caseClashes(Set<String> paths) {
            Map<String, String> spelled = new HashMap<>();
            Set<String> out = new HashSet<>();
            for (String path : paths) {
                for (int end = path.indexOf('/'); ; end = path.indexOf('/', end + 1)) {
                    String prefix = end < 0 ? path : path.substring(0, end);
                    String folded = foldPath(prefix);
                    String first = spelled.putIfAbsent(folded, prefix);
                    if (first != null && !first.equals(prefix)) {
                        out.add(folded);
                    }
                    if (end < 0) {
                        break;
                    }
                }
            }
            return out;
        }

        /**
         * Folds a path (bytes viewed as ISO-8859-1 characters) to lower case. If the bytes are UTF-8 they are folded per character,
         * so distinct characters that differ only in a UTF-8 lead byte are not seen as one name; otherwise only ASCII is folded.
         * The folded text uses the same ISO-8859-1 form.
         */
        private static String foldPath(String latin1) {
            byte[] raw = latin1.getBytes(StandardCharsets.ISO_8859_1);
            try {
                String u = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw)).toString();
                return new String(u.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
            } catch (java.nio.charset.CharacterCodingException e) {
                StringBuilder sb = new StringBuilder(latin1.length());
                for (int i = 0; i < latin1.length(); i++) {
                    char ch = latin1.charAt(i);
                    sb.append(ch >= 'A' && ch <= 'Z' ? (char) (ch + 32) : ch);
                }
                return sb.toString();
            }
        }

        private static boolean clashes(String path, Set<String> clashing) {
            if (clashing.isEmpty()) {
                return false;
            }
            String folded = foldPath(path);
            for (int end = folded.indexOf('/'); end >= 0; end = folded.indexOf('/', end + 1)) {
                if (clashing.contains(folded.substring(0, end))) {
                    return true;
                }
            }
            return clashing.contains(folded);
        }

        /** An empty piece (after or between backslashes), {@code .}, and {@code ..} are fine. */
        private static boolean portablePiece(String piece) {
            if (piece.isEmpty() || piece.equals(".") || piece.equals("..")) {
                return true;
            }
            char last = piece.charAt(piece.length() - 1);
            if (last == '.' || last == ' ') {
                return false;
            }
            int dot = piece.indexOf('.');
            String stem = dot < 0 ? piece : piece.substring(0, dot);
            return !DEVICE_NAMES.contains(stem.toLowerCase(Locale.ROOT));
        }

        /** Printable characters that a name must not contain (in character-code order). */
        private static final String FORBIDDEN = "\"*:<>?|";

        /** Windows device names, lower case. A name whose part before the first dot is one of these is unusable. */
        private static final Set<String> DEVICE_NAMES = Set.of(
            "aux", "con", "nul", "prn",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");

        // ---- predicates that look at content ----

        private static final class Scan {
            boolean nul;
            boolean dos;
            boolean unix;
            boolean mac;
        }

        private static Scan scan(Revision rev, String path, boolean stopAtNul) throws IOException {
            Scan sc = new Scan();
            byte[] buf = new byte[READ_BUF];
            int prev = -1;
            try (InputStream in = rev.open(bytes(path))) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    for (int i = 0; i < n; i++) {
                        int b = buf[i] & 0xff;
                        if (b == 0) {
                            sc.nul = true;
                            if (stopAtNul) {
                                return sc;
                            }
                        }
                        if (b == '\n') {
                            if (prev == '\r') {
                                sc.dos = true;
                            } else {
                                sc.unix = true;
                            }
                        } else if (prev == '\r') {
                            sc.mac = true;
                        }
                        prev = b;
                    }
                }
            }
            if (prev == '\r') {
                sc.mac = true;
            }
            return sc;
        }

        private static boolean decodes(Revision rev, String path, Charset cs) throws IOException {
            CharsetDecoder d = cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
            ByteBuffer bb = ByteBuffer.allocate(READ_BUF);
            CharBuffer cb = CharBuffer.allocate(READ_BUF);
            try (InputStream in = rev.open(bytes(path))) {
                boolean eof = false;
                while (!eof) {
                    int n = in.read(bb.array(), bb.position(), bb.remaining());
                    if (n < 0) {
                        eof = true;
                    } else {
                        bb.position(bb.position() + n);
                    }
                    bb.flip();
                    CoderResult r = d.decode(bb, cb, eof);
                    while (r.isOverflow()) {
                        cb.clear();
                        r = d.decode(bb, cb, eof);
                    }
                    if (r.isError()) {
                        return false;
                    }
                    cb.clear();
                    bb.compact();
                }
                CoderResult f = d.flush(cb);
                return !f.isError();
            }
        }

        /** Adds a virtual character ({@code Ā}) before and after so that the start and end of a window are not mistaken for the start and end of the file. */
        private static final class Windowed implements CharSequence {
            private final String body;
            private final boolean pre;
            private final boolean post;

            Windowed(String body, boolean pre, boolean post) {
                this.body = body;
                this.pre = pre;
                this.post = post;
            }

            @Override
            public int length() {
                return body.length() + (pre ? 1 : 0) + (post ? 1 : 0);
            }

            @Override
            public char charAt(int i) {
                if (pre) {
                    if (i == 0) {
                        return '\u0100';
                    }
                    i--;
                }
                return i < body.length() ? body.charAt(i) : '\u0100';
            }

            @Override
            public CharSequence subSequence(int start, int end) {
                StringBuilder b = new StringBuilder(end - start);
                for (int i = start; i < end; i++) {
                    b.append(charAt(i));
                }
                return b;
            }

            @Override
            public String toString() {
                return subSequence(0, length()).toString();
            }
        }

        private static boolean grep(Revision rev, String path, Pattern p) throws IOException {
            try (InputStream in = rev.open(bytes(path))) {
                // the window size goes up to 32 MiB, but the buffer grows only with what is read so that many small files do not each allocate that much
                final int max = GREP_WINDOW + GREP_OVERLAP;
                byte[] buf = new byte[8192];
                int have = 0;
                boolean first = true;
                while (true) {
                    boolean eof = false;
                    while (have < max) {
                        if (have == buf.length) {
                            buf = java.util.Arrays.copyOf(buf, (int) Math.min((long) buf.length * 2, max));
                        }
                        int n = in.read(buf, have, buf.length - have);
                        if (n < 0) {
                            eof = true;
                            break;
                        }
                        have += n;
                    }
                    Windowed w = new Windowed(new String(buf, 0, have, StandardCharsets.ISO_8859_1), !first, !eof);
                    try {
                        if (PyRegex.matches(p, w, false, PyRegex.DEFAULT_STEP_LIMIT)) {
                            return true;
                        }
                    } catch (HgInputException e) {
                        if (e.kind() == HgInputException.Kind.RESOURCE) {
                            throw new HgInputException(HgInputException.Kind.RESOURCE,
                                "regular expression step limit exceeded in " + path);
                        }
                        throw e;
                    }
                    if (eof) {
                        return false;
                    }
                    first = false;
                    int keep = Math.min(GREP_OVERLAP, have);
                    System.arraycopy(buf, have - keep, buf, 0, keep);
                    have = keep;
                }
            }
        }
    }
}
