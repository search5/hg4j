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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import vectors.Hex;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Covers S04 test gaps E-2, E-27, E-36, E-44a and E-81. The input bundles are produced by a real hg 7.2, except for E-44a, which uses bundles produced by {@code BundleMaker}. */
class GaptS04RulesTest {
    private static void hg(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static String node(Path repo, String rev) throws Exception {
        return TestHg.run(repo, "-R", repo.toString(), "log", "-r", rev, "-T", "{node}").out().trim();
    }

    /** r0 - r1 - {r2, r3}. */
    private static Path source(Path work) throws Exception {
        Path src = work.resolve("src");
        hg(work, "init", src.toString());
        String[] files = {"a", "b", "c", "d"};
        for (int i = 0; i < files.length; i++) {
            if (i == 3) {
                hg(src, "-R", src.toString(), "update", "-q", "-r", "1");
            }
            Files.writeString(src.resolve(files[i]), "UNIQUECONTENT-" + files[i] + "\n");
            hg(src, "-R", src.toString(), "--cwd", src.toString(), "commit", "-Aqm", files[i], "-u", "t", "-d", i + " 0");
        }
        return src;
    }

    private static byte[] hgBundle(Path work, Path src) throws Exception {
        Path out = work.resolve("hg.hg");
        hg(src, "-R", src.toString(), "bundle", "-q", "-a", "-t", "none-v2", out.toString());
        return Files.readAllBytes(out);
    }

    private static List<String> parts(InputStream in) throws IOException {
        BundleReader r = BundleReader.open(in, ExchangeLimits.defaults());
        List<String> out = new ArrayList<>();
        for (Part p = r.nextPart(); p != null; p = r.nextPart()) {
            out.add(p.kind() + " " + Hex.encode(p.payloadBytes()));
        }
        return out;
    }

    @Test
    void E2_E27_코덱은_한_바이트씩_오고_되감을_수_없는_흐름도_같게_읽는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("gapt-e2");
        try {
            byte[] b = hgBundle(work, source(work));
            InputStream trickle = new FilterInputStream(new ByteArrayInputStream(b)) {
                @Override
                public int read(byte[] x, int off, int len) throws IOException {
                    return super.read(x, off, Math.min(len, 1));
                }

                @Override
                public int available() {
                    return 0;
                }

                @Override
                public boolean markSupported() {
                    return false;
                }

                @Override
                public synchronized void mark(int limit) {
                    throw new AssertionError("되감기를 요구함");
                }

                @Override
                public synchronized void reset() {
                    throw new AssertionError("되감기를 요구함");
                }
            };
            List<String> whole = parts(new ByteArrayInputStream(b));
            assertThat(whole).isNotEmpty();
            assertThat(parts(trickle)).isEqualTo(whole);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static byte[] replace(byte[] b, String from, String to) {
        assertThat(to).hasSameSizeAs(from);
        String s = new String(b, StandardCharsets.ISO_8859_1);
        assertThat(s).contains(from);
        return s.replace(from, to).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static int unbundle(Path work, String name, byte[] bundle) throws Exception {
        Path dst = work.resolve(name);
        hg(work, "init", dst.toString());
        Path file = work.resolve(name + ".hg");
        Files.write(file, bundle);
        try (Hg h = Hg.open(dst)) {
            h.unbundle().setSource(file).call();
        } finally {
            String log = TestHg.run(dst, "-R", dst.toString(), "log", "-T", "x").out();
            Files.writeString(work.resolve(name + ".count"), Integer.toString(log.length()));
        }
        return Integer.parseInt(Files.readString(work.resolve(name + ".count")));
    }

    @Test
    void E81_nbchanges_는_정수이면_수가_달라도_받고_정수가_아니면_거절한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("gapt-e81");
        try {
            byte[] b = hgBundle(work, source(work));
            assertThat(unbundle(work, "nine", replace(b, "nbchanges4", "nbchanges9"))).isEqualTo(4);
            for (String bad : new String[] {"nbchangesx", "nbchanges-"}) {
                assertThatThrownBy(() -> unbundle(work, "bad" + bad.charAt(9), replace(b, "nbchanges4", bad)))
                        .as(bad).isInstanceOf(HgException.class).hasMessageContaining("nbchanges");
                assertThat(Files.readString(work.resolve("bad" + bad.charAt(9) + ".count"))).isEqualTo("0");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void E36_글이_node_와_맞지_않으면_받지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("gapt-e36");
        try {
            byte[] b = replace(hgBundle(work, source(work)), "UNIQUECONTENT-b", "UNIQUECONTENT-B");
            assertThatThrownBy(() -> unbundle(work, "dst", b)).isInstanceOf(HgException.class);
            assertThat(Files.readString(work.resolve("dst.count"))).isEqualTo("0");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void E44a_PHASE_HEADS_는_phase_마다_head_이고_public_head_가_draft_의_조상이어도_적으며_개정_번호_순이다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("gapt-e44a");
        try {
            Path src = source(work);
            List<String> hex = List.of(node(src, "0"), node(src, "1"), node(src, "2"), node(src, "3"));
            Path out = work.resolve("mine.hg");
            BundleMaker.make(RepoLayout.open(src), "none-v2;phases=yes", hex.stream().map(Hex::decode).toList(),
                    n -> hex.indexOf(Hex.encode(n)) < 2 ? 0 : 1, out);
            List<String> heads = new ArrayList<>();
            try (InputStream in = Files.newInputStream(out)) {
                BundleReader r = BundleReader.open(in, ExchangeLimits.defaults());
                for (Part p = r.nextPart(); p != null; p = r.nextPart()) {
                    if (p.kind().equalsIgnoreCase("phase-heads")) {
                        for (PartPayloads.PhaseHead h : PartPayloads.decodePhases(p.payloadBytes())) {
                            heads.add(h.phase() + " " + Hex.encode(h.node()));
                        }
                    }
                }
            }
            assertThat(heads).containsExactly("0 " + hex.get(1), "1 " + hex.get(2), "1 " + hex.get(3));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
