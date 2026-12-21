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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgCursorException;
import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/**
 * When the history read by the tree's {@code setIncludeLastChange} is corrupt, {@code call()} succeeds and {@code
 * HgCursorException(CORRUPT)} is raised when that entry is received. The corrupt input is the compressed text of the oldest changelog
 * entry (the listing of the newest revision does not need it).
 */
class TreeLastChangeCursorErrorTest {
    /** First byte: unknown compression kind, zlib, zstd. The rest is text that cannot be decompressed. */
    @ParameterizedTest
    @ValueSource(ints = {0xfe, 'x', '('})
    void aBrokenOldChangesetSurfacesWhenTheEntryIsRead(int first) throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 가 없다");
        Path work = SafeFiles.newTempDir("treelast-");
        try {
            Path repo = work.resolve("r");
            S08VectorTest.hg(work, List.of("init", repo.toString()));
            for (String name : new String[] {"a", "b"}) {
                Files.writeString(repo.resolve(name), name + "\n");
                S08VectorTest.hg(work, List.of("-R", repo.toString(), "commit", "-Aqm", "add " + name, "-u", "t", "-d", "0 0"));
            }
            String tip = S08VectorTest.hg(work, List.of("-R", repo.toString(), "log", "-r", "tip", "-T", "{node}")).out().strip();
            Path index = repo.resolve(".hg/store/00changelog.i");
            Path data = repo.resolve(".hg/store/00changelog.d");
            boolean inline = !Files.exists(data);
            try (RandomAccessFile x = new RandomAccessFile(index.toFile(), "r");
                    RandomAccessFile f = new RandomAccessFile((inline ? index : data).toFile(), "rw")) {
                x.seek(8);
                byte[] junk = new byte[x.readInt()]; // stored length of the first revlog v1 entry
                java.util.Arrays.fill(junk, (byte) 0xfe);
                junk[0] = (byte) first;
                f.seek(inline ? 64 : 0); // text of the first entry: right after the 64-byte index if inline, otherwise the start of the .d file
                f.write(junk);
            }
            var node = io.github.search5.hg4j.NodeId.fromHex(tip);
            try (Hg h = Hg.open(repo)) {
                List<String> plain = new ArrayList<>();
                try (var c = h.tree().setRevision(node).call()) {
                    c.forEach(e -> plain.add(e.path()));
                }
                assertThat(plain).containsExactly("a", "b");
                assertThatThrownBy(() -> {
                    try (var c = h.tree().setRevision(node).setIncludeLastChange(true).call()) {
                        c.forEach(e -> { });
                    }
                }).isInstanceOfSatisfying(HgCursorException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT));
                // reading the same corrupt entry through log gives the same kind (00 1.7)
                assertThatThrownBy(() -> {
                    try (var c = h.log().setStart(node).call()) {
                        c.forEach(e -> { });
                    }
                }).satisfies(t -> assertThat(t instanceof HgCursorException x ? x.kind() : ((io.github.search5.hg4j.errors.HgException) t).kind())
                        .isEqualTo(HgErrorKind.CORRUPT));
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
