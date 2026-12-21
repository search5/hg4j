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
package io.github.search5.hg4j.internal.common;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * R3b2-49 (S16 4.3 M-6c): compares the number shapes accepted by the fileset expression {@code size()} (underscores, signs,
 * exponent forms, leading zeros, very large values, negatives, whitespace, decimal points, unit case) with the real hg 7.2
 * {@code hg files -r 0 'set:size(...)'}. On success the selected file lists must match; on failure both must report an error.
 * Skipped without hg.
 */
class FilesetSizeShapesHgTest {
    private static final long[] SIZES = {0, 5, 999, 1000, 1001, 1024, 1025, 5000, 1048576, 1572864};

    private static final class Mem implements Filesets.Revision {
        private final TreeMap<String, byte[]> files = new TreeMap<>();

        @Override
        public List<byte[]> paths() {
            List<byte[]> l = new ArrayList<>();
            files.keySet().forEach(k -> l.add(k.getBytes(StandardCharsets.ISO_8859_1)));
            return l;
        }

        @Override
        public String flag(byte[] path) {
            return "";
        }

        @Override
        public long size(byte[] path) {
            return files.get(new String(path, StandardCharsets.ISO_8859_1)).length;
        }

        @Override
        public InputStream open(byte[] path) {
            return new ByteArrayInputStream(files.get(new String(path, StandardCharsets.ISO_8859_1)));
        }

        @Override
        public String contentId(byte[] path) {
            return "x";
        }

        @Override
        public byte[] copySource(byte[] path) {
            return null;
        }

        @Override
        public Filesets.Revision parent() {
            return FixtureRevision.EMPTY;
        }

        @Override
        public Filesets.Revision resolve(String n) {
            throw new HgInputException(HgInputException.Kind.INVALID_PATTERN, "unknown revision");
        }
    }

    private static final String[] ARGS = {"1_000", "+5", "1e3", "0005", "99999999999999999999g", "-5", " 5", "5 ", ".", "1.5k", ">1KB", "1K",
            "1KB", "5b", "5B", "1_0", ">=5", "<5", "5-10", "5k-1m", "1k-", "-1k", "1m", "1M", "1MB", "1.5m", "0", "00", "", "k", "1kk", ">", "<=1000",
            "1_000_0", "1__0", "_1", "1_", "0x10", "1,000", "１", "1k ", " >5", "> 5", ">5 ", "1e0", "5.", ".5k", "2g", "99999999999999999999",
            "9223372036854775807", "9223372036854775808", ">=0", "<=0", "1000-1001", "1001-1000", "1.k", "5.k", ">1.k", "1.m"};

    /** S16 M-6c: shapes that hg accepts only because it parses them as Python number text, although its help does not document them. This library rejects them. */
    private static final java.util.Set<String> REFUSED_HERE = java.util.Set.of("1_000", "+5", "1_0", "1_000_0", "1.k", ">1.k", "1.m", "5.k");

    @Test
    void sizeNumberShapesSelectTheSameFilesAsRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("sizeshape-");
        try {
            Path repo = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
            Mem rev = new Mem();
            for (long s : SIZES) {
                byte[] data = new byte[(int) s];
                java.util.Arrays.fill(data, (byte) 'x');
                Files.write(repo.resolve("f" + s), data);
                rev.files.put("f" + s, data);
            }
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "c", "-d", "1 0").rc()).isZero();
            StringBuilder diffs = new StringBuilder();
            for (String a : ARGS) {
                String expr = "size('" + a + "')";
                TestHg.Out h = TestHg.run(repo, "-R", repo.toString(), "files", "-r", "0", "-T", "{path}\n", "set:" + expr);
                TreeSet<String> want = new TreeSet<>();
                boolean hgErr = h.rc() != 0 && h.rc() != 1;
                if (!hgErr) {
                    for (String l : h.out().split("\n")) {
                        if (!l.isEmpty()) {
                            want.add(l);
                        }
                    }
                }
                TreeSet<String> got = new TreeSet<>();
                boolean oursErr = false;
                try {
                    FileMatcher m = Filesets.matcher(expr, rev, null);
                    for (byte[] p : rev.paths()) {
                        if (m.matches(p)) {
                            got.add(new String(p, StandardCharsets.ISO_8859_1));
                        }
                    }
                } catch (HgInputException e) {
                    oursErr = true;
                }
                if (REFUSED_HERE.contains(a)) {
                    assertThat(oursErr).as(expr).isTrue();
                } else if (hgErr != oursErr || (!hgErr && !want.equals(got))) {
                    diffs.append(expr).append(" hg=").append(hgErr ? "ERR" : want).append(" ours=").append(oursErr ? "ERR" : got).append('\n');
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
