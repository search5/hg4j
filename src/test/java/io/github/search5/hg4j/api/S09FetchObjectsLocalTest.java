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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.lfs.LfsMode;
import io.github.search5.hg4j.lfs.LfsObjectState;
import io.github.search5.hg4j.model.FetchObjectsResult;
import io.github.search5.hg4j.model.LfsFile;
import io.github.search5.hg4j.model.ObjectKind;
import io.github.search5.hg4j.model.ObjectRef;
import io.github.search5.hg4j.model.UnfetchedObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** S09 L-48, L-52, L-58, L-62, G-7: the local side of {@code Hg.fetchObjects()} (source repository, listing only without connecting, name format checks). */
class S09FetchObjectsLocalTest {
    private Path work;
    private Path src;
    private Path dst;

    @BeforeEach
    void setUp() throws Exception {
        work = SafeFiles.newTempDir("s09-fetch-");
        Path a = Vectors.bundle("S09", "repos.tar.xz").freshCopy("lfs", "large");
        Files.move(a.resolve("lfs"), work.resolve("src"));
        Files.move(a.resolve("large"), work.resolve("large-src"));
        SafeFiles.deleteTree(a);
        src = work.resolve("src");
        // destination: the same history, only the objects are missing
        Path b = Vectors.bundle("S09", "repos.tar.xz").freshCopy("lfs");
        Files.move(b.resolve("lfs"), work.resolve("dst"));
        SafeFiles.deleteTree(b);
        dst = work.resolve("dst");
        deleteAll(objects(dst));
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(work);
    }

    private static Path objects(Path repo) {
        return repo.resolve(".hg/store/lfs/objects");
    }

    private static List<Path> files(Path root) throws IOException {
        if (!Files.exists(root)) {
            return List.of();
        }
        try (Stream<Path> s = Files.walk(root)) {
            return s.filter(Files::isRegularFile).sorted().toList();
        }
    }

    private static void deleteAll(Path root) throws IOException {
        for (Path p : files(root)) {
            Files.delete(p);
        }
    }

    private static Map<String, String> snapshotOutside(Path repo, Path excluded) throws IOException {
        Map<String, String> m = new TreeMap<>();
        try (Stream<Path> s = Files.walk(repo.resolve(".hg"))) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile)::iterator) {
                if (!p.startsWith(excluded)) {
                    m.put(repo.relativize(p).toString(), Files.size(p) + ":" + Files.getLastModifiedTime(p).toMillis());
                }
            }
        }
        return m;
    }

    private static List<LfsFile> allLfs(Hg hg, long rev, boolean check) throws Exception {
        return hg.lfsFiles().setRevision(new RevisionSelector.Rev(rev)).setMode(LfsMode.ALL).setCheckObjects(check).call();
    }

    @Test
    void fillsMissingObjectsFromASourceRepositoryByHardLinkAndTouchesNothingElse() throws Exception {
        int total = files(objects(src)).size();
        assertThat(total).isGreaterThan(5);
        Map<String, String> before = snapshotOutside(dst, objects(dst));
        try (Hg s = Hg.open(src); Hg d = Hg.open(dst)) {
            assertThat(allLfs(d, 0, true)).allSatisfy(f -> assertThat(f.objectState()).isEqualTo(LfsObjectState.MISSING));
            FetchObjectsResult r = d.fetchObjects().setSourceRepository(s).call();
            assertThat(r.unfetchedObjects()).isEmpty();
            assertThat(r.fetchedCount()).isEqualTo(total);
            assertThat(r.fetchedBytes()).isEqualTo(files(objects(src)).stream().mapToLong(p -> p.toFile().length()).sum());
            assertThat(allLfs(d, 0, true)).allSatisfy(f -> assertThat(f.objectState()).isEqualTo(LfsObjectState.PRESENT));
            byte[] data = d.cat().setRevision(new RevisionSelector.Rev(0)).setPath("d/f").call();
            assertThat(data).hasSize(20);
            for (Path p : files(objects(dst))) {
                assertThat((Integer) Files.getAttribute(p, "unix:nlink")).isEqualTo(2);
            }
        }
        assertThat(snapshotOutside(dst, objects(dst))).isEqualTo(before);
        assertThat(files(objects(dst)).stream().map(p -> p.getFileName().toString())).noneMatch(n -> n.startsWith("tmp-"));
    }

    @Test
    void objectsAlreadyThereAreNotFetchedAgain() throws Exception {
        try (Hg s = Hg.open(src); Hg d = Hg.open(dst)) {
            int total = files(objects(src)).size();
            assertThat(d.fetchObjects().setSourceRepository(s).call().fetchedCount()).isEqualTo(total);
            FetchObjectsResult again = d.fetchObjects().setSourceRepository(s).call();
            assertThat(again.fetchedCount()).isZero();
            assertThat(again.unfetchedObjects()).isEmpty();
            Files.delete(files(objects(dst)).get(0));
            assertThat(d.fetchObjects().setSourceRepository(s).call().fetchedCount()).isEqualTo(1);
        }
    }

    @Test
    void oneFailureDoesNotStopTheOthers() throws Exception {
        List<Path> srcFiles = files(objects(src));
        Path gone = srcFiles.get(0);
        String goneOid = gone.getParent().getFileName() + gone.getFileName().toString();
        Files.delete(gone);
        Path bad = srcFiles.get(1);
        String badOid = bad.getParent().getFileName() + bad.getFileName().toString();
        Files.writeString(bad, "damaged");
        try (Hg s = Hg.open(src); Hg d = Hg.open(dst)) {
            FetchObjectsResult r = d.fetchObjects().setSourceRepository(s).call();
            assertThat(r.fetchedCount()).isEqualTo(srcFiles.size() - 2);
            Map<String, UnfetchedObject> by = r.unfetchedObjects().stream().collect(Collectors.toMap(UnfetchedObject::id, u -> u));
            assertThat(by).containsOnlyKeys(goneOid, badOid);
            assertThat(by.get(goneOid).reason()).isEqualTo(UnfetchedObject.Reason.MISSING_AT_SOURCE);
            assertThat(by.get(badOid).reason()).isEqualTo(UnfetchedObject.Reason.MISMATCH);
            for (UnfetchedObject u : by.values()) {
                assertThat(u.kind()).isEqualTo(ObjectKind.LFS);
                assertThat(u.path()).isNotEmpty();
                assertThat(u.changeset()).isNotNull();
                assertThat(u.size()).isGreaterThanOrEqualTo(0);
            }
            // what could not be received does not remain in the repository
            assertThat(files(objects(dst))).hasSize(srcFiles.size() - 2);
            assertThat(files(objects(dst)).stream().map(p -> p.getFileName().toString())).noneMatch(n -> n.startsWith("tmp-"));
        }
    }

    @Test
    void listOnlyNeedsNoSourceAndWritesNothing() throws Exception {
        try (Hg d = Hg.open(dst)) {
            FetchObjectsResult r = d.fetchObjects().setListOnly(true).call();
            assertThat(r.fetchedCount()).isZero();
            assertThat(r.fetchedBytes()).isZero();
            assertThat(r.unfetchedObjects()).hasSize(files(objects(src)).size());
            assertThat(r.unfetchedObjects()).allSatisfy(u -> assertThat(u.reason()).isEqualTo(UnfetchedObject.Reason.NO_SOURCE));
            assertThat(files(objects(dst))).isEmpty();
        }
    }

    @Test
    void changesetsRestrictTheScope() throws Exception {
        try (Hg s = Hg.open(src); Hg d = Hg.open(dst)) {
            NodeId rev1 = d.resolve().setSelector(new RevisionSelector.Rev(1)).call();
            FetchObjectsResult r = d.fetchObjects().setSourceRepository(s).setChangesets(List.of(rev1)).call();
            // the LFS files changed by revision 1 are the two objects copy.txt and moved.bin (copy.txt may be the same object as t.txt)
            List<LfsFile> changed = d.lfsFiles().setRevision(rev1).setCheckObjects(true).call();
            assertThat(changed).allSatisfy(f -> assertThat(f.objectState()).isEqualTo(LfsObjectState.PRESENT));
            assertThat(r.fetchedCount()).isEqualTo(changed.stream().map(LfsFile::oid).distinct().count());
            assertThat(r.fetchedCount()).isLessThan(files(objects(src)).size());
            NodeId unknown = NodeId.fromHex("12".repeat(20));
            assertThatThrownBy(() -> d.fetchObjects().setSourceRepository(s).setChangesets(List.of(unknown)).call())
                    .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
        }
    }

    @Test
    void explicitObjectsAreFormatCheckedBeforeAnythingElse() throws Exception {
        try (Hg s = Hg.open(src); Hg d = Hg.open(dst)) {
            for (String bad : new String[] {"", "A".repeat(64), "a".repeat(63), "../" + "a".repeat(61), "a".repeat(40)}) {
                assertThatThrownBy(() -> d.fetchObjects().setSourceRepository(s).setObjects(List.of(new ObjectRef(ObjectKind.LFS, bad))).call())
                        .as(bad).isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
            }
            for (String bad : new String[] {"a".repeat(64), "A".repeat(40), "a".repeat(39)}) {
                assertThatThrownBy(() -> d.fetchObjects().setSourceRepository(s).setObjects(List.of(new ObjectRef(ObjectKind.LARGEFILE, bad))).call())
                        .as(bad).isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
            }
            assertThat(files(objects(dst))).isEmpty();
        }
    }

    @Test
    void explicitObjectIsFetchedAlone() throws Exception {
        try (Hg s = Hg.open(src); Hg d = Hg.open(dst)) {
            LfsFile f = allLfs(d, 0, false).get(0);
            FetchObjectsResult r = d.fetchObjects().setSourceRepository(s)
                    .setObjects(List.of(new ObjectRef(ObjectKind.LFS, f.oid()))).call();
            assertThat(r.fetchedCount()).isEqualTo(1);
            assertThat(files(objects(dst))).hasSize(1);
        }
    }

    @Test
    void needsASourceUnlessListOnly() throws Exception {
        try (Hg d = Hg.open(dst)) {
            // a missing required argument (the source) is a programming error (design HgCommand: IllegalArgumentException)
            assertThatThrownBy(() -> d.fetchObjects().call()).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void userCacheIsNeverASourceOfObjects() throws Exception {
        Path cache = work.resolve("cache");
        for (Path p : files(objects(src))) {
            Path rel = objects(src).relativize(p);
            Files.createDirectories(cache.resolve(rel).getParent());
            Files.copy(p, cache.resolve(rel));
        }
        deleteAll(objects(src));
        io.github.search5.hg4j.HgEnvironment env = io.github.search5.hg4j.HgEnvironment.builder()
                .configOverride("experimental", "lfs.disableusercache", "false").configOverride("lfs", "usercache", cache.toString()).build();
        try (Hg s = Hg.open(src, io.github.search5.hg4j.OpenOptions.defaults().environment(env));
                Hg d = Hg.open(dst, io.github.search5.hg4j.OpenOptions.defaults().environment(env))) {
            FetchObjectsResult r = d.fetchObjects().setSourceRepository(s).call();
            assertThat(r.fetchedCount()).isZero();
            assertThat(r.unfetchedObjects()).isNotEmpty()
                    .allSatisfy(u -> assertThat(u.reason()).isEqualTo(UnfetchedObject.Reason.MISSING_AT_SOURCE));
            assertThat(files(objects(dst))).isEmpty();
        }
    }

    @Test
    void secretChangesetObjectsAreNotCopiedFromTheDefaultScope() throws Exception {
        String side;
        try (Hg s0 = Hg.open(src)) {
            side = s0.resolve().setSelector(new RevisionSelector.Rev(3)).call().toHex();
        }
        Files.writeString(src.resolve(".hg/store/phaseroots"), "2 " + side + "\n", StandardCharsets.ISO_8859_1);
        try (Hg s = Hg.open(src); Hg d = Hg.open(dst)) {
            String secretOid = allLfs(d, 3, false).stream().filter(f -> f.path().equals("side")).findFirst().orElseThrow().oid();
            FetchObjectsResult r = d.fetchObjects().setSourceRepository(s).call();
            assertThat(r.unfetchedObjects()).extracting(UnfetchedObject::id).contains(secretOid);
            assertThat(files(objects(dst)).stream().map(p -> p.getParent().getFileName() + p.getFileName().toString())).doesNotContain(secretOid);
            // a handle with a secret scope is not accepted as the source (setSourceRepository requires a handle of the default scope)
            assertThatThrownBy(() -> d.fetchObjects().setSourceRepository(s.includingSecret()).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
            assertThat(files(objects(dst))).doesNotContain(objects(dst).resolve(secretOid.substring(0, 2)).resolve(secretOid.substring(2)));
        }
    }

    @Test
    void largefilesAreFetchedAndVerifiedWithSha1() throws Exception {
        Path largeSrc = work.resolve("large-src");
        Path b = Vectors.bundle("S09", "repos.tar.xz").freshCopy("large");
        Path largeDst = work.resolve("large-dst");
        Files.move(b.resolve("large"), largeDst);
        SafeFiles.deleteTree(b);
        deleteAll(largeDst.resolve(".hg/largefiles"));
        int total = files(largeSrc.resolve(".hg/largefiles")).size();
        assertThat(total).isGreaterThan(1);
        try (Hg s = Hg.open(largeSrc); Hg d = Hg.open(largeDst)) {
            FetchObjectsResult r = d.fetchObjects().setSourceRepository(s).call();
            assertThat(r.unfetchedObjects()).isEmpty();
            assertThat(r.fetchedCount()).isEqualTo(total);
            assertThat(files(largeDst.resolve(".hg/largefiles")).stream().map(p -> p.getFileName().toString()))
                    .containsExactlyInAnyOrderElementsOf(files(largeSrc.resolve(".hg/largefiles")).stream().map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void damagedLargefileInTheSourceIsNotFetched() throws Exception {
        Path largeSrc = work.resolve("large-src");
        Path b = Vectors.bundle("S09", "repos.tar.xz").freshCopy("large");
        Path largeDst = work.resolve("large-dst");
        Files.move(b.resolve("large"), largeDst);
        SafeFiles.deleteTree(b);
        deleteAll(largeDst.resolve(".hg/largefiles"));
        Path victim = files(largeSrc.resolve(".hg/largefiles")).stream().filter(p -> p.toFile().length() > 0).findFirst().orElseThrow();
        Files.writeString(victim, "damaged");
        try (Hg s = Hg.open(largeSrc); Hg d = Hg.open(largeDst)) {
            FetchObjectsResult r = d.fetchObjects().setSourceRepository(s).call();
            assertThat(r.unfetchedObjects()).hasSize(1);
            UnfetchedObject u = r.unfetchedObjects().get(0);
            assertThat(u.kind()).isEqualTo(ObjectKind.LARGEFILE);
            assertThat(u.id()).isEqualTo(victim.getFileName().toString());
            assertThat(u.reason()).isEqualTo(UnfetchedObject.Reason.MISMATCH);
            assertThat(files(largeDst.resolve(".hg/largefiles"))).doesNotContain(largeDst.resolve(".hg/largefiles").resolve(u.id()));
        }
    }
}
