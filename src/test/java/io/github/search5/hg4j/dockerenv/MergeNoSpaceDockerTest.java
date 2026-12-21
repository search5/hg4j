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
package io.github.search5.hg4j.dockerenv;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Real ENOSPC during merge, graft, squash, commit, pull and unbundle. Growing the free space of a small tmpfs one page at a time,
 * checks that wherever the write runs out the repository stays as it was (or as it was after recover), no lock remains, and the
 * operation can be retried ({@link EnospcProbe}).
 */
@Tag("serial")
class MergeNoSpaceDockerTest {
    private static Path work;
    private static Path seed;
    private static Path full;
    private static String p1;
    private static String p2;

    private static String text(String edit, int line) {
        return text(5, edit, line);
    }

    private static String text(long seed, String edit, int line) {
        Random r = new Random(seed);
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 1000; i++) {
            String random = Long.toHexString(r.nextLong()) + Long.toHexString(r.nextLong());
            s.append(i == line ? edit : random).append('\n');
        }
        return s.toString();
    }

    private static String part(String text, int from, int to) {
        return String.join("\n", java.util.Arrays.asList(text.split("\n")).subList(from, to)) + "\n";
    }

    private static void write(Path repo, String name, String content) throws Exception {
        Files.createDirectories(repo.resolve(name).getParent());
        Files.writeString(repo.resolve(name), content);
    }

    private static String commit(Path repo, String message) throws Exception {
        EnvRepos.hg(work, "-R", repo.toString(), "commit", "-A", "-m", message);
        return EnvRepos.hg(work, "-R", repo.toString(), "log", "-r", ".", "-T", "{node}");
    }

    @BeforeAll
    static void repos() throws Exception {
        DockerEnv.assume();
        work = DockerEnv.workDir("mergefull");
        seed = work.resolve("seed");
        EnvRepos.hg(work, "init", seed.toString());
        for (int i = 0; i < 5; i++) {
            write(seed, "d/f" + i, text("base", -1));
        }
        write(seed, "near", text(1, "", -1) + text(2, "", -1) + text(3, "", -1));
        String base = commit(seed, "base");
        for (int i = 0; i < 5; i++) {
            write(seed, "d/f" + i, part(text(100 + i, "", -1), 0, 250) + part(text("", -1), 250, 1000));
        }
        write(seed, "near", text(20, "", -1) + text(2, "", -1) + text(3, "", -1));
        p1 = commit(seed, "ours");
        EnvRepos.hg(work, "-R", seed.toString(), "update", base);
        for (int i = 0; i < 5; i++) {
            write(seed, "d/f" + i, part(text("", -1), 0, 750) + part(text(200 + i, "", -1), 750, 1000));
        }
        // make the merged revision of both sides cross the inline limit so that conversion to split storage happens
        write(seed, "near", text(1, "", -1) + text(2, "", -1) + text(3, "", -1) + text(4, "", -1) + text(6, "", -1) + text(7, "", -1));
        write(seed, "other/new", text("added", 3));
        p2 = commit(seed, "theirs");
        EnvRepos.hg(work, "-R", seed.toString(), "update", "null");
        full = work.resolve("full");
        EnvRepos.hg(work, "clone", "-U", seed.toString(), full.toString());
        EnvRepos.hg(work, "-R", full.toString(), "update", p2);
        for (int i = 0; i < 3; i++) {
            byte[] b = new byte[60_000];
            new Random(40 + i).nextBytes(b);
            Files.write(full.resolve("d/more" + i), b);
            commit(full, "more" + i);
        }
        EnvRepos.hg(work, "-R", full.toString(), "bundle", "--base", p2, "-r", "tip", work.resolve("in.hg").toString());
        EnvRepos.hg(work, "-R", full.toString(), "update", "null");
    }

    @AfterAll
    static void clean() throws Exception {
        if (work != null) {
            DockerEnv.delete(work);
        }
    }

    private String sweep(String op) throws Exception {
        List<String> opts = new ArrayList<>(DockerEnv.cpMount());
        opts.addAll(List.of("--tmpfs", "/small:size=16m,mode=1777" + (op.startsWith("inode-") ? ",nr_inodes=1000" : ""), "-v", seed + ":/seed:ro", "-v", full + ":/full:ro",
                "-v", work.resolve("in.hg") + ":/in.hg:ro"));
        try (DockerEnv.Box box = new DockerEnv.Box(DockerEnv.JRE, opts)) {
            DockerEnv.Run run = box.exec(null, DockerEnv.probe("").replace(EnvProbe.class.getName(), EnospcProbe.class.getName())
                    + op + " /seed " + p1 + " " + p2 + (op.endsWith("pull") ? " /full" : op.endsWith("unbundle") ? " /in.hg" : ""));
            System.out.println(run.all());
            assertThat(run.code()).as(run.all()).isZero();
            return run.out();
        }
    }

    @Test
    void commit() throws Exception {
        // an index converted to split storage is also rolled back without writing its data (A-85a)
        assertThat(sweep("commit")).contains("recovered=0 ");
    }

    @Test
    void merge() throws Exception {
        // an index converted to split storage is also rolled back without writing its data (A-85a)
        assertThat(sweep("merge")).contains("recovered=0 ");
    }

    @Test
    void graft() throws Exception {
        // an index converted to split storage is also rolled back without writing its data (A-85a)
        assertThat(sweep("graft")).contains("recovered=0 ");
    }

    @Test
    void squash() throws Exception {
        // an index converted to split storage is also rolled back without writing its data (A-85a)
        assertThat(sweep("squash")).contains("recovered=0 ");
    }

    @Test
    void pull() throws Exception {
        // truncating the appended data first lets rollback succeed even on a full disk, so no journal remains (A-37a)
        assertThat(sweep("pull")).contains("recovered=0 ");
    }

    @Test
    void unbundle() throws Exception {
        // truncating the appended data first lets rollback succeed even on a full disk, so no journal remains (A-37a)
        assertThat(sweep("unbundle")).contains("recovered=0 ");
    }

    /** ENOSPC from running out of inodes rather than data space. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"commit", "merge", "graft", "squash", "pull", "unbundle"})
    void outOfInodes(String op) throws Exception {
        assertThat(sweep("inode-" + op)).contains("recovered=0 ");
    }
}
