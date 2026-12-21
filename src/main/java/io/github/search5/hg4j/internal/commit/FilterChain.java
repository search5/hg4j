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
package io.github.search5.hg4j.internal.commit;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.common.FileMatcher;
import io.github.search5.hg4j.internal.common.FilePatterns;
import io.github.search5.hg4j.internal.common.HgInputException;
import io.github.search5.hg4j.spi.ContentFilter;
import io.github.search5.hg4j.spi.ContentFilters;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Applies the content filters that turn commit input into its stored form.
 *
 * <p>The application callbacks run in the order they were added, each on the files its pattern matches; the built-in line
 * ending conversion runs last. Content between steps is held in a {@link Spool}, so the heap does not grow with the content
 * size. {@link #close()} deletes all scratch files.
 *
 * @implNote The configuration sections {@code [encode]}, {@code [decode]} and {@code [patterns]} are not read; only the
 *     rules given in the request apply. Not thread safe. Content returned by {@link #apply} stays readable only until
 *     {@link #close()}.
 */
final class FilterChain implements AutoCloseable {
    private record Compiled(FileMatcher matcher, ContentFilter filter) {}

    private final List<Compiled> rules = new ArrayList<>();
    private final @Nullable EolRules eol;
    private final Path dir;
    private final List<Spool> spools = new ArrayList<>();

    /**
     * Compiles the rules of a request.
     *
     * @param filters the application filters; their patterns are compiled here
     * @param eol the built-in line ending rules, or {@code null} if the request did not enable them or there is no {@code .hgeol}
     * @param dir directory for scratch files
     * @throws CommitException with kind {@code USAGE} if a pattern is invalid
     */
    FilterChain(ContentFilters filters, @Nullable EolRules eol, Path dir) throws CommitException {
        this.eol = eol;
        this.dir = dir;
        for (ContentFilters.Rule r : filters.rules()) {
            rules.add(new Compiled(compile(r.pattern()), r.filter()));
        }
    }

    /**
     * Compiles a filter pattern.
     *
     * @param pattern the pattern in the form used by the include/exclude syntax
     * @return the matcher
     * @throws CommitException with kind {@code USAGE} if the pattern is invalid
     */
    static FileMatcher compile(String pattern) throws CommitException {
        try {
            return FilePatterns.includeExclude(null, List.of(pattern), List.of(), null);
        } catch (HgInputException e) {
            throw new CommitException(HgErrorKind.USAGE, "invalid content filter pattern: " + pattern);
        }
    }

    /** Returns whether any filter applies to the path; if not, the content is stored unchanged. */
    boolean touches(byte[] path) {
        if (eol != null) {
            return true;
        }
        for (Compiled c : rules) {
            if (c.matcher().matches(path)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Runs the content through all matching filters.
     *
     * @param path the file path in bytes
     * @param input the content to filter
     * @return content that can be read repeatedly; {@code input} itself if nothing changed it
     * @throws CommitException with kind {@code FILTER} if a callback fails (the cause is not kept in the message) or the line
     *     endings are inconsistent
     * @throws IOException if a scratch file cannot be written or the line ending step fails on I/O
     * @implNote The callback receives the path decoded as ISO-8859-1. The built-in line ending step reads its input twice
     *     (scan, then convert), so its input must be re-openable.
     */
    FileContent apply(byte[] path, FileContent input) throws IOException {
        String name = io.github.search5.hg4j.internal.common.TextDecoding.decode(path, java.nio.charset.StandardCharsets.ISO_8859_1);
        FileContent current = input;
        for (Compiled c : rules) {
            if (!c.matcher().matches(path)) {
                continue;
            }
            Spool out = new Spool(dir);
            spools.add(out);
            FileContent in = current;
            try (InputStream is = in.open()) {
                c.filter().apply(name, is, out);
            } catch (CommitException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                throw new CommitException(HgErrorKind.FILTER, "a content filter failed for " + name);
            }
            out.close();
            current = out::open;
        }
        if (eol != null) {
            Spool out = new Spool(dir);
            spools.add(out);
            FileContent in = current;
            boolean changed;
            try {
                changed = eol.apply(path, in::open, out);
            } catch (CommitException | RuntimeException e) {
                throw e;
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new CommitException(HgErrorKind.FILTER, "the line ending conversion failed for " + name);
            }
            out.close();
            if (changed) {
                current = out::open;
            }
        }
        return current;
    }

    @Override
    public void close() {
        for (Spool s : spools) {
            s.delete();
        }
        spools.clear();
    }
}
