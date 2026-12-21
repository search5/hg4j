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

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.model.TreeMergeResult;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.Landing;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Rules where the audit against the S13 specification (B2a) found mismatches. Expected values come from the specification text and from real hg 7.2. */
class AuditS13RulesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime EPOCH = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private Path work;

    @BeforeEach
    void setUp() throws IOException {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        work = SafeFiles.newTempDir("aud13");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private String sh(Path dir, String script) throws Exception {
        String prelude = "export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8 HOME='" + work + "'\n"
                + "hg() { (ulimit -v 4000000; command timeout 120 /usr/bin/hg \"$@\"); }\n"
                + "c() { hg commit -A -m \"$1\" -d '0 0' >/dev/null; }\n";
        Process p = new ProcessBuilder("bash", "-c", prelude + script).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.strip();
    }

    private Path repo(String name, String script) throws Exception {
        Path r = Files.createDirectories(work.resolve(name));
        sh(r, "hg init .\n" + script);
        return r;
    }

    private NodeId node(Path r, String rev) throws Exception {
        return NodeId.fromHex(sh(r, "hg log --hidden -r '" + rev + "' -T '{node}'"));
    }

    private static io.github.search5.hg4j.api.MergeCommand merge(Hg hg, NodeId p1, NodeId p2) {
        return hg.merge().setP1(p1).setP2(p2).setUser(USER).setMessage("m").setDate(EPOCH);
    }

    private static void rejects(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, HgErrorKind kind) {
        assertThatThrownBy(call).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(kind));
    }

    private Path fork() throws Exception {
        return repo("fork", "echo k > k; c base; echo a > a; c ours; hg up -q 0; echo b > b; c theirs\n");
    }

    /** C-1, P-5: a preview rejects the same way, even when no user was given. */
    @Test
    void aPreviewWithoutAUserStillRejectsABlankMessageAndABadDate() throws Exception {
        Path r = fork();
        try (Hg hg = Hg.open(r)) {
            rejects(() -> hg.merge().setP1(node(r, "1")).setP2(node(r, "2")).setMessage("  \n ").setDryRun(true).call(), HgErrorKind.MESSAGE);
            rejects(() -> hg.merge().setP1(node(r, "1")).setP2(node(r, "2"))
                    .setDate(OffsetDateTime.of(999999999, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)).setDryRun(true).call(), HgErrorKind.DATE);
        }
    }

    /** P-3: when the inputs that decide the node are not all present, no node is reported. */
    @Test
    void aPreviewWithoutAMessageHasNoNode() throws Exception {
        Path r = fork();
        try (Hg hg = Hg.open(r)) {
            MergeOutcome.Created c = (MergeOutcome.Created) hg.merge().setP1(node(r, "1")).setP2(node(r, "2")).setUser(USER).setDryRun(true)
                    .call();
            assertThat(c.node()).isNull();
        }
    }

    /** C-11: pretxncommit runs even when the node to be created already exists (observed on hg 7.2). */
    @Test
    void pretxncommitRunsWhenTheNodeAlreadyExists() throws Exception {
        Path r = fork();
        Files.writeString(r.resolve(".hg/hgrc"), "[hooks]\npretxncommit = echo x >> hooked\n");
        NodeId p1 = node(r, "1");
        NodeId p2 = node(r, "2");
        try (Hg hg = Hg.open(r)) {
            merge(hg, p1, p2).call();
            byte[] undo = Files.readAllBytes(r.resolve(".hg/store/undo"));
            MergeOutcome.Created again = (MergeOutcome.Created) merge(hg, p1, p2).call();
            assertThat(again.alreadyExisted()).isTrue();
            assertThat(again.written()).isFalse();
            assertThat(Files.readAllBytes(r.resolve(".hg/store/undo"))).isEqualTo(undo);
        }
        assertThat(Files.readAllLines(r.resolve("hooked"))).hasSize(2);
    }

    /** W-2, S14 C-24, C-25: a new bookmark is created only when "must be absent" is given, and its name is validated. */
    @Test
    void aLandingBookmarkNameIsCheckedAndAMissingOneNeedsAbsent() throws Exception {
        Path r = fork();
        NodeId p1 = node(r, "1");
        NodeId p2 = node(r, "2");
        try (Hg hg = Hg.open(r)) {
            for (String bad : new String[] {"a\nb", "a:b", "tip", "12", "  ", "default"}) {
                rejects(() -> merge(hg, p1, p2).setLanding(new Landing(bad, new BookmarkExpectation.Absent(), false, null)).call(),
                        HgErrorKind.BOOKMARK);
            }
            rejects(() -> merge(hg, p1, p2).setLanding(new Landing("nosuch", null, false, null)).call(), HgErrorKind.BOOKMARK);
            assertThat(sh(r, "hg log -r tip -T '{rev}'")).isEqualTo("2");
            merge(hg, p1, p2).setLanding(new Landing(" new ", new BookmarkExpectation.Absent(), false, null)).call();
        }
        assertThat(sh(r, "hg bookmarks -T '{bookmark}={rev}'")).isEqualTo("new=3");
    }

    /** C-15, S14 C-31: an existing branch name that belongs to neither parent is rejected. */
    @Test
    void anExistingBranchOfNeitherParentIsRejected() throws Exception {
        Path r = repo("br", "echo r > r; c r; hg branch -q other; echo o > o; c o; hg up -q 0; hg branch -q third; echo t > t; c t\n"
                + "hg up -q 0; echo m > m; c m\n");
        NodeId p1 = node(r, "3");
        NodeId p2 = node(r, "2");
        try (Hg hg = Hg.open(r)) {
            rejects(() -> merge(hg, p1, p2).setBranch(new io.github.search5.hg4j.BranchName("other")).call(), HgErrorKind.BRANCH);
            rejects(() -> merge(hg, p1, p2).setBranch(new io.github.search5.hg4j.BranchName("other")).setDryRun(true).call(),
                    HgErrorKind.BRANCH);
            merge(hg, p1, p2).setBranch(new io.github.search5.hg4j.BranchName("third")).setDryRun(true).call();
            merge(hg, p1, p2).setBranch(new io.github.search5.hg4j.BranchName("fresh")).setDryRun(true).call();
        }
    }

    /** R-1: a rename chain of any length is followed, so the final name receives the other side's modification. */
    @Test
    void aLongRenameChainIsFollowedAsHgDoes() throws Exception {
        Path r = repo("chain", "printf 'a\\nb\\nc\\nd\\ne\\n' > n0; c base\n"
                + "for i in $(seq 1 70); do hg mv -q n$((i-1)) n$i; c $i; done\n"
                + "hg up -q 0; sed -i s/^a/A/ n0; c edit\n");
        NodeId p1 = node(r, "71");
        NodeId p2 = node(r, "70");
        Path hgSide = work.resolve("chain-hg");
        sh(work, "cp -r chain chain-hg");
        String want = sh(hgSide, "hg up -qC 71; hg merge -q 70; hg commit -m m -d '0 0' -u 't <t@x>'; hg log -r tip -T '{node}'");
        try (Hg hg = Hg.open(r)) {
            MergeOutcome out = merge(hg, p1, p2).call();
            assertThat(out).isInstanceOf(MergeOutcome.Created.class);
            assertThat(((MergeOutcome.Created) out).node().toHex()).isEqualTo(want);
        }
    }

    /** C-17: whether a removed file is listed is decided against all lowest common ancestors, regardless of {@code preferancestor}. */
    @Test
    void removedFilesAreListedAgainstAllLowestCommonAncestors() throws Exception {
        Path r = repo("cx", "echo r > r; c r; echo v > g; echo x > x; c X; hg up -q 0; echo y > y; c Y\n"
                + "hg up -q 1; hg merge -q 2; c M1; hg up -q 2; hg merge -q 1; hg rm -qf g; c M2\n");
        String x = node(r, "1").toHex();
        Files.writeString(r.resolve(".hg/hgrc"), "[merge]\npreferancestor = " + x + "\n");
        sh(work, "cp -r cx cx-hg");
        String want = sh(work.resolve("cx-hg"),
                "hg up -qC 3; hg merge -q 4; hg commit -m m -d '0 0' -u 't <t@x>'; hg log -r tip -T '{node}'");
        NodeId p1 = node(r, "3");
        NodeId p2 = node(r, "4");
        try (Hg hg = Hg.open(r)) {
            assertThat(((MergeOutcome.Created) merge(hg, p1, p2).call()).node().toHex()).isEqualTo(want);
        }
    }

    /** L-6: identical standin text is not a {@code large} conflict even when the file revisions differ. */
    @Test
    void equalStandinsWithDifferentHistoriesDoNotConflict() throws Exception {
        Path r = repo("lf", "mkdir .hglf; echo 1111 > .hglf/big; c base; echo 2222 > .hglf/big; c ours\n"
                + "hg up -q 0; echo 3333 > .hglf/big; c t1; echo 2222 > .hglf/big; c t2\n");
        try (Hg hg = Hg.open(r)) {
            TreeMergeResult t = hg.treeMerge().setOurs(node(r, "1")).setTheirs(node(r, "3")).call();
            assertThat(t.conflicts()).isEmpty();
        }
    }

    /** P-7: a file whose content and flags in the result equal ours is put in no list. */
    @Test
    void aFileEqualToOursIsInNoList() throws Exception {
        Path r = repo("same", "printf '1\\n2\\n3\\n' > f; printf 'a\\nb\\nc\\nd\\ne\\n' > g; c base\n"
                + "printf 'X\\n2\\n3\\n' > f; printf 'A\\nb\\nc\\nd\\nE\\n' > g; c ours\n"
                + "hg up -q 0; echo tmp > f; printf 'A\\nb\\nc\\nd\\ne\\n' > g; c t1; printf 'X\\n2\\n3\\n' > f; c t2\n");
        try (Hg hg = Hg.open(r)) {
            TreeMergeResult t = hg.treeMerge().setOurs(node(r, "1")).setTheirs(node(r, "3")).call();
            assertThat(t.conflicts()).isEmpty();
            assertThat(t.additions()).isEmpty();
            assertThat(t.deletions()).isEmpty();
        }
    }

    /** C-9, C-9a: the length of a censored revision comes from its content (0 under ignore), not from the size field of the index (the length of the deletion marker). */
    @Test
    void aCensoredTextIsEmptyWhenComparedUnderIgnore() throws Exception {
        Path r = repo("cen", ": > f; echo k > k; c base; echo secret > f; c theirs; echo later > f; c tip\n"
                + "hg --config extensions.censor= censor -r 1 f; hg up -q 0; hg rm -q f; c ours\n");
        try (Hg hg = Hg.open(r)) {
            rejects(() -> hg.treeMerge().setOurs(node(r, "3")).setTheirs(node(r, "1")).call(), HgErrorKind.CENSORED);
        }
        Files.writeString(r.resolve(".hg/hgrc"), "[censor]\npolicy = ignore\n");
        try (Hg hg = Hg.open(r)) {
            assertThat(hg.treeMerge().setOurs(node(r, "3")).setTheirs(node(r, "1")).call().conflicts()).isEmpty();
        }
    }

    /** L-1: two pointers with the same oid are equal without reading the objects. */
    @Test
    void equalLfsPointersAreEqualWithoutTheObjects() throws Exception {
        Path r = repo("lfs", "printf '[extensions]\\nlfs=\\n[lfs]\\ntrack=all()\\nusercache=%s-uc\\n' \"$PWD\" > .hg/hgrc\n"
                + "echo one > f; c base; echo two > f; c ours; hg up -q 0; echo three > f; c t1; echo two > f; c t2\n");
        NodeId ours = node(r, "1");
        NodeId theirs = node(r, "3");
        SafeFiles.deleteTree(r.resolve(".hg/store/lfs/objects"));
        try (Hg hg = Hg.open(r)) {
            TreeMergeResult t = hg.treeMerge().setOurs(ours).setTheirs(theirs).call();
            assertThat(t.conflicts()).isEmpty();
            assertThat(t.additions()).isEmpty();
        }
    }
}
