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
package io.github.search5.hg4j.internal.lfs;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.common.Filesets;
import io.github.search5.hg4j.internal.common.HgInputException;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The small condition language of LFS: {@code all()}, {@code none()}, {@code size(...)}, suffix match {@code **<text>},
 * {@code path:<path>}, the operators {@code not ! and & or | + -}, and parentheses.
 *
 * @apiNote This is a separate language from the {@code set:} predicates ({@code binary()} and others). Any other pattern form
 *     (a bare file name, {@code *.py}, {@code glob:}) is an error, as observed in Mercurial. Expression text is a string whose
 *     characters are the bytes seen as ISO-8859-1.
 */
final class TrackExpression {
    /** Tells whether one file (path and content length) satisfies the condition. */
    @FunctionalInterface
    interface Condition {
        boolean test(byte[] path, long size);
    }

    /** Characters not allowed in the text after {@code **} (Mercurial 7.2 reports {@code reserved character}). */
    private static final String RESERVED = "*?[]/{}\\";

    private final String label;

    private TrackExpression(String label) {
        this.label = label;
    }

    /**
     * Compiles an expression into a condition.
     *
     * @param label place name used in error messages, such as {@code lfs.track}
     * @param latin1Expression expression text
     * @return the condition
     * @throws RepoFormatException of kind {@link HgErrorKind#CONFIG} for any syntax or semantic error
     * @implNote The grammar is that of {@code set:} ({@link Filesets#terms}, with the same nesting limit). Problems are
     *     reported in this order: pattern kind, unknown name, then shape and argument order. Evaluation uses a single value
     *     stack over the postfix terms, so call depth does not grow with expression length.
     */
    static Condition compile(String label, String latin1Expression) throws RepoFormatException {
        TrackExpression p = new TrackExpression(label);
        List<Filesets.Term> terms;
        try {
            terms = Filesets.terms(latin1Expression);
        } catch (HgInputException e) {
            // like Mercurial, the position of a syntax error is reported only for lfs.track (.hglfs text carries no position)
            String text = java.util.Objects.requireNonNull(e.getMessage()).replaceFirst("^parse error", "");
            if (label.equals(".hglfs")) {
                text = text.replaceFirst("^ at \\d+", "");
            }
            throw new RepoFormatException(HgErrorKind.CONFIG, "parse error in " + label + text);
        }
        for (Filesets.Term t : terms) {
            if (t instanceof Filesets.Term.NotAString) {
                throw p.fail("invalid file pattern");
            }
            if (t instanceof Filesets.Term.Pattern x && x.kind() != null && !x.kind().equals("path")) {
                throw p.fail("invalid pattern kind: " + x.kind());
            }
        }
        for (Filesets.Term t : terms) {
            if (t instanceof Filesets.Term.CommaList) {
                throw p.fail("can't use a list in this context");
            }
            if (t instanceof Filesets.Term.Call c && !c.name().equals("all") && !c.name().equals("none")
                    && !c.name().equals("size")) {
                throw p.fail("unknown identifier: " + c.name());
            }
        }
        Condition[] leaves = new Condition[terms.size()];
        char[] operators = new char[terms.size()];
        for (int i = 0; i < leaves.length; i++) {
            switch (terms.get(i)) {
                case Filesets.Term.Pattern x -> leaves[i] = p.pattern(x.text());
                case Filesets.Term.Call c -> leaves[i] = p.call(c.name(), c.args());
                case Filesets.Term.Operator o -> operators[i] = o.op();
                case Filesets.Term.NotAString n -> throw p.fail("invalid file pattern");
                case Filesets.Term.CommaList n -> throw p.fail("can't use a list in this context");
            }
        }
        return (path, size) -> evaluate(leaves, operators, path, size);
    }

    /** Evaluates the postfix terms with one value stack. */
    private static boolean evaluate(Condition[] leaves, char[] operators, byte[] path, long size) {
        boolean[] values = new boolean[leaves.length];
        int n = 0;
        for (int i = 0; i < leaves.length; i++) {
            char op = operators[i];
            if (op == 0) {
                values[n++] = leaves[i].test(path, size);
            } else if (op == '!') {
                values[n - 1] = !values[n - 1];
            } else {
                boolean right = values[--n];
                boolean left = values[n - 1];
                values[n - 1] = op == '|' ? left || right : op == '&' ? left && right : left && !right;
            }
        }
        return values[0];
    }

    private RepoFormatException fail(String why) {
        return new RepoFormatException(HgErrorKind.CONFIG, "parse error in " + label + ": " + why);
    }

    private Condition call(String name, List<@Nullable String> args) throws RepoFormatException {
        if (!name.equals("size")) {
            // Mercurial 7.2 silently accepts arguments to all() and none(); that is a defect and is deliberately not reproduced
            if (!args.isEmpty()) {
                throw fail(name + " takes no arguments");
            }
            boolean all = name.equals("all");
            return (p, s) -> all;
        }
        String arg = args.size() == 1 ? args.get(0) : null;
        if (arg == null) {
            throw fail("size requires an expression");
        }
        long[] r;
        try {
            r = Filesets.sizeRange(arg);
        } catch (HgInputException e) {
            throw fail("couldn't parse size: " + arg);
        }
        long lo = r[0];
        long hi = r[1];
        return (p, s) -> s >= lo && s <= hi;
    }

    private Condition pattern(String text) throws RepoFormatException {
        if (text.startsWith("**")) {
            String suffix = text.substring(2);
            for (int i = 0; i < suffix.length(); i++) {
                if (RESERVED.indexOf(suffix.charAt(i)) >= 0) {
                    throw fail("reserved character: " + suffix.charAt(i));
                }
            }
            byte[] tail = suffix.getBytes(StandardCharsets.ISO_8859_1);
            return (p, s) -> endsWith(p, tail);
        }
        if (text.startsWith("path:")) {
            byte[] want = text.substring(5).getBytes(StandardCharsets.ISO_8859_1);
            return (p, s) -> equalsBytes(p, want) || startsWithFolder(p, want);
        }
        throw fail("unsupported file pattern: " + text + " (paths must be prefixed with \"path:\")");
    }

    private static boolean endsWith(byte[] path, byte[] tail) {
        if (tail.length > path.length) {
            return false;
        }
        int off = path.length - tail.length;
        for (int i = 0; i < tail.length; i++) {
            if (path[off + i] != tail[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean equalsBytes(byte[] a, byte[] b) {
        return java.util.Arrays.equals(a, b);
    }

    private static boolean startsWithFolder(byte[] path, byte[] folder) {
        if (path.length <= folder.length || path[folder.length] != '/') {
            return false;
        }
        for (int i = 0; i < folder.length; i++) {
            if (path[i] != folder[i]) {
                return false;
            }
        }
        return true;
    }
}
