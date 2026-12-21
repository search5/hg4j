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
package io.github.search5.hg4j.internal.dirstate;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S01 14.2, F-82d: the size column of a v1 {@code r} entry carries merge information (only -1 and -2 have a meaning). */
class DirstateRemovedSizeTest {
    private static Map<String, String> bits(Path repo) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        for (DirstateEntry e : Dirstate.readEntries(RepoLayout.open(repo))) {
            out.put(new String(e.path(), StandardCharsets.UTF_8),
                    (e.wdirTracked() ? "1" : "0") + (e.p1Tracked() ? "1" : "0") + (e.p2Info() ? "1" : "0"));
        }
        return out;
    }

    @Test
    void onlyMinusOneAndMinusTwoCarryMergeInformation() throws Exception {
        Path work = SafeFiles.newTempDir("dsr-");
        try {
            Files.createDirectories(work.resolve(".hg/store"));
            Files.writeString(work.resolve(".hg/requires"), "revlogv1\nstore\nfncache\ndotencode\n");
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(b);
            d.write(new byte[40]);
            for (int size : new int[] {0, -1, -2, -3, 1, 7}) {
                byte[] name = ("f" + size).getBytes(StandardCharsets.UTF_8);
                d.writeByte('r');
                d.writeInt(0);
                d.writeInt(size);
                d.writeInt(0);
                d.writeInt(name.length);
                d.write(name);
            }
            Files.write(work.resolve(".hg/dirstate"), b.toByteArray());
            assertThat(bits(work)).containsOnly(Map.entry("f0", "010"), Map.entry("f-1", "011"), Map.entry("f-2", "001"),
                    Map.entry("f-3", "010"), Map.entry("f1", "010"), Map.entry("f7", "010"));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** The reference case from the spec: {@code hg rm -f both p2only p2new keep} run with real hg during a merge, and the result read back. */
    @Test
    void theRemovalsInsideAMergeKeepTheirBits() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("dsr-");
        try {
            TestHg.run(work, "init", "r");
            Path r = work.resolve("r");
            Files.writeString(r.resolve("both"), "1\n2\n3\n4\n5\n");
            Files.writeString(r.resolve("p2only"), "x\n");
            Files.writeString(r.resolve("keep"), "k\n");
            TestHg.run(r, "ci", "-qAm", "base");
            Files.writeString(r.resolve("both"), "1a\n2\n3\n4\n5\n");
            TestHg.run(r, "ci", "-qm", "p1");
            TestHg.run(r, "up", "-q", "0");
            Files.writeString(r.resolve("both"), "1\n2\n3\n4\n5b\n");
            Files.writeString(r.resolve("p2only"), "y\n");
            Files.writeString(r.resolve("p2new"), "n\n");
            TestHg.run(r, "ci", "-qAm", "p2");
            TestHg.run(r, "up", "-q", "1");
            assertThat(TestHg.run(r, "merge", "-q", "--tool", ":merge", "2").rc()).isZero();
            assertThat(TestHg.run(r, "rm", "-f", "both", "p2only", "p2new", "keep").rc()).isZero();
            assertThat(bits(r)).containsOnly(Map.entry("both", "011"), Map.entry("p2only", "011"), Map.entry("p2new", "001"),
                    Map.entry("keep", "010"));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
