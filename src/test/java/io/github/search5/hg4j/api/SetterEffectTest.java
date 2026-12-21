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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.model.FileDiff;
import io.github.search5.hg4j.model.FileStatus;
import io.github.search5.hg4j.query.ArchiveFormat;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Checks the <b>effect</b> of setters that no other test calls directly (path filters, include and exclude patterns, raw byte paths). That the setters are reachable at all is covered by {@code SetterReachTest}.
 */
class SetterEffectTest {
    private static Hg hg;
    private static NodeId a;
    private static NodeId b;
    private static Path work;

    @BeforeAll
    static void open() throws Exception {
        work = SafeFiles.newTempDir("seteff");
        Path dir = Vectors.bundle("S11", "diff-repos.tar.xz").master().resolve("dfmix");
        hg = Hg.open(dir);
        a = hg.resolve().setName("1af77d17016a88dc68f983fe72328849b7d5e277").call();
        b = hg.resolve().setName("b6904e768de4bcb2514813b2cc075177d45adb7f").call();
    }

    @AfterAll
    static void close() throws Exception {
        hg.close();
        SafeFiles.deleteTree(work);
    }

    private static List<String> statusPaths(StatusCommand c) throws Exception {
        List<String> out = new ArrayList<>();
        try (var cur = c.call()) {
            for (FileStatus f : cur) {
                out.add(f.path());
            }
        }
        return out;
    }

    private static List<String> diffPaths(DiffCommand c) throws Exception {
        List<String> out = new ArrayList<>();
        try (var s = c.call()) {
            for (FileDiff f : s) {
                out.add(f.path());
            }
        }
        return out;
    }

    @Test
    void statusAndDiffPathFiltersKeepOnlyTheNamedFilesAndFolders() throws Exception {
        List<String> all = statusPaths(hg.status().setFrom(a).setTo(b));
        assertThat(all.size()).isGreaterThan(2);
        String one = all.get(0);
        assertThat(statusPaths(hg.status().setFrom(a).setTo(b).setPaths(List.of(one)))).containsExactly(one);
        assertThat(statusPaths(hg.status().setFrom(a).setTo(b).setRepoPaths(List.of(RepoPath.of(one))))).containsExactly(one);
        assertThat(statusPaths(hg.status().setFrom(a).setTo(b).setPaths(List.of("no/such/file")))).as("맞는 파일이 없으면 빈 결과").isEmpty();
        List<String> two = List.of(all.get(0), all.get(all.size() - 1));
        assertThat(statusPaths(hg.status().setFrom(a).setTo(b).setPaths(two))).containsExactlyInAnyOrderElementsOf(two);

        List<String> diffAll = diffPaths(hg.diff().setFrom(a).setTo(b));
        assertThat(diffAll.size()).isGreaterThan(2);
        String d1 = diffAll.get(0);
        assertThat(diffPaths(hg.diff().setFrom(a).setTo(b).setPaths(List.of(d1)))).containsExactly(d1);
        assertThat(diffPaths(hg.diff().setFrom(a).setTo(b).setRepoPaths(List.of(RepoPath.of(d1))))).containsExactly(d1);
        assertThat(diffPaths(hg.diff().setFrom(a).setTo(b).setPaths(List.of("no/such/file")))).isEmpty();
    }

    private static TreeSet<String> archiveFiles(ArchiveCommand c, String name) throws Exception {
        Path dest = work.resolve(name);
        c.setRevision(new io.github.search5.hg4j.RevisionSelector.Node(b)).setFormat(ArchiveFormat.FILES).setDestination(dest)
                .setMeta(false).setPrefix(".").call();
        TreeSet<String> out = new TreeSet<>();
        try (Stream<Path> w = Files.walk(dest)) {
            w.filter(p -> !Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)).forEach(p -> out.add(dest.relativize(p).toString()));
        }
        return out;
    }

    @Test
    void archiveIncludeAndExcludePatternsSelectTheFiles() throws Exception {
        TreeSet<String> all = archiveFiles(hg.archive(), "all");
        assertThat(all.size()).isGreaterThan(2);
        String first = all.first();
        TreeSet<String> without = archiveFiles(hg.archive().addExclude("path:" + first), "excl");
        assertThat(without).doesNotContain(first);
        TreeSet<String> rest = new TreeSet<>(all);
        rest.removeAll(without);
        assertThat(rest).as("빠진 것은 그 파일 하나").containsExactly(first);
        TreeSet<String> only = archiveFiles(hg.archive().addInclude("path:" + first), "incl");
        assertThat(only).containsExactly(first);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> archiveFiles(hg.archive().addInclude("path:" + first).addExclude("path:" + first), "both"))
                .as("아무것도 안 남으면 거절").isInstanceOf(io.github.search5.hg4j.errors.HgRejectedException.class);
    }

    /** {@code CommitCommand.setClose}: a commit with extra close=1 closes the branch (C-32). A closed branch drops out of the default listing and shows up with setIncludeClosed. */
    @Test
    void commitCloseClosesTheBranch() throws Exception {
        Path dir = work.resolve("closing");
        var env = io.github.search5.hg4j.HgEnvironment.builder().environmentVariables(java.util.Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
        var opts = io.github.search5.hg4j.OpenOptions.defaults().environment(env);
        var user = new io.github.search5.hg4j.HgUser("t <t@x>");
        var when = java.time.OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, java.time.ZoneOffset.UTC);
        try (Hg h = Hg.init().setDirectory(dir).setOptions(opts).call()) {
            var first = h.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Root()).setUser(user).setMessage("m").setDate(when)
                    .setBranch(new io.github.search5.hg4j.BranchName("dev"))
                    .addChange(new io.github.search5.hg4j.write.FileChange.Put("a", io.github.search5.hg4j.FileContent.of(new byte[] {'a'}), null)).call();
            assertThat(h.branches().call()).extracting(x -> x.branch().value()).contains("dev");
            h.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(first.node())).setUser(user).setMessage("close").setDate(when)
                    .setBranch(new io.github.search5.hg4j.BranchName("dev")).setClose(true).setAllowEmpty(true).call();
            assertThat(h.branches().call()).extracting(x -> x.branch().value()).doesNotContain("dev");
            assertThat(h.branches().setIncludeClosed(true).call()).anySatisfy(x -> {
                assertThat(x.branch().value()).isEqualTo("dev");
                assertThat(x.state()).isEqualTo(io.github.search5.hg4j.query.BranchState.CLOSED);
            });
        }
    }
}
