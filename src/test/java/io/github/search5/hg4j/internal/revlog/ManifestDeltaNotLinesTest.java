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
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.ManifestEntry;
import io.github.search5.hg4j.verify.VerifyProblem;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.Inflater;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 F-41, U-S01-4: reading a manifest delta that is not line-aligned. The second manifest revision in repositories made by real hg 7.2 and Rust 7.2.4 is
 * rewritten as a non-line-aligned delta that yields the same text (a fragment that changes only the 40 hex characters rather than the whole changed line). Both hg builds' {@code verify} report
 * {@code manifest@1: reading delta ...: Manifest did not end in a newline.}, while commands that read the full text, such as {@code manifest} and {@code status --change}, work normally
 * (observed).
 */
class ManifestDeltaNotLinesTest {
    /** Commits 30 files with hg, then a commit that changes f10, and rewrites the second manifest revision as a non-line-aligned delta. */
    private static Path build(Path work) throws Exception {
        Path repo = work.resolve("r");
        TestHg.Out init = TestHg.run(work, "init", "r");
        assertThat(init.rc()).as(init.out()).isZero();
        for (int i = 1; i <= 30; i++) {
            Files.writeString(repo.resolve("f" + i), i + "\n");
        }
        assertThat(TestHg.run(repo, "add", "-q", ".").rc()).isZero();
        assertThat(TestHg.run(repo, "commit", "-m", "one").rc()).isZero();
        Files.writeString(repo.resolve("f10"), "changed\n");
        assertThat(TestHg.run(repo, "commit", "-m", "two").rc()).isZero();
        narrowDelta(repo.resolve(".hg/store/00manifest.i"));
        return repo;
    }

    /** Replaces the second revision (a delta) of the inline index with a narrower delta that yields the same text (only the 40 hex characters). */
    private static void narrowDelta(Path index) throws Exception {
        byte[] b = Files.readAllBytes(index);
        ByteBuffer buf = ByteBuffer.wrap(b);
        int len0 = buf.getInt(8);
        int off1 = 64 + len0;
        int len1 = buf.getInt(off1 + 8);
        assertThat(buf.getInt(off1 + 16)).as("둘째 개정은 delta").isNotEqualTo(1);
        byte[] chunk = java.util.Arrays.copyOfRange(b, off1 + 64, off1 + 64 + len1);
        byte[] delta;
        if (chunk[0] == 'u') {
            delta = java.util.Arrays.copyOfRange(chunk, 1, chunk.length);
        } else if (chunk[0] == 0) {
            delta = chunk;
        } else {
            Inflater inf = new Inflater();
            inf.setInput(chunk);
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            while (!inf.finished()) {
                o.write(tmp, 0, inf.inflate(tmp));
            }
            delta = o.toByteArray();
        }
        ByteBuffer d = ByteBuffer.wrap(delta);
        int start = d.getInt(0);
        int length = d.getInt(8);
        assertThat(delta.length).as("조각 하나").isEqualTo(12 + length);
        int nul = 12;
        while (delta[nul] != 0) {
            nul++;
        }
        int hex = nul + 1;
        ByteBuffer nd = ByteBuffer.allocate(12 + 40);
        nd.putInt(start + (hex - 12)).putInt(start + (hex - 12) + 40).putInt(40).put(delta, hex, 40);
        byte[] newChunk = new byte[1 + nd.capacity()];
        newChunk[0] = 'u';
        System.arraycopy(nd.array(), 0, newChunk, 1, nd.capacity());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(b, 0, off1);
        ByteBuffer entry = ByteBuffer.wrap(java.util.Arrays.copyOfRange(b, off1, off1 + 64));
        entry.putInt(8, newChunk.length);
        out.write(entry.array());
        out.write(newChunk);
        out.write(b, off1 + 64 + len1, b.length - (off1 + 64 + len1));
        Files.write(index, out.toByteArray());
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    @Test
    void 실제_hg_둘은_verify_가_delta_읽기_오류를_내고_전체_글을_읽는_명령은_정상이다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mdn");
        try {
            Path repo = build(work);
            List<String> hgs = new ArrayList<>(List.of("/usr/bin/hg"));
            if (TestHg.rustAvailable()) {
                hgs.add(TestHg.RUST);
            }
            for (String hg : hgs) {
                TestHg.Out v = TestHg.runWith(hg, repo, "verify");
                assertThat(v.rc()).as(hg + " " + v.out()).isNotZero();
                assertThat(v.out()).contains("manifest@1: reading delta").contains("Manifest did not end in a newline.")
                        .contains("2 integrity errors encountered!");
                TestHg.Out m = TestHg.runWith(hg, repo, "manifest", "-r", "1");
                assertThat(m.rc()).as(m.out()).isZero();
                assertThat(m.out().lines().count()).isEqualTo(30);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void verify_는_줄_단위가_아닌_manifest_delta_를_실제_hg_와_같이_오류로_보고한다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mdn");
        try {
            Path repo = build(work);
            TestHg.Out hgOut = TestHg.run(repo, "verify");
            try (Hg hg = Hg.open(repo, options())) {
                var r = hg.verify().call();
                assertThat(r.ok()).isFalse();
                assertThat(r.problems()).extracting(VerifyProblem::description)
                        .anyMatch(s -> s.startsWith("reading delta ") && s.endsWith(": Manifest did not end in a newline."));
                assertThat(r.problems()).filteredOn(p -> p.description().startsWith("reading delta "))
                        .extracting(VerifyProblem::target, VerifyProblem::revision).containsExactly(
                                org.assertj.core.groups.Tuple.tuple("manifest", 1L));
                // hg reports two errors on the same repository (the delta read, and the file revision of that changeset missing from the manifest)
                assertThat(hgOut.out()).contains("2 integrity errors");
                assertThat(r.errorCount()).as(r.problems().toString()).isEqualTo(2);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 전체_글을_읽는_조회는_delta_가_줄_단위가_아니어도_바이트_그대로_적용해_읽는다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mdn");
        try {
            Path repo = build(work);
            TestHg.Out m = TestHg.run(repo, "manifest", "--debug", "-r", "1");
            assertThat(m.rc()).as(m.out()).isZero();
            try (Hg hg = Hg.open(repo, options())) {
                List<String> ours = new ArrayList<>();
                try (var c = hg.manifest().setRevision(new RevisionSelector.Rev(1)).call()) {
                    for (ManifestEntry e : c) {
                        ours.add(e.fileNode().toHex() + " " + e.path());
                    }
                }
                List<String> theirs = new ArrayList<>();
                for (String line : m.out().split("\n")) {
                    String[] p = line.split(" +", 3);
                    theirs.add(p[0] + " " + p[2]);
                }
                assertThat(ours).isEqualTo(theirs);
                assertThat(new String(hg.cat().setRevision(new RevisionSelector.Rev(1)).setPath("f10").call(),
                        StandardCharsets.UTF_8)).isEqualTo("changed\n");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static String verifyErrors(Path repo) throws Exception {
        return TestHg.run(repo, "verify", "-q").out().lines().filter(l -> l.startsWith(" ")).collect(java.util.stream.Collectors.joining("\n"));
    }

    private static List<byte[]> nodes(Path repo) throws Exception {
        List<byte[]> out = new ArrayList<>();
        for (String l : TestHg.run(repo, "log", "-r", "0:tip", "-T", "{node}\n").out().split("\n")) {
            out.add(vectors.Hex.decode(l.trim()));
        }
        return out;
    }

    /**
     * Exchange path: real hg sends the stored non-line-aligned delta as is, and the receiving hg accepts it and shows the same verify error
     * (observed with none-v1, v2 and v3). A bundle we produce is also accepted by hg, with a result equal to hg's own bundle.
     */
    @Test
    void bundleOfTheRepositoryIsAcceptedByHgLikeItsOwn() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mfdelta-x");
        try {
            Path repo = build(work);
            for (String spec : List.of("none-v1", "none-v2", "none-v3")) {
                Path mine = work.resolve(spec + ".mine");
                Path theirs = work.resolve(spec + ".hg");
                io.github.search5.hg4j.internal.exchange.BundleMaker.make(io.github.search5.hg4j.internal.store.RepoLayout.open(repo),
                        spec, nodes(repo), node -> 1, mine);
                assertThat(TestHg.run(repo, "bundle", "-q", "-a", "-t", spec, theirs.toString()).rc()).isZero();
                List<String> results = new ArrayList<>();
                for (Path bundle : List.of(theirs, mine)) {
                    Path dst = work.resolve(bundle.getFileName() + ".dst");
                    assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
                    TestHg.Out u = TestHg.run(dst, "unbundle", "-q", bundle.toString());
                    assertThat(u.rc()).as(spec + " " + u.out()).isZero();
                    results.add(TestHg.run(dst, "log", "-T", "{node} ").out() + "\n" + verifyErrors(dst));
                }
                assertThat(results.get(1)).as(spec).isEqualTo(results.get(0));
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** When this library receives such a bundle from hg, it stores it again as line-aligned deltas (S01 F-41), so the received repository passes verify. */
    @Test
    void unbundlingHgBundleStoresLineAlignedManifestDeltas() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mfdelta-u");
        try {
            Path repo = build(work);
            for (String spec : List.of("none-v1", "none-v2", "none-v3")) {
                Path theirs = work.resolve(spec + ".hg");
                assertThat(TestHg.run(repo, "bundle", "-q", "-a", "-t", spec, theirs.toString()).rc()).isZero();
                Path dst = work.resolve(spec + ".dst");
                assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
                try (Hg h = Hg.open(dst)) {
                    h.unbundle().setSource(theirs).call();
                }
                TestHg.Out v = TestHg.run(dst, "verify", "-q");
                assertThat(v.rc()).as(spec + " " + v.out()).isZero();
                assertThat(TestHg.run(dst, "manifest", "--debug", "-r", "1").out())
                        .isEqualTo(TestHg.run(repo, "manifest", "--debug", "-r", "1").out());
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** A bundle that hg received over HTTP {@code getbundle} from the same repository gives the same result as one received from hg serve. */
    @Test
    void getbundleOfTheRepositoryIsAcceptedByHgLikeHgServes() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("mfdelta-g");
        try {
            Path repo = build(work);
            List<String> results = new ArrayList<>();
            try (var serve = new io.github.search5.hg4j.api.RemoteFixtures.HgServe(work, repo, List.of());
                    Hg h = Hg.open(repo, options());
                    var ours = new io.github.search5.hg4j.internal.http.MiniContainer(io.github.search5.hg4j.server.HgHttpServer
                            .builder(h, io.github.search5.hg4j.server.HgServerPolicy.defaults()).build()::service)) {
                for (int port : new int[] {serve.port, ours.port()}) {
                    Path dst = work.resolve("dst" + results.size());
                    TestHg.Out c = TestHg.run(work, "clone", "-q", "--pull", "-U", "http://127.0.0.1:" + port + "/", dst.toString());
                    assertThat(c.rc()).as(c.out()).isZero();
                    results.add(TestHg.run(dst, "log", "-T", "{node} ").out() + "\n" + verifyErrors(dst));
                }
            }
            assertThat(results.get(1)).isEqualTo(results.get(0));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
