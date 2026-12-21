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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/**
 * Paths that V26 did not cover in the interoperation of store, transaction and configuration. Calls a real hg 7.2 as a black box.
 */
class StoreInteropGapHgTest {
    private static final HgUser USER = new HgUser("t <t@e>");
    private static final OffsetDateTime WHEN = OffsetDateTime.parse("2020-01-01T00:00:00Z");
    private Path work;

    @BeforeEach
    void setUp() throws IOException {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("storegap-");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private static String hg(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
        return o.out();
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static byte[] random(int n, long seed) {
        byte[] b = new byte[n];
        new Random(seed).nextBytes(b);
        return b;
    }

    private static NodeId commit(Hg h, NodeId parent, String path, byte[] data) throws Exception {
        return h.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER).setMessage("ours " + path)
                .setDate(WHEN).addChange(new FileChange.Put(path, FileContent.of(data), null)).call().node();
    }

    @ParameterizedTest
    @ValueSource(strings = {"format.use-internal-phase=yes", "format.bookmarks-in-store=yes", "format.use-dirstate-v2=yes", "share"})
    void 형식별_hg_저장소를_읽고_커밋과_병합을_쓰면_hg_가_읽는다(String format) throws Exception {
        Path repo = work.resolve("r");
        List<String> init = new ArrayList<>(List.of("init", "--config", "storage.dirstate-v2.slow-path=allow"));
        if (!format.equals("share")) {
            init.addAll(List.of("--config", format));
        }
        init.add(repo.toString());
        hg(work, init.toArray(new String[0]));
        String slow = "storage.dirstate-v2.slow-path=allow";
        Files.writeString(repo.resolve("a"), "a\n");
        Files.write(repo.resolve("big"), random(90_000, 1));
        hg(repo, "--config", slow, "ci", "-qAm", "one", "-d", "0 0");
        Files.write(repo.resolve("big"), random(200_000, 2)); // larger than 128 KiB, so it is split out of the inline revlog
        hg(repo, "--config", slow, "ci", "-qm", "two", "-d", "1 0");
        hg(repo, "--config", slow, "bookmark", "mk");
        assertThat(repo.resolve(".hg/store/data/big.d")).exists();
        Path use = repo;
        if (format.equals("share")) {
            use = work.resolve("s");
            hg(work, "--config", "extensions.share=", "share", "-U", "-B", repo.toString(), use.toString());
        }
        String tip = hg(use, "--config", slow, "log", "-r", "tip", "-T", "{node}");
        String first = hg(use, "--config", slow, "log", "-r", "0", "-T", "{node}");
        NodeId merged;
        try (Hg h = Hg.open(use, options())) {
            assertThat(h.tip().call().toHex()).isEqualTo(tip);
            assertThat(h.cat().setRevision(h.tip().call()).setPath("big").call()).isEqualTo(random(200_000, 2));
            assertThat(h.bookmarks().call()).extracting(b -> b.name()).contains("mk");
            NodeId x = commit(h, NodeId.fromHex(tip), "big", random(210_000, 3));
            NodeId y = commit(h, NodeId.fromHex(first), "c", "c\n".getBytes(StandardCharsets.UTF_8));
            var m = h.merge().setP1(x).setP2(y).setUser(USER).setMessage("m").setDate(WHEN).call();
            assertThat(m).isInstanceOf(io.github.search5.hg4j.model.MergeOutcome.Created.class);
            merged = h.tip().call();
            assertThat(h.verify().call().ok()).isTrue();
        }
        hg(use, "--config", slow, "verify", "-q");
        assertThat(hg(use, "--config", slow, "log", "-r", "tip", "-T", "{node} {p1node} {p2node}")).startsWith(merged.toHex())
                .doesNotContain("0000000000000000000000000000000000000000");
        TestHg.Bytes cat = TestHg.runBinary("/usr/bin/hg", use, "--config", slow, "cat", "-r", "tip", "big");
        assertThat(cat.out()).isEqualTo(random(210_000, 3));
    }

    // ---- 325: death during pull, and rollback of a pull that changed bookmarks and phases

    /** Contents of the files in {@code .hg} (excluding caches, dirstate, undo, journal and locks). */
    private static Map<String, String> state(Path repo) throws IOException {
        Map<String, String> out = new TreeMap<>();
        Path hgdir = repo.resolve(".hg");
        try (Stream<Path> s = Files.walk(hgdir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hgdir.relativize(p).toString();
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || rel.startsWith("cache") || rel.startsWith("wcache")
                        || rel.startsWith("dirstate") || rel.contains("undo") || rel.contains("journal") || rel.endsWith("lock")
                        || rel.equals("hgrc") || rel.equals("last-message.txt") || rel.startsWith("strip-backup") || rel.equals("branch")) {
                    continue;
                }
                byte[] b = Files.readAllBytes(p);
                if (b.length > 0) {
                    out.put(rel, HexFormat.of().formatHex(b));
                }
            }
        }
        return out;
    }

    private Path[] sourceAndClone() throws Exception {
        Path src = work.resolve("src");
        hg(work, "init", src.toString());
        Files.writeString(src.resolve("a"), "a\n");
        hg(src, "ci", "-qAm", "one", "-d", "0 0");
        hg(src, "bookmark", "mk");
        Path dst = work.resolve("dst");
        hg(work, "clone", "-q", "-U", "--pull", src.toString(), dst.toString());
        for (int i = 0; i < 40; i++) {
            Files.write(src.resolve("f" + i), random(i == 0 ? 200_000 : 500, 10 + i));
        }
        Files.writeString(src.resolve("a"), "a\nb\n");
        hg(src, "ci", "-qAm", "two", "-d", "1 0");
        return new Path[] {src, dst};
    }

    private Path duplicate(Path repo, String name) throws Exception {
        Path to = work.resolve(name);
        TestHg.Out o = TestHg.runWith("/bin/cp", work, "-a", repo.toString(), to.toString());
        assertThat(o.rc()).as(o.out()).isZero();
        return to;
    }

    @Test
    void pull_중_죽은_hg_의_journal_을_우리_recover_가_hg_recover_와_같게_되돌린다() throws Exception {
        Path[] r = sourceAndClone();
        Path dst = r[1];
        Map<String, String> before = state(dst);
        TestHg.Out died = TestHg.run(dst, "--config", "hooks.pretxnclose.k=kill -9 $PPID", "pull", "-q", r[0].toString());
        assertThat(died.rc()).isNotZero();
        assertThat(dst.resolve(".hg/store/journal")).exists();
        Path theirs = duplicate(dst, "theirs");
        hg(theirs, "recover");
        try (Hg h = Hg.open(dst, options())) {
            assertThat(h.recover().call().recovered()).isTrue();
            assertThat(h.verify().call().ok()).isTrue();
        }
        assertThat(state(dst)).isEqualTo(state(theirs));
        assertThat(state(dst)).containsEntry("store/00changelog.i", before.get("store/00changelog.i"));
        hg(dst, "verify", "-q");
    }

    @Test
    void bookmark_와_phase_가_바뀐_hg_pull_의_rollback_이_양쪽에서_같다() throws Exception {
        Path[] r = sourceAndClone();
        Path dst = r[1];
        hg(dst, "pull", "-q", r[0].toString());
        Path theirs = duplicate(dst, "theirs");
        hg(theirs, "rollback", "-q", "-f");
        try (Hg h = Hg.open(dst, options())) {
            assertThat(h.rollback().call().applied()).isTrue();
            assertThat(h.verify().call().ok()).isTrue();
        }
        assertThat(state(dst)).isEqualTo(state(theirs));
        hg(dst, "verify", "-q");
    }

    @Test
    void 우리_pull_의_undo_를_hg_rollback_이_되돌린다() throws Exception {
        Path[] r = sourceAndClone();
        Path dst = r[1];
        String log = hg(dst, "log", "-T", "{node} {phase} {bookmarks}\n");
        OpenOptions local = OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build()).build());
        try (Hg h = Hg.open(dst, local)) {
            h.pull().setSource(r[0].toString()).call();
        }
        assertThat(hg(dst, "log", "-T", "{node} {phase} {bookmarks}\n")).isNotEqualTo(log);
        hg(dst, "rollback", "-q", "-f");
        assertThat(hg(dst, "log", "-T", "{node} {phase} {bookmarks}\n")).isEqualTo(log);
        hg(dst, "verify", "-q");
    }

    // ---- 326: several HGRCPATH entries and overrides

    @Test
    void HGRCPATH_의_여러_항목을_hg_config_와_같은_순서로_읽는다() throws Exception {
        Path a = Files.writeString(work.resolve("a.rc"), "[x]\nk1 = a\nk2 = a\nk3 = a\n");
        Path dir = Files.createDirectory(work.resolve("d.d"));
        Files.writeString(dir.resolve("1.rc"), "[x]\nk2 = dir1\nk4 = dir1\n");
        Files.writeString(dir.resolve("2.rc"), "[x]\nk4 = dir2\n");
        Files.writeString(dir.resolve("skip.txt"), "[x]\nk1 = txt\n");
        Path b = Files.writeString(work.resolve("b.rc"), "[x]\nk3 = b\n%unset k1\n");
        String path = a + ":" + dir + ":" + work.resolve("missing.rc") + ":" + b;
        Path repo = work.resolve("r");
        hg(work, "init", repo.toString());
        Map<String, String> theirs = new LinkedHashMap<>();
        for (String k : new String[] {"k1", "k2", "k3", "k4"}) {
            ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec /usr/bin/hg config x." + k).directory(repo.toFile());
            pb.environment().put("HGRCPATH", path);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            theirs.put(k, p.waitFor() == 0 ? out.strip() : null);
        }
        OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", path, "PATH", "/usr/bin:/bin")).build());
        try (Hg h = Hg.open(repo, o)) {
            for (Map.Entry<String, String> e : theirs.entrySet()) {
                assertThat(h.config().get("x", e.getKey())).as(e.getKey()).isEqualTo(e.getValue());
            }
        }
    }

    // ---- 496: a treemanifest bundle is refused and no meta/ is created

    @Test
    void treemanifest_번들은_거절하고_저장소가_그대로다() throws Exception {
        Path src = work.resolve("tm");
        hg(work, "init", "--config", "experimental.treemanifest=1", src.toString());
        Files.createDirectory(src.resolve("d"));
        Files.writeString(src.resolve("d/a"), "a\n");
        hg(src, "ci", "-qAm", "a", "-d", "0 0");
        Path bundle = work.resolve("tm.hg");
        hg(src, "bundle", "-q", "-a", "-t", "none-v2;cg.version=03", bundle.toString());
        Path dst = work.resolve("flat");
        hg(work, "init", dst.toString());
        Map<String, String> before = state(dst);
        try (Hg h = Hg.open(dst, options())) {
            assertThatThrownBy(() -> h.unbundle().setSource(bundle).call()).isInstanceOf(Exception.class);
        }
        assertThat(state(dst)).isEqualTo(before);
        assertThat(dst.resolve(".hg/store/meta")).doesNotExist();
    }

    // ---- 497: hooks and undo permissions while converting inline to split storage

    private Path[] smallThenBig() throws Exception {
        Path src = work.resolve("src2");
        hg(work, "init", src.toString());
        for (int i = 0; i < 20; i++) {
            Files.write(src.resolve("f" + i), random(100, 100 + i));
        }
        hg(src, "ci", "-qAm", "small", "-d", "0 0");
        Path first = work.resolve("first.hg");
        hg(src, "bundle", "-q", "-a", first.toString());
        for (int i = 0; i < 20; i++) {
            Files.write(src.resolve("f" + i), random(200_000, 200 + i));
        }
        hg(src, "ci", "-qm", "big", "-d", "1 0");
        Path second = work.resolve("second.hg");
        hg(src, "bundle", "-q", "--base", "0", second.toString());
        return new Path[] {first, second};
    }

    @Test
    void pretxnchangegroup_의_외부_hg_는_분리_전환한_filelog_의_새_개정을_읽는다() throws Exception {
        Path[] b = smallThenBig();
        Path dst = work.resolve("dst2");
        hg(work, "init", dst.toString());
        try (Hg h = Hg.open(dst, options())) {
            h.unbundle().setSource(b[0]).call();
        }
        Path seen = work.resolve("seen");
        Files.writeString(dst.resolve(".hg/hgrc"), "[hooks]\npretxnchangegroup.r = /usr/bin/hg cat -r tip f7 > " + seen + "\n");
        try (Hg h = Hg.open(dst, options())) {
            h.unbundle().setSource(b[1]).call();
        }
        assertThat(dst.resolve(".hg/store/data/f7.d")).exists();
        assertThat(Files.readAllBytes(seen)).isEqualTo(random(200_000, 207));
        Files.delete(dst.resolve(".hg/hgrc"));
        hg(dst, "verify", "-q");
    }

    @Test
    void 공유_권한_저장소의_받기_뒤_undo_는_그룹_쓰기를_지킨다() throws Exception {
        Path[] b = smallThenBig();
        Path dst = work.resolve("dst3");
        hg(work, "init", dst.toString());
        for (String d : new String[] {".hg", ".hg/store"}) {
            Files.setPosixFilePermissions(dst.resolve(d), PosixFilePermissions.fromString("rwxrwx---"));
        }
        try (Hg h = Hg.open(dst, options())) {
            h.unbundle().setSource(b[0]).call();
            h.unbundle().setSource(b[1]).call();
        }
        for (String f : new String[] {".hg/store/undo", ".hg/store/undo.backupfiles"}) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dst.resolve(f)))).as(f).isEqualTo("rw-rw----");
        }
    }
}
