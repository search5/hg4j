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
package io.github.search5.hg4j.model;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RepoPath;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;

/**
 * Implementation of {@link AnnotatedFile}, for library internal use.
 *
 * @implNote Line text is kept as one byte block plus a line-start table. Origins are kept as a table of objects
 *     created once per changeset plus a per-line index, so no object is created per line; at the 1.25 million
 *     line limit this costs three integers per line.
 */
public final class AnnotatedFileImpl extends AnnotatedFile {
    private final RepoPath path;
    private final NodeId revision;
    private final boolean binary;
    private final byte[] contents;
    private final int[] lineStart;
    private final AnnotateOrigin[] origins;
    private final int[] originOf;
    private final int[] originLine;

    /**
     * Creates the result. Intended for use by the library; the arrays are not copied.
     *
     * @param path requested path
     * @param revision node of the viewed revision
     * @param binary whether the file is binary and has no lines
     * @param contents whole content
     * @param lineStart start offset of each line, plus a final end offset
     * @param origins origin objects, one per originating changeset
     * @param originOf index into {@code origins} for each line
     * @param originLine origin line number for each line
     */
    public AnnotatedFileImpl(RepoPath path, NodeId revision, boolean binary, byte[] contents, int[] lineStart,
            AnnotateOrigin[] origins, int[] originOf, int[] originLine) {
        this.path = path;
        this.revision = revision;
        this.binary = binary;
        this.contents = contents;
        this.lineStart = lineStart;
        this.origins = origins;
        this.originOf = originOf;
        this.originLine = originLine;
    }

    @Override
    public RepoPath path() {
        return path;
    }

    @Override
    public NodeId revision() {
        return revision;
    }

    @Override
    public boolean isBinary() {
        return binary;
    }

    @Override
    public int lineCount() {
        return lineStart.length - 1;
    }

    @Override
    public byte[] contents() {
        return contents.clone();
    }

    private void check(int i) {
        if (i < 0 || i >= lineCount()) {
            throw new IndexOutOfBoundsException("line " + i + " of " + lineCount());
        }
    }

    @Override
    public byte[] lineBytes(int i) {
        check(i);
        return Arrays.copyOfRange(contents, lineStart[i], lineStart[i + 1]);
    }

    @Override
    public AnnotateOrigin origin(int i) {
        check(i);
        return origins[originOf[i]];
    }

    @Override
    public int originLine(int i) {
        check(i);
        return originLine[i];
    }

    @Override
    public List<AnnotatedLine> lines() {
        return new LineList();
    }

    private final class LineList extends AbstractList<AnnotatedLine> implements RandomAccess {
        @Override
        public AnnotatedLine get(int i) {
            check(i);
            return new AnnotatedLine(i, lineBytes(i), origins[originOf[i]], originLine[i]);
        }

        @Override
        public int size() {
            return lineCount();
        }
    }
}
