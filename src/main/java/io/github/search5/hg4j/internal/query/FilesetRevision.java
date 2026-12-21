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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.internal.common.Filesets;
import io.github.search5.hg4j.internal.sig.ProducedStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The single revision that a {@code set:} fileset expression evaluates against.
 *
 * <p>It follows the query scope of its {@link Query} (whether secret changesets are included). Read failures are thrown as
 * {@link UncheckedIOException} wrapping the original exception.
 *
 * @implNote The manifest and the parent revision are loaded lazily and cached. A copy source counts only if the source exists in
 *     the first parent and the copy target does not; {@link #resolve} accepts a single name, not a revset expression.
 */
final class FilesetRevision implements Filesets.Revision {
    private final Query q;
    private final int rev;
    private @Nullable ManifestText manifest;

    FilesetRevision(Query q, int rev) {
        this.q = q;
        this.rev = rev;
    }

    @FunctionalInterface
    private interface Read<T> {
        T get() throws IOException;
    }

    private static <T> T read(Read<T> r) {
        try {
            return r.get();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private ManifestText manifest() {
        ManifestText m = manifest;
        if (m == null) {
            m = read(() -> q.mf(rev));
            manifest = m;
        }
        return m;
    }

    @Override
    public List<byte[]> paths() {
        ManifestText m = manifest();
        List<byte[]> out = new ArrayList<>();
        for (int line = 0; line < m.length(); line = m.next(line)) {
            out.add(m.path(line));
        }
        return out;
    }

    @Override
    public String flag(byte[] path) {
        ManifestText m = manifest();
        int line = m.find(path);
        char f = line < 0 ? 0 : m.flag(line);
        return f == 0 ? "" : String.valueOf(f);
    }

    @Override
    public long size(byte[] path) throws IOException {
        return q.size(rev, path);
    }

    @Override
    public InputStream open(byte[] path) {
        return new ProducedStream(out -> q.cat(rev, path, out));
    }

    @Override
    public String contentId(byte[] path) {
        ManifestText m = manifest();
        int line = m.find(path);
        return line < 0 ? "" : m.nodeHex(line);
    }

    @Override
    public byte @Nullable [] copySource(byte[] path) {
        Query.CopyInfo c = read(() -> q.copySource(rev, path));
        if (c == null) {
            return null;
        }
        // Only a copy whose source exists in the first parent is a copy of this revision (compared with the first parent).
        ManifestText p = ((FilesetRevision) parent()).manifest();
        return p.find(path) < 0 && p.find(c.path()) >= 0 ? c.path() : null;
    }

    private @Nullable FilesetRevision parent;

    @Override
    public Filesets.Revision parent() {
        FilesetRevision p = parent;
        if (p == null) {
            int first = rev < 0 ? -1 : q.state().revlog().p1(rev);
            p = new FilesetRevision(q, first);
            parent = p;
        }
        return p;
    }

    @Override
    public Filesets.Revision resolve(String name) {
        // Accepts one name only, not a revset expression.
        return new FilesetRevision(q, read(() -> q.resolve(new String(name.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8)))
                .rev());
    }
}
