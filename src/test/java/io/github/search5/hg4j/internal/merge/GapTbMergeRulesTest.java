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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Test gaps of item 238.1: S09 G-11 (S13 L-7), S13 O-4 (repository settings used by the merge), O-11a (cleanup after an unexpected error), C-9 (censored revisions and censor.policy), P-6 (lock-free reads in previews). */
class GapTbMergeRulesTest {
    private static final HgUser USER = new HgUser("t <t@x>");

    @TempDir
    Path work;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(java.util.Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static NodeId commit(Hg hg, NodeId parent, FileChange... changes) throws Exception {
        var c = hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER).setMessage("c");
        for (FileChange f : changes) {
            c.addChange(f);
        }
        return c.call().node();
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    private record Renamed(Path dir, NodeId ours, NodeId theirs) {}

    /** One side renames and the other edits: without copy tracing there is a conflict, with it there is none. */
    private Renamed renamed(String name, String hgrc) throws Exception {
        Path dir = work.resolve(name);
        Hg.init().setDirectory(dir).setOptions(options()).call().close();
        NodeId ours;
        NodeId theirs;
        try (Hg hg = Hg.open(dir, options())) {
            NodeId base = commit(hg, null, put("f", "1\n2\n3\n4\n5\n"));
            ours = commit(hg, base, new FileChange.Rename("f", "g", null, null));
            theirs = commit(hg, base, put("f", "1\n2\n3\n4\nT\n"));
        }
        Files.writeString(dir.resolve(".hg/hgrc"), hgrc);
        return new Renamed(dir, ours, theirs);
    }

    private static MergeOutcome preview(Renamed r) throws Exception {
        try (Hg hg = Hg.open(r.dir(), options())) {
            return hg.merge().setP1(r.ours()).setP2(r.theirs()).setUser(USER).setMessage("m").setDryRun(true).call();
        }
    }

    @Test
    void theRepositorySettingsThatChangeAMergeAndTheOnesThatDoNot() throws Exception {
        assertThat(preview(renamed("a", ""))).isNotInstanceOf(MergeOutcome.Conflicted.class);
        assertThat(preview(renamed("b", "[merge]\nfollowcopies = false\n"))).isInstanceOf(MergeOutcome.Conflicted.class);
        assertThat(preview(renamed("c", "[experimental]\ncopytrace = off\n"))).isInstanceOf(MergeOutcome.Conflicted.class);
        // R-4: hg 7.2 reads every false boolean value, case-insensitively, as off, and any other text as on.
        for (String off : new String[] {"False", "OFF", "No", "0", "never"}) {
            assertThat(preview(renamed("c-" + off, "[experimental]\ncopytrace = " + off + "\n")))
                    .as(off).isInstanceOf(MergeOutcome.Conflicted.class);
        }
        assertThat(preview(renamed("c-other", "[experimental]\ncopytrace = bogus\n")))
                .isNotInstanceOf(MergeOutcome.Conflicted.class);
        assertThat(preview(renamed("d", "[merge]\ncheckunknown = abort\ncheckignored = abort\non-failure = halt\n"
                + "strict-capability-check = true\n"))).isNotInstanceOf(MergeOutcome.Conflicted.class);
        Renamed secret = renamed("e", "[phases]\nnew-commit = secret\n");
        NodeId made;
        try (Hg hg = Hg.open(secret.dir(), options())) {
            made = ((MergeOutcome.Created) hg.merge().setP1(secret.ours()).setP2(secret.theirs()).setUser(USER).setMessage("m").call())
                    .node();
        }
        if (TestHg.available()) {
            assertThat(TestHg.run(secret.dir(), "log", "-r", made.toHex(), "-T", "{phase}").out().trim()).isEqualTo("secret");
        }
    }

    private static void hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
    }

    private static NodeId node(Path dir, String rev) throws Exception {
        return NodeId.fromHex(TestHg.run(dir, "--hidden", "log", "-r", rev, "-T", "{node}").out().trim());
    }

    /** Observed on {@code graft --to} of hg 7.2: when the base is censored, abort fails with censored and ignore treats it as an empty base, so there is a conflict. A merge that does not read it succeeds. */
    @Test
    void aCensoredBaseFollowsTheCensorPolicy() throws Exception {
        assumeTrue(TestHg.available());
        Path dir = Files.createDirectory(work.resolve("c"));
        hg(dir, "init", "-q", ".");
        Files.writeString(dir.resolve("f"), "1\n2\n3\n");
        Files.writeString(dir.resolve("g"), "g\n");
        hg(dir, "commit", "-q", "-A", "-m", "base", "-u", "t");
        Files.writeString(dir.resolve("f"), "1\n2\nours\n");
        hg(dir, "commit", "-q", "-m", "ours", "-u", "t");
        hg(dir, "update", "-q", "0");
        Files.writeString(dir.resolve("f"), "theirs\n2\n3\n");
        hg(dir, "commit", "-q", "-m", "theirs", "-u", "t");
        hg(dir, "update", "-q", "0");
        Files.writeString(dir.resolve("g"), "other\n");
        hg(dir, "commit", "-q", "-m", "only-g", "-u", "t");
        Files.writeString(dir.resolve("f"), "later\n"); // keeps the revision to censor from remaining on a head
        hg(dir, "commit", "-q", "-m", "later", "-u", "t");
        hg(dir, "update", "-q", "null");
        hg(dir, "--config", "extensions.censor=", "censor", "-r", "0", "f");
        NodeId ours = node(dir, "1");
        NodeId theirs = node(dir, "2");
        NodeId onlyG = node(dir, "3");
        try (Hg hg = Hg.open(dir, options())) {
            assertThatThrownBy(() -> hg.merge().setP1(ours).setP2(theirs).setUser(USER).setMessage("m").call())
                    .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CENSORED));
            assertThatThrownBy(() -> hg.treeMerge().setOurs(ours).setTheirs(theirs).call())
                    .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CENSORED));
            assertThat(hg.merge().setP1(ours).setP2(onlyG).setUser(USER).setMessage("m").setDryRun(true).call())
                    .isNotInstanceOf(MergeOutcome.Conflicted.class);
        }
        Files.writeString(dir.resolve(".hg/hgrc"), "[censor]\npolicy = ignore\n");
        try (Hg hg = Hg.open(dir, options())) {
            assertThat(hg.merge().setP1(ours).setP2(theirs).setUser(USER).setMessage("m").setDryRun(true).call())
                    .isInstanceOf(MergeOutcome.Conflicted.class);
        }
    }

    /** Previews and tree tests run even while someone else holds the repository lock, and give the same answer when commits land concurrently. */
    @Test
    void previewsReadWithoutTheLockWhileCommitsLand() throws Exception {
        Renamed r = renamed("p", "");
        Path lock = r.dir().resolve(".hg/store/lock");
        Files.createSymbolicLink(lock, Path.of("otherhost:1"));
        assertThat(preview(r)).isNotInstanceOf(MergeOutcome.Conflicted.class);
        try (Hg hg = Hg.open(r.dir(), options())) {
            assertThat(hg.treeMerge().setOurs(r.ours()).setTheirs(r.theirs()).call().conflicts()).isEmpty();
        }
        Files.delete(lock);
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            try (Hg hg = Hg.open(r.dir(), options())) {
                NodeId at = r.theirs();
                for (int i = 0; i < 30; i++) {
                    at = commit(hg, at, put("w" + i, "w\n"));
                }
            } catch (Throwable e) {
                failure.set(e);
            } finally {
                done.set(true);
            }
        });
        writer.start();
        try {
            do {
                assertThat(preview(r)).isNotInstanceOf(MergeOutcome.Conflicted.class);
            } while (!done.get());
        } finally {
            writer.join();
        }
        assertThat(failure.get()).isNull();
    }

    /** O-11a (X-3): even when an unexpected error outside the rejection kinds occurs just before the result is committed, nothing is written to the repository and no lock or journal is left. */
    @Test
    void anUnexpectedErrorLeavesNoLockOrJournal() throws Exception {
        Renamed r = renamed("x", "");
        byte[] changelog = Files.readAllBytes(r.dir().resolve(".hg/store/00changelog.i"));
        OpenOptions broken = OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(java.util.Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .hooks(io.github.search5.hg4j.hooks.HgHooks.builder().onPreTransaction(ctx -> {
                    throw new AssertionError("unexpected");
                }).build()).build());
        try (Hg hg = Hg.open(r.dir(), broken)) {
            assertThatThrownBy(() -> hg.merge().setP1(r.ours()).setP2(r.theirs()).setUser(USER).setMessage("m").call())
                    .isInstanceOf(Throwable.class);
        }
        for (String left : new String[] {".hg/wlock", ".hg/store/lock", ".hg/store/journal"}) {
            assertThat(Files.exists(r.dir().resolve(left), java.nio.file.LinkOption.NOFOLLOW_LINKS)).as(left).isFalse();
        }
        assertThat(Files.readAllBytes(r.dir().resolve(".hg/store/00changelog.i"))).isEqualTo(changelog);
    }

    /** S09 G-11 (S13 L-7, L-9): when one side is a large file and the other a normal file, it is a large conflict on the normal file's path and nothing is written. */
    @Test
    void aLargeFileAndANormalFileOfTheSameNameConflict() throws Exception {
        assumeTrue(TestHg.available());
        Path dir = Files.createDirectory(work.resolve("lf"));
        hg(dir, "init", "-q", ".");
        Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n[largefiles]\nusercache = " + work.resolve("lfcache") + "\n");
        Files.writeString(dir.resolve("n"), "n\n");
        hg(dir, "commit", "-q", "-A", "-m", "base", "-u", "t");
        Files.writeString(dir.resolve("f"), "large\n");
        hg(dir, "add", "-q", "--large", "f");
        hg(dir, "commit", "-q", "-m", "large", "-u", "t");
        hg(dir, "update", "-q", "-C", "0");
        Files.writeString(dir.resolve("f"), "normal\n");
        hg(dir, "add", "-q", "--normal", "f");
        hg(dir, "commit", "-q", "-m", "normal", "-u", "t");
        NodeId large = node(dir, "1");
        NodeId normal = node(dir, "2");
        byte[] changelog = Files.readAllBytes(dir.resolve(".hg/store/00changelog.i"));
        try (Hg hg = Hg.open(dir, options())) {
            for (NodeId[] pair : new NodeId[][] {{large, normal}, {normal, large}}) {
                var conflicts = hg.treeMerge().setOurs(pair[0]).setTheirs(pair[1]).call().conflicts();
                assertThat(conflicts).hasSize(1);
                assertThat(conflicts.get(0).path()).isEqualTo("f");
                assertThat(conflicts.get(0).kind()).isEqualTo(io.github.search5.hg4j.model.ConflictedFile.Kind.LARGE);
                assertThat(hg.merge().setP1(pair[0]).setP2(pair[1]).setUser(USER).setMessage("m").call())
                        .isInstanceOf(MergeOutcome.Conflicted.class);
            }
        }
        assertThat(Files.readAllBytes(dir.resolve(".hg/store/00changelog.i"))).isEqualTo(changelog);
    }
}
