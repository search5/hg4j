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
package io.github.search5.hg4j.internal.fork;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Selecting the markers to copy from a long amend chain (markers stored in chronological order) takes time that does not grow quadratically with the chain length, and the selected markers are copied verbatim. */
class ForkMarkerClosureTest {
    private static final int CHAIN = 100_000;

    private static byte[] fake(int i) {
        ByteBuffer b = ByteBuffer.allocate(20);
        b.putInt(0x5a5a5a5a).putInt(i);
        return b.array();
    }

    private static void marker(DataOutputStream out, byte[] precursor, byte[] successor) throws IOException {
        out.writeInt(4 + 8 + 2 + 2 + 3 + 20 + 20);
        out.writeDouble(0);
        out.writeShort(0);
        out.writeShort(0);
        out.writeByte(1);
        out.writeByte(3);
        out.writeByte(0);
        out.write(precursor);
        out.write(successor);
    }

    @Test
    void aLongChainIsSelectedQuicklyAndCopiedVerbatim() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("forkobs-");
        try {
            Path src = dir.resolve("src");
            Path dst = dir.resolve("dst");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            assertThat(TestHg.run(dir, "init", dst.toString()).rc()).isZero();
            Files.writeString(src.resolve("f"), "x\n");
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "c", "-d", "0 0").rc()).isZero();
            RepoLayout from = RepoLayout.open(src);
            RepoLayout to = RepoLayout.open(dst);
            Revlog cl = Revlog.open(from.storeDir().resolve("00changelog.i"), from.storeDir().resolve("00changelog.d"));
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(all);
            out.writeByte(1);
            for (int i = 0; i < CHAIN - 1; i++) {
                marker(out, fake(i), fake(i + 1));
            }
            marker(out, fake(CHAIN - 1), cl.node(0));
            byte[] expected = all.toByteArray();
            marker(out, fake(-1), fake(-2)); // an unrelated marker must not be copied (it is appended after {@code expected} was captured)
            Files.write(from.storeDir().resolve("obsstore"), all.toByteArray());
            long start = System.nanoTime();
            Forker.copyRelevantMarkers(from, to, cl, new int[] {0}, new byte[] {1}, () -> false);
            Duration took = Duration.ofNanos(System.nanoTime() - start);
            System.out.println("fork marker closure: " + took.toMillis() + " ms");
            assertThat(Files.readAllBytes(to.storeDir().resolve("obsstore"))).isEqualTo(expected);
            assertThat(took).isLessThan(Duration.ofSeconds(15));
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
