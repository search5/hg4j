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
package io.github.search5.hg4j.internal.push;

import io.github.search5.hg4j.internal.common.ByteBlocks;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Collects the output that goes into a response, within a limit.
 *
 * <p>Beyond 16 MiB in total nothing more is stored and {@link #exceeded()} turns true, so that the caller can refuse the request.
 * The output can be tagged with the bundle2 part it belongs to.
 *
 * @implNote All methods are synchronized because hook output may arrive from other threads. Bytes are kept in blocks
 *     ({@link ByteBlocks}) and written out without an intermediate copy.
 */
final class ResponseOutput extends OutputStream implements io.github.search5.hg4j.internal.hooks.LimitedOutput {
    private static final int LIMIT = 16 << 20;
    private final ByteBlocks buf = new ByteBlocks();
    private boolean truncated;
    /** Points where the part changes: {start offset, part id (negative for outside any part)}. */
    private final List<long[]> marks = new ArrayList<>();

    /** A section {@code [from, to)} of the collected output. */
    record Range(int from, int to) {}

    /** Declares the part that the output from now on belongs to. */
    synchronized void part(long id) {
        marks.add(new long[] {buf.size(), id});
    }

    /** Returns the output sections per part in order of first appearance; output outside any part is collected under -1. Write the bytes with {@link #write(OutputStream, Range)}. */
    synchronized Map<Long, List<Range>> byPart() {
        Map<Long, List<Range>> m = new LinkedHashMap<>();
        int from = 0;
        long id = -1;
        for (int i = 0; i <= marks.size(); i++) {
            int to = i < marks.size() ? (int) marks.get(i)[0] : buf.size();
            if (to > from) {
                m.computeIfAbsent(id < 0 ? -1 : id, k -> new ArrayList<>()).add(new Range(from, to));
            }
            from = to;
            if (i < marks.size()) {
                id = marks.get(i)[1];
            }
        }
        return m;
    }

    @Override
    public synchronized void write(int b) {
        if (buf.size() < LIMIT) {
            buf.write(b);
        } else {
            truncated = true;
        }
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) {
        int room = LIMIT - buf.size();
        if (room >= len) {
            buf.write(b, off, len);
        } else {
            if (room > 0) {
                buf.write(b, off, room);
            }
            truncated = true;
        }
    }

    @Override
    public synchronized boolean exceeded() {
        return truncated;
    }

    synchronized int size() {
        return buf.size();
    }

    synchronized int lastByte() {
        return buf.last();
    }

    synchronized void write(OutputStream out, Range r) throws IOException {
        buf.writeTo(out, r.from(), r.to());
    }

    /** Writes everything collected, without a copy. */
    synchronized void writeAll(OutputStream out) throws IOException {
        buf.writeTo(out);
    }
}
