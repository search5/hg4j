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

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rewrites configuration syntax error messages between the two layers that carry them.
 *
 * <p>The internal message names the <b>full path</b> of the file that was opened, as Mercurial does
 * ({@code config error at <path>:<line>: <line text>}). The message of an exception given to the application never carries the
 * server's full path: only the file name (last component) is kept, and a password on the offending line is replaced by
 * {@code ***}. The full path stays in the log only.
 *
 * @apiNote This is a security measure: absolute server paths and secrets in configuration lines are not exposed to API callers.
 */
public final class ConfigErrorText {
    private static final String PREFIX = "config error at ";
    /** Start of a reason text that this library produces after the file name, with or without a line number; not confused with a {@code ": "} inside a directory name. */
    private static final Pattern OWN_REASON = Pattern.compile(
            "(:\\d+)?: (?=cyclic %include of |%include nested too deeply |file exceeds the size limit |line exceeds the length limit "
                    + "|value exceeds the length limit|the config files read in one load |cannot include )");
    private static final Pattern LINE = Pattern.compile("(:\\d+): ");
    private static final Pattern INCLUDE = Pattern.compile("^cannot include (.+) \\(([A-Za-z ]+)\\)$", Pattern.DOTALL);
    private static final Pattern SECRET_WORD = Pattern.compile("(?i)(password|passwd|passphrase)(?=.*\\S)");
    private static final Pattern URL_PASSWORD = Pattern.compile("(://[^/\\s:@]*:)[^/\\s]*@");

    private ConfigErrorText() {}

    /**
     * Converts an internal configuration error message to the application layer.
     *
     * @param message the internal message; may be {@code null}
     * @return the message with every path reduced to its file name and secrets masked; a message that does not start with
     *     {@code config error at } is returned unchanged
     * @implNote Locating the end of the file part is the hard step, because directory names may contain {@code ": "} or
     *     {@code ":<digits>: "}. The reason text of this library is matched first; otherwise the first {@code :<line>: } whose
     *     preceding text is an existing regular file wins, then the first such position.
     */
    public static String forApplication(String message) {
        if (message == null || !message.startsWith(PREFIX)) {
            return message;
        }
        String body = message.substring(PREFIX.length());
        Matcher m = OWN_REASON.matcher(body);
        if (!m.find()) {
            m = lineHead(body);
            if (m == null) {
                int colon = body.indexOf(": ");
                return colon < 0 ? message : PREFIX + nameOf(body.substring(0, colon)) + body.substring(colon);
            }
        }
        String file = body.substring(0, m.start());
        String name = nameOf(file);
        String line = m.group(1) == null ? "" : m.group(1);
        String rest = body.substring(m.end());
        Matcher inc = INCLUDE.matcher(rest);
        if (inc.matches()) {
            rest = "cannot include " + nameOf(inc.group(1)) + " (" + inc.group(2) + ")";
        } else if (rest.startsWith("cyclic %include of ")) {
            rest = "cyclic %include of " + nameOf(rest.substring("cyclic %include of ".length()));
        } else {
            rest = masked(rest);
        }
        return PREFIX + name + line + ": " + rest;
    }

    /** Finds the {@code <file>:<line>: } position: the first one whose prefix is a real file, else the first one, else {@code null}. */
    private static Matcher lineHead(String body) {
        Matcher m = LINE.matcher(body);
        while (m.find()) {
            if (isFile(body.substring(0, m.start()))) {
                return m;
            }
        }
        Matcher first = LINE.matcher(body);
        return first.find() ? first : null;
    }

    private static boolean isFile(String path) {
        try {
            return Files.isRegularFile(Path.of(path));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    private static String masked(String line) {
        String out = URL_PASSWORD.matcher(line).replaceAll("$1***@");
        Matcher w = SECRET_WORD.matcher(out);
        return w.find() ? out.substring(0, w.end()) + " ***" : out;
    }

    private static String nameOf(String path) {
        try {
            Path n = Path.of(path).getFileName();
            return n == null ? path : n.toString();
        } catch (InvalidPathException e) {
            int slash = path.lastIndexOf('/');
            return slash < 0 ? path : path.substring(slash + 1);
        }
    }
}
