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
package io.github.search5.hg4j.internal.exchange;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Streaming writer for changegroup versions 01 to 03.
 *
 * <p>Sections are started with {@link #startSegment} in the order changelog, manifest, files. Missing earlier sections are
 * written as empty groups.
 *
 * @apiNote Not thread safe. Only {@link #finish} writes the final chunk, so a writer that failed midway and never called
 *     {@code finish} cannot look like a complete changegroup.
 * @implNote Version 03 always writes an empty tree-section end chunk between the manifest and the files. The delta data length
 *     must match the declared length exactly, otherwise the receiver's framing would be corrupt.
 */
public final class ChangegroupWriter {
    /** Source that writes the delta data, which must be exactly the declared length. */
    @FunctionalInterface
    public interface DeltaSource {
        /** Writes the delta data to {@code out}. */
        void writeTo(OutputStream out) throws IOException;
    }

    private enum Stage { START, CHANGELOG, MANIFEST, FILES }

    private final OutputStream out;
    private final int version;
    private final int headerLength;
    private Stage stage = Stage.START;
    private boolean groupOpen;

    /**
     * Creates a writer.
     *
     * @param out the destination
     * @param version the changegroup version, 1 to 3
     * @throws IllegalArgumentException if the version is not 1, 2 or 3
     */
    public ChangegroupWriter(OutputStream out, int version) {
        if (version < 1 || version > 3) {
            throw new IllegalArgumentException("changegroup version " + version);
        }
        this.out = out;
        this.version = version;
        this.headerLength = version == 1 ? 80 : version == 2 ? 100 : 102;
    }

    private void emptyChunk() throws IOException {
        out.write(new byte[4]);
    }

    private void closeGroup() throws IOException {
        if (groupOpen) {
            emptyChunk();
            groupOpen = false;
        }
    }

    /**
     * Starts the next section, closing the previous one and filling any skipped earlier section with an empty group.
     *
     * @param segment the section to start
     * @throws IllegalStateException if the sections are out of order
     * @throws IOException if writing fails
     */
    public void startSegment(Segment segment) throws IOException {
        switch (segment.kind()) {
            case CHANGELOG -> {
                if (stage != Stage.START) {
                    throw new IllegalStateException("changelog segment must come first");
                }
                stage = Stage.CHANGELOG;
                groupOpen = true;
            }
            case MANIFEST -> {
                if (stage == Stage.START) {
                    startSegment(new Segment(Segment.Kind.CHANGELOG, new byte[0]));
                }
                if (stage != Stage.CHANGELOG) {
                    throw new IllegalStateException("manifest segment out of order");
                }
                closeGroup();
                stage = Stage.MANIFEST;
                groupOpen = true;
            }
            case FILE -> {
                if (stage == Stage.START || stage == Stage.CHANGELOG) {
                    startSegment(new Segment(Segment.Kind.MANIFEST, new byte[0]));
                }
                closeGroup();
                if (stage == Stage.MANIFEST) {
                    if (version == 3) {
                        emptyChunk(); // end chunk of the (empty) tree section
                    }
                    stage = Stage.FILES;
                }
                writeChunk(segment.name());
                groupOpen = true;
            }
            default -> throw new IllegalStateException();
        }
    }

    private void writeChunk(byte[] data) throws IOException {
        writeInt(data.length + 4L);
        out.write(data);
    }

    private void writeInt(long v) throws IOException {
        out.write((int) (v >>> 24));
        out.write((int) (v >>> 16));
        out.write((int) (v >>> 8));
        out.write((int) v);
    }

    /**
     * Writes one entry.
     *
     * @param node the node id
     * @param p1 the first parent
     * @param p2 the second parent
     * @param base the delta base (not written for version 01)
     * @param linknode the node of the owning changeset
     * @param flags the revision flags (written for version 03 only)
     * @param deltaLength the exact number of delta bytes {@code source} writes
     * @param source writes the delta data
     * @throws BundleException with reason {@code LIMIT} if the chunk would reach 2 GiB
     * @throws IOException if the written length differs from {@code deltaLength}, or writing fails
     * @throws IllegalStateException if no section is open
     */
    public void addDelta(byte[] node, byte[] p1, byte[] p2, byte[] base, byte[] linknode, int flags, long deltaLength,
            DeltaSource source) throws IOException {
        if (!groupOpen) {
            throw new IllegalStateException("no segment is open");
        }
        long total = 4L + headerLength + deltaLength;
        if (deltaLength < 0 || total >= (1L << 31)) {
            throw new BundleException(BundleException.Reason.LIMIT, "revision is too large for a changegroup chunk");
        }
        writeInt(total);
        out.write(node);
        out.write(p1);
        out.write(p2);
        if (version == 1) {
            out.write(linknode);
        } else {
            out.write(base);
            out.write(linknode);
        }
        if (version == 3) {
            out.write(flags >> 8);
            out.write(flags);
        }
        Counting c = new Counting(out);
        source.writeTo(c);
        if (c.count != deltaLength) {
            throw new IOException("delta length mismatch: declared " + deltaLength + ", wrote " + c.count);
        }
    }

    /** Writes one entry whose delta data is already in memory. */
    public void addDelta(byte[] node, byte[] p1, byte[] p2, byte[] base, byte[] linknode, int flags, byte[] delta)
            throws IOException {
        addDelta(node, p1, p2, base, linknode, flags, delta.length, o -> o.write(delta));
    }

    /** Writes the final chunk, filling any missing section with an empty group. */
    public void finish() throws IOException {
        if (stage == Stage.START || stage == Stage.CHANGELOG) {
            startSegment(new Segment(Segment.Kind.MANIFEST, new byte[0]));
        }
        closeGroup();
        if (stage == Stage.MANIFEST) {
            if (version == 3) {
                emptyChunk();
            }
            stage = Stage.FILES;
        }
        emptyChunk(); // end of the file sections
    }

    /** Output stream that counts the bytes passed through. */
    private static final class Counting extends OutputStream {
        private final OutputStream out;
        long count;

        Counting(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            count += len;
        }
    }
}
