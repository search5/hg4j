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
import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.ArchiveReader;
import vectors.SafeFiles;
import vectors.Vectors;

/** S11 gap filling: H-14, A-10 (D-26), A-8, D-5, DF-41. */
class S11GapRulesTest {
    private static final String BASIC_NODE = "2fbd8bdd5c44e9c9fe3743840902b79bea3568c1";

    private static List<String> range(Hg hg, NodeId b, Collection<NodeId> exclude) throws Exception {
        List<String> out = new ArrayList<>();
        try (HgCursor<Changeset> c = hg.range().setInclude(b).setExclude(exclude).call()) {
            for (Changeset cs : c) {
                out.add(cs.node().toHex());
            }
        }
        return out;
    }

    // ---- S11 H-14: several excluded revisions can be given. The result is reverse(::B - ::(A1 + A2 + ...)), the same as subtracting `::A` separately for each A
    @Test
    void h14SeveralExcludedChangesetsEqualTheIntersectionOfTheSingleExclusions() throws Exception {
        Path root = Vectors.bundle("S11", "repos.tar.xz").freshCopy("rand2");
        try (Hg hg = Hg.open(root.resolve("rand2")).includingSecret()) {
            List<NodeId> all = new ArrayList<>();
            try (HgCursor<Changeset> c = hg.log().setStart(hg.tip().call()).call()) {
                for (Changeset cs : c) {
                    all.add(cs.node());
                }
            }
            assertThat(all.size()).isGreaterThan(8);
            NodeId b = all.get(0);
            List<NodeId> cands = all.subList(1, Math.min(all.size(), 9));
            int multiNonTrivial = 0;
            for (int i = 0; i < cands.size(); i++) {
                for (int j = i + 1; j < cands.size(); j++) {
                    List<String> s1 = range(hg, b, List.of(cands.get(i)));
                    List<String> s2 = range(hg, b, List.of(cands.get(j)));
                    List<String> multi = range(hg, b, List.of(cands.get(i), cands.get(j)));
                    List<String> expected = new ArrayList<>(s1);
                    expected.retainAll(s2);
                    assertThat(multi).as(cands.get(i) + " + " + cands.get(j)).isEqualTo(expected);
                    if (!multi.isEmpty() && multi.size() < s1.size() + 1) {
                        multiNonTrivial++;
                    }
                }
            }
            assertThat(multiNonTrivial).isGreaterThan(0);
            // an excluded revision that is not an ancestor of B is not an error
            assertThat(range(hg, all.get(all.size() - 1), List.of(b))).isNotNull();
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    private static List<java.util.Map<String, Object>> read(Path f, String type) throws Exception {
        return ArchiveReader.read(f, type);
    }

    // ---- S11 A-10, D-26: [decode] filters are neither read nor run (members keep their stored bytes)
    @Test
    void a10DecodeFiltersAreNeitherReadNorExecuted() throws Exception {
        Path root = Vectors.bundle("S11", "repos.tar.xz").freshCopy("basic");
        Path work = SafeFiles.newTempDir("s11a10");
        try {
            Path repo = root.resolve("basic");
            Files.createDirectories(work.resolve("a"));
            Files.createDirectories(work.resolve("b"));
            try (Hg hg = Hg.open(repo).includingSecret()) {
                hg.archive().setRevision(new RevisionSelector.Any(BASIC_NODE)).setDestination(work.resolve("a/x.tar")).call();
            }
            Path marker = work.resolve("MARKER-RAN");
            Files.writeString(repo.resolve(".hg/hgrc"), "[decode]\n** = pipe: touch " + marker + "; tr a-z A-Z\n*.txt = pipe: false\n"
                    + "[extensions]\neol =\n[patterns]\n** = native\n");
            try (Hg hg = Hg.open(repo).includingSecret()) {
                hg.archive().setRevision(new RevisionSelector.Any(BASIC_NODE)).setDestination(work.resolve("b/x.tar")).call();
            }
            assertThat(marker).as("필터 프로세스가 뜨지 않았다").doesNotExist();
            assertThat(Files.readAllBytes(work.resolve("b/x.tar"))).as("구성원은 저장된 바이트 그대로").isEqualTo(Files.readAllBytes(work.resolve("a/x.tar")));
            assertThat(read(work.resolve("b/x.tar"), "tar")).isNotEmpty();
        } finally {
            SafeFiles.deleteTree(root);
            SafeFiles.deleteTree(work);
        }
    }

    private static void setReadOnly(Path root) throws IOException {
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.toList()) {
                Files.setPosixFilePermissions(p, Files.isDirectory(p)
                        ? Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE)
                        : Set.of(PosixFilePermission.OWNER_READ));
            }
        }
    }

    private static void setWritable(Path root) throws IOException {
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.toList()) {
                Files.setPosixFilePermissions(p, Files.isDirectory(p)
                        ? Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
                        : Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            }
        }
    }

    private static String answers(Hg hg) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append(hg.tags().call()).append('|').append(hg.branches().call()).append('|').append(hg.tip().call());
        try (HgCursor<Changeset> c = hg.log().setStart(hg.tip().call()).call()) {
            for (Changeset cs : c) {
                sb.append(cs.node().toHex()).append(',');
            }
        }
        return sb.toString();
    }

    // ---- S11 D-5: queries write nothing (they also work on a read-only file system) and do not read the derived caches in .hg/cache
    @Test
    void d5QueriesWorkOnAReadOnlyRepositoryAndNeverReadDerivedCaches() throws Exception {
        Path clean = Vectors.bundle("S11", "repos.tar.xz").freshCopy("basic");
        Path poisoned = Vectors.bundle("S11", "repos.tar.xz").freshCopy("basic");
        try {
            String expected;
            try (Hg hg = Hg.open(clean.resolve("basic")).includingSecret()) {
                expected = answers(hg);
            }
            Path cache = Files.createDirectories(poisoned.resolve("basic/.hg/cache"));
            for (String n : new String[] {"branch2-served", "branch2-visible", "branch2-base", "tags2-visible", "tags2", "hgtagsfnodes1", "rbc-names-v1",
                    "rbc-revs-v1"}) {
                Files.writeString(cache.resolve(n), "0000000000000000000000000000000000000000 999 poisoned\nffffffffffffffffffffffffffffffffffffffff bogus\n");
            }
            try (Hg hg = Hg.open(poisoned.resolve("basic")).includingSecret()) {
                assertThat(answers(hg)).as("파생 캐시를 읽지 않으므로 같은 답").isEqualTo(expected);
            }
            setReadOnly(poisoned.resolve("basic"));
            try (Hg hg = Hg.open(poisoned.resolve("basic")).includingSecret()) {
                assertThat(answers(hg)).as("읽기 전용 저장소에서도 된다").isEqualTo(expected);
            }
        } finally {
            setWritable(poisoned);
            SafeFiles.deleteTree(clean);
            SafeFiles.deleteTree(poisoned);
        }
    }

    // ---- S11 A-8: a large file whose name with .hglf/ stripped equals another member's name, or collides as file versus folder, is rejected and nothing is left behind
    @Test
    void a8ALargefileNameCollidingAfterStrippingTheStandinPrefixRefusesAndLeavesNothing() throws Exception {
        Path copy = Vectors.bundle("S14", "repos.tar.xz").freshCopy("large");
        Path work = SafeFiles.newTempDir("s11a8");
        try {
            Path repo = copy.resolve("large");
            // with real hg and without the extension, add a regular file with the same name as `big` (equal to the stripped standin name) and `big/x` (colliding as a folder)
            String tip = TestHg.run(repo, "log", "-r", "tip", "-T", "{node}").out();
            assertThat(TestHg.run(repo, "update", "-q", "-r", tip).rc()).isZero();
            Files.writeString(repo.resolve("big"), "plain\n");
            assertThat(TestHg.run(repo, "add", "--normal", "big").rc()).isZero();
            assertThat(TestHg.run(repo, "commit", "-m", "same", "-u", "t", "-d", "0 0").rc()).isZero();
            String same = TestHg.run(repo, "log", "-r", "tip", "-T", "{node}").out();
            assertThat(TestHg.run(repo, "update", "-q", "-C", "-r", tip).rc()).isZero();
            Files.delete(repo.resolve("big"));
            Files.createDirectories(repo.resolve("big"));
            Files.writeString(repo.resolve("big/x"), "plain\n");
            assertThat(TestHg.run(repo, "add", "--normal", "big/x").rc()).isZero();
            assertThat(TestHg.run(repo, "commit", "-m", "dir", "-u", "t", "-d", "1 0").rc()).isZero();
            String dir = TestHg.run(repo, "log", "-r", "tip", "-T", "{node}").out();
            Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n");
            String manifests = TestHg.run(repo, "manifest", "-r", same).out() + "|" + TestHg.run(repo, "manifest", "-r", dir).out();
            assertThat(manifests).as("두 개정의 manifest").contains("big").contains(".hglf/big");
            try (Hg hg = Hg.open(repo).includingSecret()) {
                for (String n : new String[] {same, dir}) {
                    for (String name : new String[] {"o.tar", "o.zip", "o.tar.gz"}) {
                        Path out = work.resolve(n.substring(0, 6) + name);
                        try {
                            hg.archive().setRevision(new RevisionSelector.Any(n)).setDestination(out).call();
                        } catch (io.github.search5.hg4j.errors.HgException expected) {
                            assertThat(out).as("아무것도 남기지 않는다").doesNotExist();
                            continue;
                        }
                        throw new AssertionError("거절하지 않음: " + name + " manifest=" + manifests.replace("\n", ",") + " members="
                                + read(out, name.endsWith(".zip") ? "zip" : name.endsWith(".gz") ? "tgz" : "tar").stream().map(e -> e.get("name")).toList());
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(copy);
            SafeFiles.deleteTree(work);
        }
    }

    // ---- S11 DF-41: an LFS file whose object is missing becomes a `missing object` entry for that file only; the rest continue, and the text stream carries no text for that file
    @Test
    void df41AMissingLfsObjectIsOneItemAndTheStreamContinuesWithoutItsText() throws Exception {
        Path root = Vectors.bundle("S11", "repos.tar.xz").freshCopy("lfs-missing");
        try (Hg hg = Hg.open(root.resolve("lfs-missing")).includingSecret()) {
            NodeId from = hg.resolve().setName("0").call();
            NodeId to = hg.resolve().setName("tip").call();
            List<String> paths = new ArrayList<>();
            List<String> missingPaths = new ArrayList<>();
            java.io.ByteArrayOutputStream text = new java.io.ByteArrayOutputStream();
            try (var stream = hg.diff().setFrom(from).setTo(to).call()) {
                for (io.github.search5.hg4j.model.FileDiff f : stream) {
                    paths.add(f.path());
                    if (f.body() instanceof io.github.search5.hg4j.query.DiffBody.ObjectMissing m) {
                        missingPaths.add(f.path());
                        assertThat(m.missing()).isNotEmpty();
                    }
                }
                assertThat(stream.summary().missingObjects()).extracting(o -> o.path()).containsExactlyElementsOf(missingPaths);
            }
            assertThat(missingPaths).as("객체 없음 항목 " + paths).isNotEmpty();
            try (var stream = hg.diff().setFrom(from).setTo(to).call()) {
                for (io.github.search5.hg4j.model.FileDiff f : stream) {
                    f.writeText(text);
                }
            }
            for (String p : missingPaths) {
                assertThat(text.toString(StandardCharsets.ISO_8859_1)).as("그 파일의 글은 없다").doesNotContain(p);
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
