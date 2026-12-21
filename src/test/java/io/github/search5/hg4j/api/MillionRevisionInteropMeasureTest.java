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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.internal.TestHg;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Reads a one-million-revision repository both ways: one built by real hg and one built by this library, each read by the other. The input is a
 * changegroup 1 bundle without file changes (including branches and merges), built here in the specified format.
 */
@Tag("measure")
class MillionRevisionInteropMeasureTest {
    private static final int COUNT = 1_000_000;

    /** Writes the bundle and returns the hex node of the last changeset. */
    private static String writeBundle(Path file) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-1");
        byte[] none = new byte[20];
        List<byte[]> nodes = new ArrayList<>(COUNT);
        byte[] previous = new byte[0];
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
            out.writeBytes("HG10UN");
            for (int i = 0; i < COUNT; i++) {
                byte[] p1 = i == 0 ? none : nodes.get(i - 1);
                byte[] p2 = none;
                if (i > 10 && i % 1000 == 500) {
                    p1 = nodes.get(i - 5);
                }
                if (i > 10 && i % 1000 == 503) {
                    p2 = nodes.get(i - 4);
                }
                byte[] text = ("0".repeat(40) + "\nu" + (i % 7) + "\n" + i + " 0\n\nrev " + i)
                        .getBytes(StandardCharsets.US_ASCII);
                boolean ordered = java.util.Arrays.compareUnsigned(p1, p2) <= 0;
                sha.update(ordered ? p1 : p2);
                sha.update(ordered ? p2 : p1);
                byte[] node = sha.digest(text);
                out.writeInt(4 + 80 + 12 + text.length);
                out.write(node);
                out.write(p1);
                out.write(p2);
                out.write(node);
                out.writeInt(0);
                out.writeInt(previous.length);
                out.writeInt(text.length);
                out.write(text);
                nodes.add(node);
                previous = text;
            }
            out.writeInt(0);
            out.writeInt(0);
            out.writeInt(0);
        }
        return java.util.HexFormat.of().formatHex(nodes.get(COUNT - 1));
    }

    private static String hg(Path cwd, String... args) throws Exception {
        var out = TestHg.run(cwd, args);
        assertThat(out.rc()).as(out.out()).isZero();
        return out.out();
    }

    private static void readAll(Path repo, String tip) throws Exception {
        long started = System.nanoTime();
        try (Hg h = Hg.open(repo)) {
            assertThat(h.tip().call().toString()).contains(tip);
            long count = 0;
            try (var cursor = h.log().setStart(h.tip().call()).call()) {
                for (var ignored : cursor) {
                    count++;
                }
            }
            assertThat(count).isGreaterThan(COUNT - 5000L); // ancestors of tip: changesets beside a branch also enter through merges
        }
        System.out.println("read " + repo.getFileName() + " " + (System.nanoTime() - started) / 1_000_000 + " ms");
    }

    @Test
    void bothDirectionsReadAMillionRevisions() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path dir = SafeFiles.newTempDir("million-");
        try {
            Path bundle = dir.resolve("m.hg");
            String tip = writeBundle(bundle);
            hg(dir, "init", "theirs");
            Path theirs = dir.resolve("theirs");
            hg(theirs, "unbundle", "-q", bundle.toString());
            readAll(theirs, tip);

            hg(dir, "init", "ours");
            Path ours = dir.resolve("ours");
            long started = System.nanoTime();
            try (Hg h = Hg.open(ours)) {
                h.unbundle().setSource(bundle).call();
            }
            System.out.println("unbundle " + (System.nanoTime() - started) / 1_000_000 + " ms");
            readAll(ours, tip);
            assertThat(hg(ours, "log", "-r", "tip", "-T", "{rev} {node}")).isEqualTo((COUNT - 1) + " " + tip);
            assertThat(hg(ours, "log", "-T", "{node}\n")).isEqualTo(hg(theirs, "log", "-T", "{node}\n"));
            hg(ours, "verify", "-q");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
