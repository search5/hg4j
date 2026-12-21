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
package io.github.search5.hg4j.internal.config;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.common.FileIdentity;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import org.jspecify.annotations.Nullable;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses the syntax of configuration files.
 *
 * <p>The reader streams a file line by line and stores the result directly in a {@link ConfigSet}. A leading UTF-8 byte order
 * mark is ignored. A line ends with {@code \n}, {@code \r\n} or a lone {@code \r}. Supported constructs are
 * {@code [section]} headers, {@code name = value} items, continuation lines (indented), {@code #} and {@code ;} comments,
 * {@code %include} and {@code %unset}.
 *
 * @apiNote Hard limits protect the server from hostile files: {@link #MAX_FILE_BYTES} per file, {@link #MAX_TOTAL_BYTES} and
 *     {@link #MAX_FILES} per load (counting every include), {@link #MAX_INCLUDE_DEPTH} levels of include,
 *     {@link #MAX_LINE_CHARS} per line and {@link #MAX_VALUE_CHARS} per value including its continuation lines. Exceeding one
 *     fails with kind {@code CONFIG}.
 * @implNote Instances are single use per load and not thread safe. Files that are currently being read are tracked by file
 *     identity rather than by spelling, so a symbolic link or a different path to the same file is also detected as a cycle.
 */
final class ConfigFileReader {
    /** Maximum {@code %include} nesting depth. Mercurial 7.2 accepts 200 and dies at 400 on its recursion limit; this implementation allows 200. */
    static final int MAX_INCLUDE_DEPTH = 200;
    /** Size limit of one configuration file in bytes (16 MiB). */
    static final long MAX_FILE_BYTES = 16L << 20;
    /** Byte limit over all files of one load, includes counted every time; stops a file that includes the same file many times from growing without bound (64 MiB). */
    static final long MAX_TOTAL_BYTES = 64L << 20;
    /** Limit on the number of files opened in one load, includes counted. */
    static final int MAX_FILES = 10_000;
    /** Length limit of one line in characters (1 Mi). */
    static final int MAX_LINE_CHARS = 1 << 20;
    /** Length limit of one value including its continuation lines, in characters (4 Mi). */
    static final int MAX_VALUE_CHARS = 4 << 20;

    private static final Pattern INCLUDE = Pattern.compile("%include\\s+(.*)");
    private static final Pattern UNSET = Pattern.compile("%unset\\s+(.*)");

    private final ConfigSet target;
    /** False when parsing a plain text: {@code %include} is then a syntax error and never opens a file. */
    private final boolean includes;
    private final Map<String, String> env;
    private final Function<String, @Nullable String> homeOf;
    /** Identities of the files being read now (compared as files, not by spelling). */
    private final Deque<Object> including = new ArrayDeque<>();
    private long totalBytes;
    private int filesOpened;
    private boolean mustRead;

    ConfigFileReader(ConfigSet target, Map<String, String> env, Function<String, @Nullable String> homeOf) {
        this(target, env, homeOf, true);
    }

    private ConfigFileReader(ConfigSet target, Map<String, String> env, Function<String, @Nullable String> homeOf, boolean includes) {
        this.includes = includes;
        this.target = target;
        this.env = env;
        this.homeOf = homeOf;
    }

    /**
     * Parses a configuration text that does not come from a file, such as a {@code .hglfs} stored in a repository.
     *
     * @param text the text
     * @param name the name used in error messages, for example {@code .hglfs}
     * @return the parsed settings
     * @throws RepoFormatException with kind {@code CONFIG} on a syntax error
     * @implNote Line splitting and indentation are the same as for files (Mercurial 7.2 behaves so). {@code %include} is an
     *     error and opens nothing. A leading UTF-8 byte order mark is ignored.
     */
    static ConfigSet parseText(String text, String name) throws RepoFormatException {
        ConfigSet set = new ConfigSet();
        try (BufferedReader in = new BufferedReader(new java.io.StringReader(text))) {
            new ConfigFileReader(set, Map.of(), h -> null, false).parse(Path.of(name), in);
        } catch (RepoFormatException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalStateException(e); // cannot happen while reading an in-memory string
        }
        return set;
    }

    /**
     * Extracts the section name from a header line.
     *
     * @implNote The name is the text before the last {@code ]} in the part that precedes a second {@code [}, and it must not be
     *     empty. Text after the closing {@code ]} is ignored. As observed on Mercurial 7.2, the name of {@code [b]]} is
     *     {@code b]}. Returns {@code null} when the line is not a header.
     */
    static @Nullable String sectionName(String line) {
        if (line.isEmpty() || line.charAt(0) != '[') {
            return null;
        }
        int open2 = line.indexOf('[', 1);
        int close = line.lastIndexOf(']', (open2 < 0 ? line.length() : open2) - 1);
        return close < 2 ? null : line.substring(1, close);
    }

    /**
     * Reads a repository configuration file.
     *
     * @implNote An I/O failure while reading is a {@code CONFIG} error here (unlike the lenient top-level files), so that access
     *     control and hook settings are never dropped silently.
     */
    void readRepositoryFile(Path file) throws RepoFormatException {
        mustRead = true;
        try {
            readTopLevel(file);
        } finally {
            mustRead = false;
        }
    }

    /** Reads a top-level (system or user) file. A file that is absent or unreadable is skipped silently. */
    void readTopLevel(Path file) throws RepoFormatException {
        if (Files.isRegularFile(file) && Files.isReadable(file)) {
            read(file.normalize());
        }
    }

    private void read(Path file) throws RepoFormatException {
        Object identity = identityOf(file);
        if (including.contains(identity)) {
            throw new RepoFormatException(HgErrorKind.CONFIG, "config error at " + file + ": cyclic %include of " + file);
        }
        if (including.size() >= MAX_INCLUDE_DEPTH) {
            throw new RepoFormatException(HgErrorKind.CONFIG, "config error at " + file + ": %include nested too deeply (limit "
                    + MAX_INCLUDE_DEPTH + ")");
        }
        long size = fileSize(file);
        if (size > MAX_FILE_BYTES) {
            throw new RepoFormatException(HgErrorKind.CONFIG, "config error at " + file + ": file exceeds the size limit ("
                    + (MAX_FILE_BYTES >> 20) + " MiB)");
        }
        totalBytes += size;
        if (totalBytes > MAX_TOTAL_BYTES || ++filesOpened > MAX_FILES) {
            throw new RepoFormatException(HgErrorKind.CONFIG, "config error at " + file
                    + ": the config files read in one load exceed the size or count limit");
        }
        including.push(identity);
        try (BufferedReader in = new BufferedReader(new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8))) {
            parse(file, in);
        } catch (RepoFormatException e) {
            throw e;
        } catch (java.nio.file.NoSuchFileException e) {
            // vanished while reading: same as an absent file
        } catch (IOException e) {
            if (mustRead) {
                throw new RepoFormatException(HgErrorKind.CONFIG, "config error: cannot read the repository config file "
                        + file.getFileName());
            }
        } finally {
            including.pop();
        }
    }

    /** Falls back to the path when the identity cannot be read (the file vanished); the later read then treats it as absent. */
    private static Object identityOf(Path file) {
        try {
            return FileIdentity.of(file);
        } catch (IOException e) {
            return file;
        }
    }

    private static long fileSize(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0; // vanished: the read below treats it as absent
        }
    }

    private void parse(Path file, BufferedReader in) throws IOException {
        String section = "";
        String openName = null; // the item just before, which may receive continuation lines
        int openLen = 0;
        StringBuilder continued = null; // value of an item with continuation lines; stored once when closed, because appending per line would be quadratic
        int lineNo = 0;
        StringBuilder sb = new StringBuilder();
        boolean more = true;
        while (more) {
            String line = nextLine(in, sb, file);
            if (line == null) {
                break;
            }
            lineNo++;
            if (lineNo == 1 && line.startsWith("﻿")) {
                line = line.substring(1);
            }
            if (openName != null && isIndented(line) && !isBlank(line)) {
                openLen += line.length();
                if (openLen > MAX_VALUE_CHARS) {
                    throw new RepoFormatException(HgErrorKind.CONFIG, "config error at " + file + ":" + lineNo
                            + ": value exceeds the length limit");
                }
                if (continued == null) {
                    String head = target.get(section, openName);
                    continued = new StringBuilder(head == null ? "" : head);
                }
                continued.append('\n').append(strip(line));
                continue;
            }
            char first = line.isEmpty() ? 0 : line.charAt(0);
            if (first == '#' || first == ';') {
                continue;
            }
            if (continued != null) {
                target.extend(section, openName, continued.toString());
                continued = null;
            }
            if (isBlank(line)) {
                openName = null;
                continue;
            }
            if (isIndented(line)) {
                throw lineError(file, lineNo, line, first == ' ');
            }
            openName = null;
            if (first == '[') {
                String name = sectionName(line);
                if (name == null) {
                    throw lineError(file, lineNo, line, false);
                }
                section = name;
            } else if (first == '%') {
                handleDirective(file, lineNo, line, section);
            } else {
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    throw lineError(file, lineNo, line, false);
                }
                String name = stripEnd(line.substring(0, eq));
                target.set(section, name, strip(line.substring(eq + 1)));
                openName = name;
                openLen = line.length();
            }
        }
        if (continued != null) {
            target.extend(section, openName, continued.toString());
        }
    }

    private void handleDirective(Path file, int lineNo, String line, String section) throws IOException {
        String text = stripEnd(line);
        Matcher inc = INCLUDE.matcher(text);
        if (inc.matches() && includes) {
            include(file, lineNo, inc.group(1).strip());
            return;
        }
        Matcher un = UNSET.matcher(text);
        if (un.matches()) {
            target.unset(section, un.group(1).strip());
            return;
        }
        throw lineError(file, lineNo, line, false);
    }

    private void include(Path file, int lineNo, String written) throws IOException {
        String expanded = ConfigPaths.expand(written, env, homeOf);
        Path inc;
        try {
            inc = ConfigPaths.resolveFrom(file.getParent(), expanded);
        } catch (java.nio.file.InvalidPathException e) {
            return; // text that cannot be a file name (NUL and the like) is skipped like a missing file
        }
        if (Files.isDirectory(inc)) {
            throw new RepoFormatException(HgErrorKind.CONFIG,
                    "config error at " + file + ":" + lineNo + ": cannot include " + expanded + " (Is a directory)");
        }
        if (!Files.exists(inc)) {
            if (crossesFile(inc)) {
                throw new RepoFormatException(HgErrorKind.CONFIG,
                        "config error at " + file + ":" + lineNo + ": cannot include " + expanded + " (Not a directory)");
            }
            return;
        }
        if (!Files.isReadable(inc)) {
            throw new RepoFormatException(HgErrorKind.CONFIG,
                    "config error at " + file + ":" + lineNo + ": cannot include " + expanded + " (Permission denied)");
        }
        read(inc.normalize());
    }

    /** Tells whether a non-directory sits in the middle of the path. A merely missing intermediate directory does not count. */
    private static boolean crossesFile(Path p) {
        for (Path up = p.getParent(); up != null; up = up.getParent()) {
            if (Files.exists(up)) {
                return !Files.isDirectory(up);
            }
        }
        return false;
    }

    private static RepoFormatException lineError(Path file, int lineNo, String line, boolean leadingSpace) {
        String shown = stripEnd(line);
        String text = leadingSpace ? "unexpected leading whitespace: " + shown : shown;
        return new RepoFormatException(HgErrorKind.CONFIG, "config error at " + file + ":" + lineNo + ": " + text);
    }

    /**
     * Reads the next line, or returns {@code null} at the end of the file.
     *
     * @implNote A line ends with {@code \n}, {@code \r\n} or a lone {@code \r}; Mercurial 7.2 also splits and counts lines at a lone
     *     {@code \r} in configuration files. Form feed, vertical tab, 0x1c and NEL do not end a line.
     */
    private static String nextLine(BufferedReader in, StringBuilder sb, Path file) throws IOException {
        sb.setLength(0);
        int c = in.read();
        if (c < 0) {
            return null;
        }
        while (c >= 0 && c != '\n' && c != '\r') {
            sb.append((char) c);
            if (sb.length() > MAX_LINE_CHARS) {
                throw new RepoFormatException(HgErrorKind.CONFIG, "config error at " + file + ": line exceeds the length limit ("
                        + (MAX_LINE_CHARS >> 10) + " KiB)");
            }
            c = in.read();
        }
        if (c == '\r') {
            in.mark(1);
            if (in.read() != '\n') {
                in.reset();
            }
        }
        return sb.toString();
    }

    /**
     * Tells whether a line is indented, which makes it a continuation line: it starts with a space, tab, form feed or
     * vertical tab (the same for configuration files and {@code .hglfs} on Mercurial 7.2). The error text
     * "unexpected leading whitespace" is added only when the line starts with a space.
     */
    private static boolean isIndented(String line) {
        return !line.isEmpty() && isWs(line.charAt(0));
    }

    private static boolean isWs(char c) {
        return c == ' ' || (c >= '\t' && c <= '\r');
    }

    private static boolean isBlank(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!isWs(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static String strip(String s) {
        int b = 0;
        while (b < s.length() && isWs(s.charAt(b))) {
            b++;
        }
        return stripEnd(s.substring(b));
    }

    private static String stripEnd(String s) {
        int e = s.length();
        while (e > 0 && isWs(s.charAt(e - 1))) {
            e--;
        }
        return s.substring(0, e);
    }
}
