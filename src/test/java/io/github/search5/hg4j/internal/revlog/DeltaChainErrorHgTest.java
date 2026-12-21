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
package io.github.search5.hg4j.internal.revlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.verify.VerifyProblem;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * When a revision holding a delta whose fragments point outside the base text is read (including the path that combines several deltas), the error text and
 * the moment it is raised match real hg 7.2 {@code verify}. The standard build reports {@code f@N: unpacking <12 characters>: invalid patch}; the Rust build panics, so it is not compared.
 */
class DeltaChainErrorHgTest {
    private enum Break { END, START }

    private static Path build(Path work, int rev, Break mode) throws Exception {
        assertThat(TestHg.run(work, "init", "r").rc()).isZero();
        Path repo = work.resolve("r");
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 40; i++) {
            sb.append(i).append('\n');
        }
        Files.writeString(repo.resolve("f"), sb.toString());
        assertThat(TestHg.run(repo, "commit", "-A", "-q", "-m", "1").rc()).isZero();
        Files.writeString(repo.resolve("f"), sb.toString().replace("\n5\n", "\nfive\n"));
        assertThat(TestHg.run(repo, "commit", "-q", "-m", "2").rc()).isZero();
        Files.writeString(repo.resolve("f"), sb.toString().replace("\n5\n", "\nfive\n").replace("\n30\n", "\nthirty\n"));
        assertThat(TestHg.run(repo, "commit", "-q", "-m", "3").rc()).isZero();
        Path idx = repo.resolve(".hg/store/data/f.i");
        byte[] b = Files.readAllBytes(idx);
        int off = 0;
        for (int r = 0; r < rev; r++) {
            off += 64 + ByteBuffer.wrap(b).getInt(off + 8);
        }
        int len = ByteBuffer.wrap(b).getInt(off + 8);
        byte[] chunk = java.util.Arrays.copyOfRange(b, off + 64, off + 64 + len);
        assertThat(chunk[0]).as("압축하지 않은 delta").isIn((byte) 0, (byte) 'u');
        int from = chunk[0] == 'u' ? 1 : 0;
        ByteBuffer c = ByteBuffer.wrap(chunk);
        int s = c.getInt(from);
        if (mode == Break.END) {
            c.putInt(from + 4, s + 100000);
        } else {
            c.putInt(from, 100000);
            c.putInt(from + 4, 100001);
        }
        System.arraycopy(chunk, 0, b, off + 64, len);
        Files.write(idx, b);
        return repo;
    }

    private static List<String> unpackLines(String out) {
        List<String> l = new ArrayList<>();
        Matcher m = Pattern.compile("^ (f@\\d+): unpacking [0-9a-f]{12}: (.*)$", Pattern.MULTILINE).matcher(out);
        while (m.find()) {
            l.add(m.group(1) + " " + m.group(2));
        }
        return l;
    }

    /** 12502: if the data is shorter than the length the index records (a truncated inline revlog), reading the content fails with kind {@code CORRUPT}. */
    @Test
    void 색인보다_짧은_데이터는_CORRUPT_다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("dce-short");
        try {
            assertThat(TestHg.run(work, "init", "r").rc()).isZero();
            Path repo = work.resolve("r");
            Files.writeString(repo.resolve("f"), "some content that is long enough to cut\n");
            assertThat(TestHg.run(repo, "commit", "-A", "-q", "-m", "1").rc()).isZero();
            Path idx = repo.resolve(".hg/store/data/f.i");
            byte[] b = Files.readAllBytes(idx);
            Files.write(idx, java.util.Arrays.copyOf(b, b.length - 5));
            try (Hg h = Hg.open(repo)) {
                org.assertj.core.api.Assertions
                        .assertThatThrownBy(() -> h.cat().setRevision(new io.github.search5.hg4j.RevisionSelector.Rev(0)).setPath("f").call())
                        .isInstanceOfSatisfying(io.github.search5.hg4j.errors.HgRepositoryException.class,
                                e -> assertThat(e.kind()).isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.CORRUPT));
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 바탕_밖을_가리키는_delta_의_오류_글과_시점이_실제_hg_와_같다() throws Exception {
        assumeTrue(TestHg.available());
        for (int rev : new int[] {1, 2}) {
            for (Break mode : Break.values()) {
                Path work = SafeFiles.newTempDir("dce");
                try {
                    Path repo = build(work, rev, mode);
                    List<String> theirs = unpackLines(TestHg.run(repo, "verify").out());
                    assertThat(theirs).as("hg 가 오류를 냄").isNotEmpty();
                    try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(HgEnvironment.builder()
                            .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build()))) {
                        var r = hg.verify().call();
                        List<String> ours = new ArrayList<>();
                        for (VerifyProblem p : r.problems()) {
                            Matcher m = Pattern.compile("^unpacking [0-9a-f]{12}: (.*)$").matcher(p.description());
                            if (p.target().equals("f") && m.matches()) {
                                ours.add("f@" + p.revision() + " " + m.group(1));
                            }
                        }
                        assertThat(ours).as("rev " + rev + " " + mode + " " + r.problems()).isEqualTo(theirs);
                    }
                } finally {
                    SafeFiles.deleteTree(work);
                }
            }
        }
    }

    /** Corruption of a stored delta surfaces as kind CORRUPT in the reading API (00 1.7). */
    @Test
    void 손상한_delta_를_읽으면_CORRUPT() throws Exception {
        assumeTrue(TestHg.available());
        for (Break mode : Break.values()) {
            Path work = SafeFiles.newTempDir("dce-kind");
            try {
                Path repo = build(work, 2, mode);
                try (Hg hg = Hg.open(repo)) {
                    var tip = hg.resolve().setName("tip").call();
                    org.assertj.core.api.Assertions.assertThatThrownBy(() -> hg.cat().setRevision(tip).setPath("f").call())
                            .as(mode.name()).isInstanceOfSatisfying(io.github.search5.hg4j.errors.HgException.class,
                                    e -> assertThat(e.kind()).as(e.toString()).isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.CORRUPT));
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

}
