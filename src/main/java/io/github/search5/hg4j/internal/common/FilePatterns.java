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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.jspecify.annotations.Nullable;

/**
 * File name patterns, compiled to matchers over repository-root-relative paths.
 *
 * <p>Every pattern is relative to the repository root, and paths are compared as bytes viewed as ISO-8859-1 text.
 *
 * <p>A pattern can appear in two places: {@link Place#PATH_ARGUMENT} (a pattern without prefix matches the file of that name
 * or anything below that directory; a glob does not include what is below a directory) and {@link Place#INCLUDE_EXCLUDE} (a
 * pattern without prefix is a glob; glob and path patterns match everything below a directory).
 *
 * @apiNote Pattern files ({@code listfile:}, {@code listfile0:}, {@code include:}, {@code subinclude:}) are read only if they
 *     are regular files under the repository. Limits: file size 1 MiB, nesting depth 16, 100000 patterns per request, 1000
 *     files read; exceeding one is rejected with a {@code RESOURCE} {@link HgInputException}. Error texts never contain a
 *     file system path of the server, only the pattern text the user supplied.
 * @implNote Pattern files are opened through their real path, which must stay inside the repository, must not pass through
 *     an entry that the file system maps to {@code .hg}, and must be a regular file (not followed through a final symbolic
 *     link). A file that includes itself is rejected, and the file size is checked both before and after reading.
 */
public final class FilePatterns {
    /** Where a pattern is used. */
    public enum Place {
        /** Path arguments of a command. */
        PATH_ARGUMENT,
        /** The include and exclude options ({@code -I}, {@code -X}). */
        INCLUDE_EXCLUDE,
        /** A pattern inside {@code set:}: matched like a path argument (nothing below a directory is included); a pattern without prefix is a glob. */
        FILESET
    }

    /** Resolves the expression of a {@code set:} pattern; the caller decides the revision. */
    @FunctionalInterface
    public interface SetResolver {
        /**
         * Returns the matcher for a fileset expression.
         *
         * @param expression the expression after {@code set:}
         * @return the matcher
         */
        FileMatcher resolve(String expression);
    }

    static final int MAX_FILE_BYTES = 1 << 20;
    static final int MAX_DEPTH = 16;
    static final int MAX_PATTERNS = 100_000;
    static final int MAX_FILES = 1000;

    private static final Set<String> KINDS = Set.of("re", "relre", "glob", "rootglob", "relglob", "path", "filepath",
        "rootfilesin", "relpath", "set", "listfile", "listfile0", "include", "subinclude");
    private static final Set<String> FILE_LINE_KINDS = Set.of("re", "regexp", "relre", "glob", "relglob", "rootglob",
        "include", "subinclude");

    private FilePatterns() {}

    /**
     * Path-argument place (the arguments of {@code hg files}): matches a path that fits one of the patterns.
     *
     * @param root repository root from which pattern files are read; {@code null} if there is none (pattern files are then an error)
     * @param patterns patterns, with or without a kind prefix
     * @param sets resolver for {@code set:} patterns, or {@code null} if they are not available
     * @return a matcher over repository-root-relative paths
     * @throws HgInputException for an invalid pattern or an exceeded limit
     */
    public static FileMatcher pathArguments(@Nullable Path root, List<String> patterns, @Nullable SetResolver sets) {
        return pathArguments(root, patterns, sets, w -> { });
    }

    /**
     * Same as {@link #pathArguments(Path, List, SetResolver)} with a receiver for warnings about pattern files.
     *
     * @param root repository root from which pattern files are read, or {@code null}
     * @param patterns patterns, with or without a kind prefix
     * @param sets resolver for {@code set:} patterns, or {@code null}
     * @param warnings receives warnings about pattern files
     * @return a matcher over repository-root-relative paths
     * @implNote The receiver is currently never called: an unknown {@code syntax:} name in a pattern file silently keeps the
     *     previous syntax, which is what Mercurial 7.2 does as well (it prints no warning).
     */
    public static FileMatcher pathArguments(@Nullable Path root, List<String> patterns, @Nullable SetResolver sets,
        Consumer<String> warnings) {
        Builder b = new Builder(root, Place.PATH_ARGUMENT, sets);
        b.warnings = warnings;
        Predicate<String> any = b.anyOf(patterns);
        return path -> any.test(latin1(path));
    }

    /**
     * Include/exclude place ({@code -I}, {@code -X}): matches a path that fits one of the includes (if any) and none of the
     * excludes.
     *
     * @param root repository root from which pattern files are read, or {@code null}
     * @param includes include patterns; empty to include everything
     * @param excludes exclude patterns
     * @param sets resolver for {@code set:} patterns, or {@code null}
     * @return a matcher over repository-root-relative paths
     * @implNote If includes were given but produce no pattern at all (an empty pattern file), nothing matches.
     */
    public static FileMatcher includeExclude(@Nullable Path root, List<String> includes, List<String> excludes,
        @Nullable SetResolver sets) {
        Builder b = new Builder(root, Place.INCLUDE_EXCLUDE, sets);
        Predicate<String> inc = includes.isEmpty() ? s -> true : b.anyOf(includes);
        Predicate<String> exc = excludes.isEmpty() ? s -> false : b.anyOf(excludes);
        return path -> {
            String s = latin1(path);
            return inc.test(s) && !exc.test(s);
        };
    }

    /** One pattern inside {@code set:}; {@code latin1Pattern} is the pattern bytes viewed as ISO-8859-1 text. */
    static FileMatcher forFileset(@Nullable Path root, String latin1Pattern, @Nullable SetResolver sets) {
        if (latin1Pattern.isEmpty()) {
            return path -> true; // an empty pattern matches every file (observed on Mercurial 7.2: set:'')
        }
        Builder b = new Builder(root, Place.FILESET, sets);
        Predicate<String> p = b.compile(latin1Pattern, new Scope(""), 0);
        return path -> p.test(latin1(path));
    }

    /**
     * Compiles one pattern taken from a configuration value (for example {@code largefiles.patterns}). Without a prefix it
     * is a glob anchored at the repository root, and pattern files are not read.
     *
     * @param pattern the configured pattern
     * @return a matcher over repository-root-relative paths
     */
    public static FileMatcher configPattern(String pattern) {
        return forFileset(null, new String(pattern.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1), null);
    }

    private static String latin1(byte[] b) {
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    private record Scope(String folder) {}

    private static final class Builder {
        private final @Nullable Path rootReal;
        private final Place place;
        private final @Nullable SetResolver sets;
        private final Deque<Path> stack = new ArrayDeque<>();
        private Consumer<String> warnings = w -> { };
        private int patterns;
        private int files;

        Builder(@Nullable Path root, Place place, @Nullable SetResolver sets) {
            this.place = place;
            this.sets = sets;
            Path real = null;
            if (root != null) {
                try {
                    real = root.toRealPath();
                } catch (IOException e) {
                    real = null;
                }
            }
            this.rootReal = real;
        }

        Predicate<String> anyOf(List<String> list) {
            List<Predicate<String>> ps = new ArrayList<>();
            for (String p : list) {
                ps.add(compile(toLatin1Bytes(p), new Scope(""), 0));
            }
            return or(ps);
        }

        private static Predicate<String> or(List<Predicate<String>> ps) {
            if (ps.isEmpty()) {
                return s -> false;
            }
            List<Predicate<String>> copy = List.copyOf(ps);
            return s -> {
                for (Predicate<String> p : copy) {
                    if (p.test(s)) {
                        return true;
                    }
                }
                return false;
            };
        }

        private static String toLatin1Bytes(String userText) {
            return new String(userText.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        }

        private void count() {
            if (++patterns > MAX_PATTERNS) {
                throw new HgInputException(HgInputException.Kind.RESOURCE, "too many patterns");
            }
        }

        /** Compiles one pattern; {@code lp} is its UTF-8 bytes viewed as ISO-8859-1 text. */
        Predicate<String> compile(String lp, Scope scope, int depth) {
            count();
            String kind = null;
            String body = lp;
            int c = lp.indexOf(':');
            if (c > 0 && KINDS.contains(lp.substring(0, c))) {
                kind = lp.substring(0, c);
                body = lp.substring(c + 1);
            }
            if (kind == null) {
                kind = place == Place.PATH_ARGUMENT ? "relpath" : "glob";
            }
            boolean dirs = place == Place.INCLUDE_EXCLUDE;
            switch (kind) {
                case "re":
                    return regex(PyRegexCache.compile(body, "re"), true);
                case "relre":
                    return regex(PyRegexCache.compile(body, "relre"), false);
                case "glob", "rootglob":
                    return anchored(globRegex(foldOrFail(body, lp), "glob", lp) + (dirs ? "(?:/|\\z)" : "\\z"), "glob", lp);
                case "relglob":
                    return anchored("(?:|.*/)" + globRegex(foldOrFail(body, lp), "relglob", lp) + (dirs ? "(?:/|\\z)" : "\\z"),
                        "relglob", lp);
                case "path":
                    return pathLike(body, false);
                case "relpath": {
                    if (body.startsWith("/")) {
                        throw HgInputException.invalid("invalid pattern: absolute path: " + lp);
                    }
                    String f = fold(body);
                    if (f == null) {
                        throw HgInputException.invalid(lp + " not under root");
                    }
                    return pathLike(body, false);
                }
                case "filepath":
                    return pathLike(body, true);
                case "rootfilesin": {
                    String f = body.startsWith("/") ? null : fold(body);
                    if (f == null) {
                        return s -> false;
                    }
                    String rx = (f.isEmpty() ? "" : literal(f) + "/") + "[^/]*\\z";
                    return anchored(rx, "rootfilesin", lp);
                }
                case "set": {
                    SetResolver r = sets;
                    if (r == null) {
                        throw HgInputException.invalid("invalid pattern: set: is not available here");
                    }
                    FileMatcher m = r.resolve(new String(body.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8));
                    return s -> m.matches(s.getBytes(StandardCharsets.ISO_8859_1));
                }
                case "listfile", "listfile0": {
                    String content = readPatternFile(body, scope, depth, lp);
                    List<Predicate<String>> ps = new ArrayList<>();
                    char sep = kind.equals("listfile0") ? '\0' : '\n';
                    int start = 0;
                    while (start <= content.length()) {
                        int nl = content.indexOf(sep, start);
                        int end = nl < 0 ? content.length() : nl;
                        String item = content.substring(start, end);
                        if (sep == '\n' && item.endsWith("\r")) {
                            item = item.substring(0, item.length() - 1);
                        }
                        if (!item.isEmpty()) {
                            ps.add(compile(item, scope, depth + 1));
                        }
                        if (nl < 0) {
                            break;
                        }
                        start = nl + 1;
                    }
                    return or(ps);
                }
                case "include":
                    return ignoreFile(body, scope, depth, lp);
                case "subinclude":
                    return subinclude(body, scope, depth, lp);
                default:
                    throw new IllegalStateException(kind);
            }
        }

        private Predicate<String> regex(Pattern p, boolean atStart) {
            return s -> PyRegex.matches(p, s, atStart, PyRegex.DEFAULT_STEP_LIMIT);
        }

        private Predicate<String> anchored(String javaRegex, String kind, String lp) {
            Pattern p;
            try {
                p = Pattern.compile(javaRegex, Pattern.UNIX_LINES | Pattern.DOTALL);
            } catch (PatternSyntaxException | StackOverflowError e) {
                throw HgInputException.invalid("invalid pattern (" + kind + "): " + lp);
            }
            return s -> PyRegex.matches(p, s, true, PyRegex.DEFAULT_STEP_LIMIT);
        }

        /** Handles {@code path:}, {@code filepath:}, and the unprefixed path argument: a pattern that points outside the root matches nothing. */
        private Predicate<String> pathLike(String body, boolean fileOnly) {
            String f = body.startsWith("/") ? null : fold(body);
            if (f == null) {
                return s -> false;
            }
            if (f.isEmpty() && !fileOnly) {
                return s -> true;
            }
            if (fileOnly) {
                String lit = f;
                return s -> s.equals(lit);
            }
            String lit = f;
            String prefix = f + "/";
            return s -> s.equals(lit) || s.startsWith(prefix);
        }

        private static String foldOrFail(String body, String lp) {
            if (body.startsWith("/")) {
                throw HgInputException.invalid("invalid pattern: absolute path: " + lp);
            }
            String f = fold(body);
            if (f == null) {
                throw HgInputException.invalid(lp + " not under root");
            }
            return f;
        }

        // ---- pattern files ----

        private Predicate<String> subinclude(String name, Scope scope, int depth, String lp) {
            String rel = resolveName(name, scope, lp);
            String content = readResolved(rel, depth, lp);
            int slash = rel.lastIndexOf('/');
            String folder = slash < 0 ? "" : rel.substring(0, slash);
            Predicate<String> inner = parseIgnore(content, new Scope(folder), depth + 1);
            stack.pop();
            // paths tested by the inner patterns are relative to the folder holding this file, so strip that folder's share
            String scopePrefix = scope.folder().isEmpty() ? "" : scope.folder() + "/";
            String relFolder = folder.substring(scopePrefix.length());
            if (relFolder.isEmpty()) {
                return inner;
            }
            String prefix = relFolder + "/";
            return s -> s.startsWith(prefix) && inner.test(s.substring(prefix.length()));
        }

        private Predicate<String> ignoreFile(String name, Scope scope, int depth, String lp) {
            String rel = resolveName(name, scope, lp);
            String content = readResolved(rel, depth, lp);
            Predicate<String> p = parseIgnore(content, scope, depth + 1);
            stack.pop();
            return p;
        }

        private String readPatternFile(String name, Scope scope, int depth, String lp) {
            String rel = resolveName(name, scope, lp);
            String content = readResolved(rel, depth, lp);
            stack.pop();
            return content;
        }

        /** Turns a user-given name into a folded path relative to the root; absolute paths, {@code ..} components, and {@code .hg}-like names are rejected. */
        private String resolveName(String name, Scope scope, String lp) {
            if (name.isEmpty() || name.startsWith("/") || name.indexOf('\0') >= 0) {
                throw badFile(lp);
            }
            StringBuilder sb = new StringBuilder(scope.folder());
            for (String comp : name.split("/", -1)) {
                if (comp.equals("..")) {
                    throw badFile(lp);
                }
                if (comp.isEmpty() || comp.equals(".")) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append('/');
                }
                sb.append(comp);
            }
            String rel = sb.toString();
            if (rel.isEmpty() || !RepoPathRules.isValidPath(rel.getBytes(StandardCharsets.ISO_8859_1))) {
                throw badFile(lp);
            }
            return rel;
        }

        /** Opens the real file, reads its content, and pushes its real path on {@code stack}; the caller must {@code pop}. */
        private String readResolved(String rel, int depth, String lp) {
            if (rootReal == null) {
                throw badFile(lp);
            }
            if (depth >= MAX_DEPTH || ++files > MAX_FILES) {
                throw new HgInputException(HgInputException.Kind.RESOURCE, "pattern files nested too deeply: " + lp);
            }
            Path real;
            try {
                String fsName = new String(rel.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
                real = rootReal.resolve(fsName).toRealPath();
                if (!real.startsWith(rootReal)) {
                    throw badFile(lp);
                }
                String realRel = rootReal.relativize(real).toString().replace('\\', '/');
                if (realRel.isEmpty() || !RepoPathRules.isValidPath(realRel.getBytes(StandardCharsets.UTF_8))) {
                    throw badFile(lp);
                }
                // a spelling the name rules do not know can still become .hg on the file system
                Path walked = rootReal;
                for (Path part : rootReal.relativize(real)) {
                    if (FileIdentity.isDotHg(walked, part.toString())) {
                        throw badFile(lp);
                    }
                    walked = walked.resolve(part);
                }
                BasicFileAttributes at = Files.readAttributes(real, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!at.isRegularFile()) {
                    throw badFile(lp);
                }
                if (at.size() > MAX_FILE_BYTES) {
                    throw new HgInputException(HgInputException.Kind.RESOURCE, "pattern file too large: " + lp);
                }
                if (stack.contains(real)) {
                    throw HgInputException.invalid("pattern file includes itself: " + lp);
                }
                byte[] data = Files.readAllBytes(real);
                if (data.length > MAX_FILE_BYTES) {
                    throw new HgInputException(HgInputException.Kind.RESOURCE, "pattern file too large: " + lp);
                }
                stack.push(real);
                return new String(data, StandardCharsets.ISO_8859_1);
            } catch (IOException | InvalidPathException | SecurityException e) {
                throw badFile(lp);
            }
        }

        private static HgInputException badFile(String lp) {
            return HgInputException.invalid("unable to read pattern file (" + lp + ")");
        }

        /** Parses the hgignore format: the patterns of one file. */
        private Predicate<String> parseIgnore(String content, Scope scope, int depth) {
            List<Predicate<String>> ps = new ArrayList<>();
            String syntax = "re";
            for (String raw : content.split("\n", -1)) {
                String line = stripComment(raw);
                int e = line.length();
                while (e > 0 && (line.charAt(e - 1) == ' ' || line.charAt(e - 1) == '\t' || line.charAt(e - 1) == '\r')) {
                    e--;
                }
                line = line.substring(0, e);
                if (line.isEmpty()) {
                    continue;
                }
                if (line.startsWith("syntax:")) {
                    String name = line.substring(7).strip();
                    switch (name) {
                        case "regexp", "re" -> syntax = "re";
                        case "glob" -> syntax = "glob";
                        case "rootglob" -> syntax = "rootglob";
                        // an unknown name keeps the previous syntax and is not reported (Mercurial 7.2 prints no warning either)
                        default -> { }
                    }
                    continue;
                }
                count();
                String kind = syntax;
                String body = line;
                int c = line.indexOf(':');
                if (c > 0 && FILE_LINE_KINDS.contains(line.substring(0, c))) {
                    kind = line.substring(0, c);
                    body = line.substring(c + 1);
                }
                boolean dirs = place == Place.INCLUDE_EXCLUDE;
                switch (kind) {
                    case "re", "regexp", "relre" -> ps.add(regex(PyRegexCache.compile(body, "re"), false));
                    case "glob", "relglob" -> ps.add(anchored(
                        "(?:|.*/)" + globRegex(foldOrFail(body, line), "glob", line) + (dirs ? "(?:/|\\z)" : "\\z"), "glob", line));
                    case "rootglob" -> ps.add(anchored(
                        globRegex(foldOrFail(body, line), "rootglob", line) + (dirs ? "(?:/|\\z)" : "\\z"), "rootglob", line));
                    case "include" -> ps.add(ignoreFile(body, scope, depth, line));
                    case "subinclude" -> ps.add(subinclude(body, scope, depth, line));
                    default -> throw new IllegalStateException(kind);
                }
            }
            return or(ps);
        }

        private static String stripComment(String raw) {
            if (raw.indexOf('#') < 0) {
                return raw;
            }
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < raw.length(); i++) {
                char ch = raw.charAt(i);
                if (ch == '\\' && i + 1 < raw.length() && raw.charAt(i + 1) == '#') {
                    b.append('#');
                    i++;
                } else if (ch == '#') {
                    break;
                } else {
                    b.append(ch);
                }
            }
            return b.toString();
        }
    }

    // ---- path folding and glob translation ----

    /** Folds {@code .}, {@code ..}, and repeated {@code /}; returns {@code null} if the path leaves the root. */
    static @Nullable String fold(String p) {
        List<String> out = new ArrayList<>();
        for (String comp : p.split("/", -1)) {
            if (comp.isEmpty() || comp.equals(".")) {
                continue;
            }
            if (comp.equals("..")) {
                if (out.isEmpty()) {
                    return null;
                }
                out.remove(out.size() - 1);
            } else {
                out.add(comp);
            }
        }
        return String.join("/", out);
    }

    static String literal(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            b.append(PyRegex.lit(s.charAt(i)));
        }
        return b.toString();
    }

    /**
     * Translates a glob into a fragment of a Java regular expression, not anchored at the end.
     *
     * <p>{@code *} does not cross {@code /}, {@code **} does, and {@code ?} is one character; {@code [...]} classes (with
     * {@code !} for negation) and {@code {a,b}} alternatives are supported.
     *
     * @throws HgInputException with kind {@code INVALID_PATTERN} if an opening brace of an alternatives group is not closed
     */
    static String globRegex(String g, String kind, String shown) {
        StringBuilder r = new StringBuilder();
        int n = g.length();
        int depth = 0;
        int i = 0;
        while (i < n) {
            char c = g.charAt(i++);
            switch (c) {
                case '*':
                    if (i < n && g.charAt(i) == '*') {
                        i++;
                        if (i < n && g.charAt(i) == '/') {
                            i++;
                            r.append("(?:.*/)?");
                        } else {
                            r.append(".*");
                        }
                    } else {
                        r.append("[^/]*");
                    }
                    break;
                case '?':
                    r.append('.');
                    break;
                case '[': {
                    int j = i;
                    boolean neg = false;
                    if (j < n && g.charAt(j) == '!') {
                        neg = true;
                        j++;
                    }
                    int start = j;
                    if (j < n && g.charAt(j) == ']') {
                        j++;
                    }
                    int k = g.indexOf(']', j);
                    if (k < 0) {
                        r.append(PyRegex.lit('['));
                        break;
                    }
                    String content = g.substring(start, k);
                    r.append(neg ? "[^" : "[");
                    for (int x = 0; x < content.length(); x++) {
                        char ch = content.charAt(x);
                        if (x + 2 < content.length() && content.charAt(x + 1) == '-') {
                            r.append(PyRegex.lit(ch)).append('-').append(PyRegex.lit(content.charAt(x + 2)));
                            x += 2;
                        } else {
                            r.append(PyRegex.lit(ch));
                        }
                    }
                    r.append(']');
                    i = k + 1;
                    break;
                }
                case '{':
                    depth++;
                    r.append("(?:");
                    break;
                case '}':
                    if (depth > 0) {
                        depth--;
                        r.append(')');
                    } else {
                        r.append(PyRegex.lit('}'));
                    }
                    break;
                case ',':
                    r.append(depth > 0 ? "|" : PyRegex.lit(','));
                    break;
                case '\\':
                    if (i < n) {
                        r.append(PyRegex.lit(g.charAt(i++)));
                    } else {
                        r.append(PyRegex.lit('\\'));
                    }
                    break;
                default:
                    r.append(PyRegex.lit(c));
            }
        }
        if (depth > 0) {
            throw HgInputException.invalid("invalid pattern (" + kind + "): " + shown);
        }
        return r.toString();
    }
}
