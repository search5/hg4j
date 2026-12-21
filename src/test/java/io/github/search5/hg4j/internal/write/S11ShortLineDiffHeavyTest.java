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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.DiffStream;
import io.github.search5.hg4j.model.FileDiff;
import io.github.search5.hg4j.query.DiffBody;
import io.github.search5.hg4j.query.DiffLimitKind;
import io.github.search5.hg4j.query.DiffLimits;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * S11 DF-30 to DF-33: a diff of a very large file made of extremely short lines (about 67 million 4-byte lines, 256 MiB) never
 * lets an {@code OutOfMemoryError} escape under {@code -Xmx256m}, whatever the limits. With the default limits the file is
 * reported as too large by size; with only a line-count limit it is reported by line count; with no limits at all the heap
 * really runs out and the result is {@code HEAP}, after which the JVM is still usable. The repository is created with
 * {@link RepoBuilder}, which runs {@code hg init}; tagged {@code heavy}.
 */
@Tag("heavy")
class S11ShortLineDiffHeavyTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static DiffBody.TooLarge firstBody(Hg h, NodeId node, DiffLimits limits) throws Exception {
        List<FileDiff> got = new ArrayList<>();
        try (DiffStream s = h.diff().setChangeset(node).setLimits(limits).call()) {
            for (FileDiff f : s) {
                got.add(f);
                break;
            }
        }
        assertThat(got).hasSize(1);
        return (DiffBody.TooLarge) got.get(0).body();
    }

    /** A diff of 4-byte lines reports a limit kind under every limit setting instead of throwing {@code OutOfMemoryError}. */
    @Test
    void fourByteLinesNeverEscapeAsOutOfMemory() throws Exception {
        RepoBuilder b = new RepoBuilder();
        Path content = Files.createTempFile(b.root.getParent(), "s11short", ".txt");
        try {
            long length = 256L << 20;
            byte[] block = "abc\n".repeat(1 << 16).getBytes(StandardCharsets.US_ASCII);
            try (OutputStream out = Files.newOutputStream(content)) {
                for (long done = 0; done < length; done += block.length) {
                    out.write(block);
                }
            }
            b.commitBigFile("short.txt", content, length, -1, 1L);
            Files.delete(content);
            try (Hg h = Hg.open(b.root, options())) {
                NodeId node = h.tip().call();
                DiffBody.TooLarge dflt = firstBody(h, node, DiffLimits.defaults());
                assertThat(dflt.limit()).as("기본 상한: 크기").isEqualTo(DiffLimitKind.SIDE_BYTES);
                DiffBody.TooLarge lines = firstBody(h, node, DiffLimits.builder().sideMaxBytes(null).lineMaxBytes(null).resultMaxBytes(null)
                        .resultMaxLines(null).requestTotalMaxBytes(null).requestTotalMaxLines(null).fileCountMax(null).sideMaxLines(1_250_000L).build());
                assertThat(lines.limit()).as("줄 수 상한만").isEqualTo(DiffLimitKind.SIDE_LINES);
                DiffBody.TooLarge none = firstBody(h, node, DiffLimits.builder().sideMaxBytes(null).sideMaxLines(null).lineMaxBytes(null)
                        .resultMaxBytes(null).resultMaxLines(null).requestTotalMaxBytes(null).requestTotalMaxLines(null).fileCountMax(null).build());
                assertThat(none.limit()).as("상한 없음: 힙").isEqualTo(DiffLimitKind.HEAP);
                assertThat(new byte[16 << 20]).as("힙이 다시 쓸 수 있다").hasSize(16 << 20);
            }
        } finally {
            Files.deleteIfExists(content);
            b.cleanup();
        }
    }
}
