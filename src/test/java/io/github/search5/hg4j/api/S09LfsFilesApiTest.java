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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.lfs.LfsMode;
import io.github.search5.hg4j.lfs.LfsObjectState;
import io.github.search5.hg4j.model.LfsFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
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

/** S09 section 1 table, L-13, L-16, L-17, L-60: {@code Hg.lfsFiles()} against the recorded {@code reads} answers (8 revisions) and their contents. */
class S09LfsFilesApiTest {
    private Path repos;

    @BeforeEach
    void setUp() throws Exception {
        repos = Vectors.bundle("S09", "repos.tar.xz").freshCopy("lfs", "lfsall", "plain", "large");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(repos);
    }

    private static String line(LfsFile f) {
        return f.path() + "=" + (f.deleted() ? "-" : f.oid() + ":" + f.size());
    }

    @SuppressWarnings("unchecked")
    private static List<String> want(Object map) {
        Map<String, Object> m = (Map<String, Object>) map;
        List<String> out = new ArrayList<>();
        new TreeMap<>(m).forEach((k, v) -> out.add(k + "=" + (v == null ? "-" : ((List<Object>) v).get(0) + ":" + ((Number) ((List<Object>) v).get(1)).longValue())));
        out.sort(Comparator.comparing(s -> s.substring(0, s.indexOf('=')).getBytes(StandardCharsets.UTF_8), java.util.Arrays::compareUnsigned));
        return out;
    }

    private static List<LfsFile> list(Hg hg, long rev, LfsMode mode, boolean deleted, boolean check) throws Exception {
        return hg.lfsFiles().setRevision(new RevisionSelector.Rev(rev)).setMode(mode).setIncludeDeleted(deleted)
                .setCheckObjects(check).call();
    }

    @Test
    @SuppressWarnings("unchecked")
    void vectorsReads() throws Exception {
        List<String> fails = new ArrayList<>();
        int n = 0;
        for (Map<String, Object> r : S09ReadsHelper.reads()) {
            n++;
            String repo = (String) r.get("repo");
            long rev = ((Number) r.get("rev")).longValue();
            String tag = repo + "@" + rev;
            try (Hg hg = Hg.open(repos.resolve(repo))) {
                check(fails, tag + " changed", want(r.get("changed")), list(hg, rev, LfsMode.CHANGED_BY, false, false));
                check(fails, tag + " changed+removed", want(r.get("changed_removed")), list(hg, rev, LfsMode.CHANGED_BY, true, false));
                check(fails, tag + " manifest", want(r.get("manifest")), list(hg, rev, LfsMode.ALL, false, false));
                for (Map.Entry<String, Object> c : ((Map<String, Object>) r.get("content")).entrySet()) {
                    List<Object> v = (List<Object>) c.getValue();
                    byte[] data = hg.cat().setRevision(new RevisionSelector.Rev(rev)).setPath(c.getKey()).call();
                    String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
                    if (data.length != ((Number) v.get(0)).intValue() || !sha.equals(v.get(1))) {
                        fails.add(tag + " content " + c.getKey() + " " + data.length + " " + sha);
                    }
                }
            }
        }
        assertThat(n).isEqualTo(8);
        assertThat(fails).as("읽기 정답 실패").isEmpty();
    }

    private static void check(List<String> fails, String what, List<String> want, List<LfsFile> got) {
        List<String> g = got.stream().map(S09LfsFilesApiTest::line).collect(Collectors.toList());
        if (!g.equals(want)) {
            fails.add(what + " 기대 " + want + " 실제 " + g);
        }
    }

    @Test
    void defaultModeIsChangedByAndObjectsAreNotChecked() throws Exception {
        try (Hg hg = Hg.open(repos.resolve("lfs"))) {
            List<LfsFile> r = hg.lfsFiles().setRevision(new RevisionSelector.Rev(1)).call();
            assertThat(r).extracting(LfsFile::path).containsExactly("copy.txt", "moved.bin");
            assertThat(r).allSatisfy(f -> assertThat(f.objectState()).isEqualTo(LfsObjectState.NOT_CHECKED));
        }
    }

    @Test
    void deletedEntriesCarryNoPointer() throws Exception {
        try (Hg hg = Hg.open(repos.resolve("lfs"))) {
            List<LfsFile> r = list(hg, 1, LfsMode.CHANGED_BY, true, true);
            LfsFile gone = r.stream().filter(f -> f.path().equals("b.bin")).findFirst().orElseThrow();
            assertThat(gone.deleted()).isTrue();
            assertThat(gone.oid()).isNull();
            assertThat(gone.size()).isNull();
            assertThat(gone.objectState()).isEqualTo(LfsObjectState.NOT_CHECKED);
        }
    }

    @Test
    void presentAndMissingObjectsAreReportedWhenAsked() throws Exception {
        Path objects = repos.resolve("lfs/.hg/store/lfs/objects");
        try (Hg hg = Hg.open(repos.resolve("lfs"))) {
            assertThat(list(hg, 0, LfsMode.ALL, false, true)).allSatisfy(f -> assertThat(f.objectState()).isEqualTo(LfsObjectState.PRESENT));
            // even after all objects are deleted the list stays the same and only the state becomes MISSING (L-17, L-60)
            List<String> before = list(hg, 0, LfsMode.ALL, false, false).stream().map(S09LfsFilesApiTest::line).toList();
            try (Stream<Path> s = Files.walk(objects)) {
                for (Path p : s.filter(Files::isRegularFile).toList()) {
                    Files.delete(p);
                }
            }
            List<LfsFile> after = list(hg, 0, LfsMode.ALL, false, true);
            assertThat(after.stream().map(S09LfsFilesApiTest::line).toList()).isEqualTo(before);
            assertThat(after).isNotEmpty().allSatisfy(f -> assertThat(f.objectState()).isEqualTo(LfsObjectState.MISSING));
        }
    }

    @Test
    void wrongLengthObjectCountsAsMissing() throws Exception {
        try (Hg hg = Hg.open(repos.resolve("lfs"))) {
            LfsFile small = list(hg, 2, LfsMode.ALL, false, false).stream().filter(x -> x.path().equals("small")).findFirst().orElseThrow();
            assertThat(small.size()).isEqualTo(25);
            Path obj = repos.resolve("lfs/.hg/store/lfs/objects").resolve(small.oid().substring(0, 2)).resolve(small.oid().substring(2));
            assertThat(Files.size(obj)).isEqualTo(25);
            Files.writeString(obj, "x");
            LfsFile again = list(hg, 2, LfsMode.ALL, false, true).stream().filter(x -> x.path().equals("small")).findFirst().orElseThrow();
            assertThat(again.objectState()).isEqualTo(LfsObjectState.MISSING);
        }
    }

    @Test
    void userCacheIsNotConsultedForObjectState() throws Exception {
        Path cache = repos.resolve("cache");
        Path objects = repos.resolve("lfs/.hg/store/lfs/objects");
        Files.createDirectories(cache);
        try (Stream<Path> s = Files.walk(objects)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                Path rel = objects.relativize(p);
                Files.createDirectories(cache.resolve(rel).getParent());
                Files.move(p, cache.resolve(rel));
            }
        }
        HgEnvironment env = HgEnvironment.builder().configOverride("experimental", "lfs.disableusercache", "false")
                .configOverride("lfs", "usercache", cache.toString()).build();
        try (Hg hg = Hg.open(repos.resolve("lfs"), OpenOptions.defaults().environment(env))) {
            assertThat(list(hg, 0, LfsMode.ALL, false, true)).isNotEmpty()
                    .allSatisfy(f -> assertThat(f.objectState()).isEqualTo(LfsObjectState.MISSING));
        }
    }

    @Test
    void repositoryWithoutLfsAndLargefilesRepositoryHaveNoLfsFiles() throws Exception {
        try (Hg hg = Hg.open(repos.resolve("plain"))) {
            assertThat(list(hg, 0, LfsMode.ALL, false, false)).isEmpty();
            assertThat(list(hg, 0, LfsMode.CHANGED_BY, true, false)).isEmpty();
        }
        try (Hg hg = Hg.open(repos.resolve("large"))) {
            assertThat(list(hg, 0, LfsMode.ALL, false, false)).isEmpty();
        }
    }

    @Test
    void unknownRevisionIsALookupError() throws Exception {
        try (Hg hg = Hg.open(repos.resolve("lfs"))) {
            assertThatThrownBy(() -> list(hg, 99, LfsMode.ALL, false, false)).isInstanceOf(HgLookupException.class);
        }
    }

    @Test
    void unreadablePointerFailsNamingPathAndRevisionNotAnEmptyList() throws Exception {
        // a filelog revision with the 0x2000 revision flag whose stored text is not a pointer (data made by someone else)
        Path plain = repos.resolve("plain");
        Files.writeString(plain.resolve(".hg/store/requires"), "lfs\n", StandardCharsets.ISO_8859_1, java.nio.file.StandardOpenOption.APPEND);
        Path idx = plain.resolve(".hg/store/data/a.i");
        byte[] raw = Files.readAllBytes(idx);
        raw[6] = 0x20;
        Files.write(idx, raw);
        try (Hg hg = Hg.open(plain)) {
            assertThatThrownBy(() -> list(hg, 0, LfsMode.ALL, false, false)).isInstanceOfSatisfying(HgRepositoryException.class, e -> {
                assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT);
                assertThat(e.getMessage()).contains("a").contains("1c92e8b2138a");
            });
            assertThatThrownBy(() -> list(hg, 0, LfsMode.CHANGED_BY, false, false)).isInstanceOf(HgRepositoryException.class);
        }
    }
}
