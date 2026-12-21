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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S04 E-37 (decision of 2026-12-09: behave like hg unless there is a security reason): receives 01 and 02 bundles made from a repository in which a real hg 7.2 censored a revision.
 * Shapes that hg accepts are accepted by this library as well (afterwards the text of later revisions is the original content and the censored revision carries the 0x8000 flag), and shapes that hg rejects are rejected.
 * When hg receives a 01 bundle it produces a repository with corrupted later revisions; that is an hg bug and is deliberately not followed.
 */
@Tag("serial")
class CensoredHgBundleReceiveTest {
    private static Hg open(Path repo) throws Exception {
        return Hg.open(repo, OpenOptions.defaults().environment(HgEnvironment.builder()
                .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build()));
    }

    private static void must(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
    }

    /** Creates n revisions (each rewrites all of f) and censors the revision of f whose number is {@code censored}. */
    private static Path source(Path work, String name, int n, int censored) throws Exception {
        Path src = work.resolve("src-" + name);
        Files.createDirectories(src);
        must(src, "init", ".");
        for (int i = 1; i <= n; i++) {
            Files.writeString(src.resolve("f"), "line " + i + "\nsecret " + i + "\nmore\n");
            Files.writeString(src.resolve("g"), i + "\n");
            must(src, "add", "f", "g");
            must(src, "commit", "-m", "c" + i);
        }
        must(src, "--config", "extensions.censor=", "censor", "-r", String.valueOf(censored), "-t", "gone", "f");
        return src;
    }

    private record Shape(String name, int n, int censored) {}

    private static final List<Shape> SHAPES = List.of(new Shape("mid", 4, 1), new Shape("root", 3, 0), new Shape("two", 3, 1), new Shape("late", 5, 2));

    @Test
    void hg_가_받는_01_02_bundle_은_받고_거절하는_것은_거절한다() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path work = SafeFiles.newTempDir("cens-hgb");
        try {
            List<String> bad = new ArrayList<>();
            for (Shape s : SHAPES) {
                Path src = source(work, s.name(), s.n(), s.censored());
                for (String type : List.of("none-v1", "none-v2")) {
                    Path b = work.resolve(s.name() + "-" + type + ".hg");
                    must(src, "bundle", "-q", "--all", "-t", type, b.toString());
                    Path hgRepo = work.resolve("hg-" + s.name() + "-" + type);
                    must(work, "init", hgRepo.toString());
                    boolean hgAccepts = TestHg.run(work, "-R", hgRepo.toString(), "unbundle", b.toString()).rc() == 0;
                    Path mine = work.resolve("mine-" + s.name() + "-" + type);
                    must(work, "init", mine.toString());
                    boolean accepts = true;
                    String msg = "";
                    try (Hg h = open(mine)) {
                        h.unbundle().setSource(b).call();
                    } catch (Exception e) {
                        accepts = false;
                        msg = String.valueOf(e.getMessage());
                    }
                    String id = s.name() + "/" + type;
                    if (hgAccepts != accepts) {
                        bad.add(id + ": hg " + hgAccepts + " 우리 " + accepts + " " + msg);
                    } else if (accepts) {
                        // if accepted, later revisions have their original content and only the censored revision is unreadable
                        for (int r = s.censored() + 1; r < s.n(); r++) {
                            TestHg.Out cat = TestHg.run(mine, "cat", "-r", String.valueOf(r), "f");
                            if (!cat.out().equals("line " + (r + 1) + "\nsecret " + (r + 1) + "\nmore\n")) {
                                bad.add(id + ": rev " + r + " 글이 다르다: " + cat.out().replace("\n", "|"));
                            }
                        }
                        TestHg.Out v = TestHg.run(mine, "verify");
                        if (v.out().contains("integrity check failed")) {
                            bad.add(id + ": verify 가 깨짐 " + v.out().replace("\n", "|"));
                        }
                    }
                }
            }
            assertThat(bad).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * The pull path (receiving from a remote) also accepts the same censored repository exactly as hg does (through the same {@code ChangeApplier}). The censored repository is served with
     * {@code hg serve}; hg pull and this library's pull must agree on acceptance and rejection, and when accepted the later revisions have their original content.
     */
    @Test
    void pull_로도_hg_와_같게_받는다() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path work = SafeFiles.newTempDir("cens-pull");
        try {
            HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
            List<String> bad = new ArrayList<>();
            for (Shape s : SHAPES) {
                Path src = source(work, "p" + s.name(), s.n(), s.censored());
                try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of())) {
                    String url = "http://127.0.0.1:" + serve.port + "/";
                    Path hgRepo = work.resolve("pull-hg-" + s.name());
                    must(work, "init", hgRepo.toString());
                    boolean hgAccepts = TestHg.run(hgRepo, "pull", "-q", url).rc() == 0;
                    Path mine = work.resolve("pull-mine-" + s.name());
                    must(work, "init", mine.toString());
                    boolean accepts = true;
                    String msg = "";
                    try (Hg h = Hg.open(mine, OpenOptions.defaults().environment(env))) {
                        h.pull().setSource(url).call();
                    } catch (Exception e) {
                        accepts = false;
                        msg = String.valueOf(e.getMessage());
                    }
                    if (hgAccepts != accepts) {
                        bad.add(s.name() + ": hg " + hgAccepts + " 우리 " + accepts + " " + msg);
                    } else if (accepts) {
                        for (int r = s.censored() + 1; r < s.n(); r++) {
                            TestHg.Out cat = TestHg.run(mine, "cat", "-r", String.valueOf(r), "f");
                            if (!cat.out().equals("line " + (r + 1) + "\nsecret " + (r + 1) + "\nmore\n")) {
                                bad.add(s.name() + ": rev " + r + " 글이 다르다: " + cat.out().replace("\n", "|"));
                            }
                        }
                    }
                }
            }
            assertThat(bad).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * Even when the revision after a censored revision exceeds 8 MiB and takes the large-file path, it is received the same way as on the small-revision path: shapes hg accepts are accepted,
     * and afterwards the later revision has its original content.
     */
    @Test
    void 검열_개정_뒤의_큰_개정도_작은_개정과_같게_받는다() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path work = SafeFiles.newTempDir("cens-big");
        try {
            Path src = work.resolve("src");
            Files.createDirectories(src);
            must(src, "init", ".");
            String filler = ("x".repeat(63) + "\n").repeat(150_000); // about 9.2 MiB
            for (int i = 1; i <= 3; i++) {
                Files.writeString(src.resolve("f"), "line " + i + "\n" + filler);
                must(src, "add", "f");
                must(src, "commit", "-m", "c" + i);
            }
            must(src, "--config", "extensions.censor=", "censor", "-r", "1", "-t", "gone", "f");
            Path b = work.resolve("big-v1.hg");
            must(src, "bundle", "-q", "--all", "-t", "none-v1", b.toString());
            Path hgRepo = work.resolve("hg");
            must(work, "init", hgRepo.toString());
            boolean hgAccepts = TestHg.run(work, "-R", hgRepo.toString(), "unbundle", b.toString()).rc() == 0;
            Path mine = work.resolve("mine");
            must(work, "init", mine.toString());
            boolean accepts = true;
            String msg = "";
            try (Hg h = open(mine)) {
                h.unbundle().setSource(b).call();
            } catch (Exception e) {
                accepts = false;
                msg = String.valueOf(e.getMessage());
            }
            assertThat(accepts).as("hg " + hgAccepts + " 우리 " + msg).isEqualTo(hgAccepts);
            if (accepts) {
                assertThat(TestHg.run(mine, "cat", "-r", "2", "f").out()).isEqualTo("line 3\n" + filler);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
