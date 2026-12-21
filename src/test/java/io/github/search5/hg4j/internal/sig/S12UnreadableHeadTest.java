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
package io.github.search5.hg4j.internal.sig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.SignatureEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** R3b3-28: head 개정 하나를 읽을 수 없을 때(LFS 객체 없음) sigs 전체가 죽는지. 실제 hg 의 반응과 견준다. */
class S12UnreadableHeadTest {
    @Test
    void lfsStoredHgsigsIsReadThroughTheObjectAndAMissingObjectOnlyMarksThatRevision() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            Path r = lab.root.resolve("lfs");
            Files.createDirectories(r);
            lab.hgOut(r, null, "init");
            String good = "0".repeat(39) + "1 0 AAAAAAAA\n";
            Files.writeString(r.resolve(".hgsigs"), good.repeat(5));
            lab.hgOut(r, null, "add", ".hgsigs");
            String[] lfs = {"--config", "extensions.lfs=", "--config", "lfs.threshold=1"};
            List<String> cmd = new ArrayList<>(List.of("commit", "-m", "sigs", "-d", "1700000000 0"));
            cmd.addAll(List.of(lfs));
            lab.hgOut(r, null, cmd.toArray(String[]::new));
            lab.hgOut(r, null, "log", "-r", "0", "-T", "{node}");
            String flagInfo = lab.hgOut(r, null, "debugindex", ".hgsigs");
            List<String> report = new ArrayList<>();
            report.add("index: " + flagInfo.strip().replace('\n', '/'));
            report.add("with object: " + describe(lab, r, lfs));
            assertThat(lab.lib(r, Instant.now(), List.of())).hasSize(5).allMatch(e -> e.status() == SignatureEntry.Status.UNKNOWN_NODE);
            Path objs = r.resolve(".hg/store/lfs/objects");
            try (Stream<Path> w = Files.walk(objs)) {
                for (Path p : w.filter(Files::isRegularFile).toList()) {
                    Files.delete(p);
                }
            }
            try (Stream<Path> w = Files.walk(lab.root.resolve("xdg-cache"))) {
                for (Path p : w.filter(Files::isRegularFile).toList()) {
                    Files.delete(p);
                }
            }
            report.add("object removed: " + describe(lab, r, lfs));
            // LFS 객체가 없으면 그 개정만 UNREADABLE 이고 다른 곳(여기서는 localsigs)의 서명은 그대로 읽는다(D-4)
            lab.writeLocal(r, "0".repeat(39) + "2 0 AAAAAAAA\n");
            List<SignatureEntry> es = lab.lib(r, Instant.now(), List.of());
            assertThat(es).extracting(SignatureEntry::status).containsExactly(SignatureEntry.Status.UNREADABLE,
                    SignatureEntry.Status.UNKNOWN_NODE);
            assertThat(es.get(0).line()).isZero();
            assertThat(es.get(0).source().filelogNode12()).isNotNull();
            Files.writeString(Path.of(System.getProperty("user.dir"), "build", "s12-lfshead.txt"), String.join("\n", report) + "\n");
            assertThat(report).isNotEmpty();
        }
    }

    private static Path lfsRepo(SigLab lab, String name, String[] lfs) throws Exception {
        Path r = lab.root.resolve(name);
        Files.createDirectories(r);
        lab.hgOut(r, null, "init");
        Files.writeString(r.resolve(".hgsigs"), "0".repeat(39) + "1 0 AAAAAAAA\n");
        lab.hgOut(r, null, "add", ".hgsigs");
        List<String> cmd = new ArrayList<>(List.of("commit", "-m", "sigs", "-d", "1700000000 0"));
        cmd.addAll(List.of(lfs));
        lab.hgOut(r, null, cmd.toArray(String[]::new));
        return r;
    }

    @Test
    void signCommitOnAnLfsStoredParentAppendsToTheObjectContent() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            String[] lfs = {"--config", "extensions.lfs=", "--config", "lfs.threshold=1"};
            Path r = lfsRepo(lab, "lfs2", lfs);
            String good = "0".repeat(39) + "1 0 AAAAAAAA\n";
            // 부모의 .hgsigs 가 LFS 로 저장되어도 서명 커밋은 객체의 내용에 줄을 덧붙인다(포인터 글에 덧붙이지 않는다)
            byte[] sig = KeyForge.sign(KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE).signing(), 0, new byte[41]);
            String target = lab.hgOut(r, null, "log", "-r", "0", "-T", "{node}").strip();
            try (io.github.search5.hg4j.api.Hg hg = io.github.search5.hg4j.api.Hg.open(r, io.github.search5.hg4j.OpenOptions.defaults()
                    .environment(io.github.search5.hg4j.HgEnvironment.builder()
                            .environmentVariables(java.util.Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build()))) {
                var res = hg.sign().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(io.github.search5.hg4j.NodeId.fromHex(target)))
                        .setTargets(List.of(io.github.search5.hg4j.NodeId.fromHex(target)))
                        .setUser(new io.github.search5.hg4j.HgUser("s <s@example.test>")).setSignatures(List.of(sig)).call();
                byte[] got = lab.runFull(r, lab.env(null), null, "/usr/bin/hg", "cat", "-r", res.node().toHex(), ".hgsigs",
                        "--config", "extensions.lfs=").out();
                assertThat(new String(got, java.nio.charset.StandardCharsets.ISO_8859_1))
                        .isEqualTo(good + target + " 0 " + SigLab.b64(sig) + "\n");
            }
        }
    }

    private static String describe(SigLab lab, Path r, String[] lfs) throws Exception {
        List<String> a = new ArrayList<>(List.of("sigs"));
        a.addAll(List.of(lfs));
        String hg = lab.hgOut(r, null, a.toArray(String[]::new)).strip().replace('\n', '/');
        String mine;
        try {
            List<SignatureEntry> es = lab.lib(r, Instant.now(), List.of());
            mine = es.size() + " entries " + es.stream().map(x -> x.status().name()).distinct().toList();
        } catch (Exception e) {
            mine = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        return "hg=[" + hg + "] lib=[" + mine + "]";
    }

}
