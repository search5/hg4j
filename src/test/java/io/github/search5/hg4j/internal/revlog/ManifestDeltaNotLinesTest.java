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
 * S01 F-41, U-S01-4: manifest delta 가 줄 단위가 아닐 때의 읽기. 실제 hg 7.2 와 Rust 7.2.4 가 만든 저장소의 manifest 둘째 개정을
 * 같은 글이 나오는 줄 단위가 아닌 delta(바뀐 줄 전체가 아니라 40자 16진수만 바꾸는 조각)로 다시 쓴다. 두 hg 모두 {@code verify} 가
 * {@code manifest@1: reading delta ...: Manifest did not end in a newline.} 을 내고, {@code manifest}, {@code status --change} 처럼 전체 글을
 * 읽는 명령은 정상이다(관찰, 2026-12-03).
 */
class ManifestDeltaNotLinesTest {
    /** hg 로 파일 30개 커밋 후 f10 을 바꾼 커밋을 만들고 manifest 둘째 개정을 줄 단위가 아닌 delta 로 다시 쓴다. */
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

    /** inline 색인의 둘째 개정(delta)을 같은 글이 나오는 더 좁은 delta(16진수 40자만)로 바꾼다. */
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
                // hg 는 같은 저장소에서 오류 2건(delta 읽기, 그 개정의 파일 개정이 manifest 에 없음)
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
     * 교환 경로: 실제 hg 는 저장된 줄 단위가 아닌 delta 를 그대로 보내고 받는 hg 는 받아 같은 verify 오류를 갖는다
     * (관찰, 2026-12-08, none-v1, v2, v3). 우리가 만든 bundle 도 hg 가 받고 결과가 hg 의 bundle 과 같다.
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

    /** 이 라이브러리가 hg 의 그런 bundle 을 받으면 줄 단위 delta 로 다시 저장해(S01 F-41) 받은 저장소는 verify 를 통과한다. */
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

    /** 같은 저장소를 HTTP {@code getbundle} 로 받은 hg 의 결과도 hg serve 에서 받은 것과 같다. */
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
