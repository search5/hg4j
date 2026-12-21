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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * V22: shapes of commit input (R3-29, R3b2-38, 39, 40, 43). The tests pin down behavior observed from the real hg (both the standard
 * and the Rust build) together with the library's own decisions. A decimal integer name consists of at most one sign and ASCII digits
 * only: in hg {@code +5}, {@code -1}, {@code 007} and {@code -0} are integers, while {@code 1_0}, {@code 1e3}, {@code 0x10} and
 * Unicode digits are not.
 */
class V22InputShapesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileContent text(String s) {
        return FileContent.of(s.getBytes(StandardCharsets.UTF_8));
    }

    private static Hg repoWithOneCommit(Path dir, String hgrc) throws Exception {
        Hg.init().setDirectory(dir).setOptions(options()).call().close();
        if (hgrc != null) {
            Files.writeString(dir.resolve(".hg/hgrc"), hgrc);
        }
        Hg hg = Hg.open(dir, options());
        hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("a").setDate(WHEN)
                .addChange(new FileChange.Put("a", text("a"), null)).call();
        return hg;
    }

    private static void kind(org.assertj.core.api.ThrowableAssert.ThrowingCallable c, HgErrorKind k) {
        assertThatThrownBy(c).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(k));
    }

    private static NodeId tip(Hg hg) throws Exception {
        return hg.tags().call().stream().filter(t -> t.name().equals("tip")).findFirst().orElseThrow().node();
    }

    @Test
    void 십진_정수_이름은_부호_하나와_ASCII_숫자뿐이고_branch_tag_bookmark_에_같이_적용된다() throws Exception {
        Path work = SafeFiles.newTempDir("v22sh");
        try (Hg hg = repoWithOneCommit(work.resolve("r"), null)) {
            NodeId tip = tip(hg);
            for (String integer : new String[] {"+5", "-1", "007", "0", "-0", " 7 ", "99999999999999999999999999"}) {
                kind(() -> hg.tag().setParent(new ParentSpec.Node(tip)).setNames(List.of(integer)).setUser(USER).setDate(WHEN).call(),
                        HgErrorKind.TAGNAME);
                kind(() -> hg.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("m").setDate(WHEN)
                        .setBranch(new BranchName(integer)).addChange(new FileChange.Put("b", text("b"), null)).call(), HgErrorKind.BRANCH);
                kind(() -> hg.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("m").setDate(WHEN)
                        .setBookmark(integer, new io.github.search5.hg4j.write.BookmarkExpectation.Absent()).addChange(new FileChange.Put("b", text("b"), null)).call(), HgErrorKind.BOOKMARK);
            }
            int n = 0;
            for (String name : new String[] {"1_0", "1e3", "0x10", "٣", "١٢٣", "５", "+_1", "+ 5", "1.0", "0b1"}) {
                String t = "t" + n;
                var tagged = hg.tag().setParent(new ParentSpec.Node(tip)).setNames(List.of(name)).setUser(USER).setDate(WHEN).setForce(true)
                        .call();
                assertThat(tagged.node()).as("tag " + name).isNotNull();
                var marked = hg.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("k" + t).setDate(WHEN)
                        .setBookmark(name, new io.github.search5.hg4j.write.BookmarkExpectation.Absent()).addChange(new FileChange.Put("c" + n, text("c"), null)).call();
                assertThat(marked.node()).as("bookmark " + name).isNotNull();
                var branched = hg.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("m" + n).setDate(WHEN)
                        .setBranch(new BranchName(name)).setForceBranch(true).addChange(new FileChange.Put("b" + n, text("b"), null)).call();
                assertThat(branched.node()).as("branch " + name).isNotNull();
                n++;
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void phases_new_commit_은_앞뒤_공백을_뗀_소문자_이름이나_0_1_2_뿐이다() throws Exception {
        Path work = SafeFiles.newTempDir("v22sh");
        try {
            int n = 0;
            for (String value : new String[] {"SECRET", "+2", "", "True", "0x2", "Draft", "02", "-1", "3", "secret draft", "internal", "archived"}) {
                repoWithOneCommit(work.resolve("bad" + n++), null).close();
                Files.writeString(work.resolve("bad" + (n - 1)).resolve(".hg/hgrc"), "[phases]\nnew-commit = " + value + "\n");
                try (Hg hg = Hg.open(work.resolve("bad" + (n - 1)), options())) {
                    String shown = value;
                    kind(() -> {
                        hg.commit().setParent(new ParentSpec.Node(tip(hg))).setUser(USER).setMessage("m").setDate(WHEN)
                                .addChange(new FileChange.Put("b", text("b"), null)).call();
                        throw new AssertionError("[" + shown + "] 는 거절되어야 한다");
                    }, HgErrorKind.CONFIG);
                }
            }
            for (String[] ok : new String[][] {{" secret", "secret"}, {"secret ", "secret"}, {"2", "secret"}, {"2 ", "secret"}, {"0", "public"},
                {"public", "public"}, {"1", "draft"}, {"draft", "draft"}}) {
                repoWithOneCommit(work.resolve("ok" + n++), null).close();
                Files.writeString(work.resolve("ok" + (n - 1)).resolve(".hg/hgrc"), "[phases]\nnew-commit = " + ok[0] + "\n");
                try (Hg hg = Hg.open(work.resolve("ok" + (n - 1)), options())) {
                    var r = hg.commit().setParent(new ParentSpec.Node(tip(hg))).setUser(USER).setMessage("m").setDate(WHEN)
                            .addChange(new FileChange.Put("b", text("b"), null)).call();
                    assertThat(r.node()).as("[" + ok[0] + "]").isNotNull();
                    // The parent is draft, so a requested public phase becomes draft (C-36: the more hidden phase wins)
                    String expect = ok[1].equals("public") ? "draft" : ok[1];
                    if (TestHg.available()) {
                        TestHg.Out o = TestHg.run(work.resolve("ok" + (n - 1)), "log", "-r", "tip", "-T", "{phase}");
                        assertThat(o.out()).as("[" + ok[0] + "]").isEqualTo(expect);
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 사용자와_설명의_NUL_과_짝_없는_서로게이트_꺾쇠() throws Exception {
        Path work = SafeFiles.newTempDir("v22sh");
        try (Hg hg = repoWithOneCommit(work.resolve("r"), null)) {
            NodeId tip = tip(hg);
            long before = Files.size(work.resolve("r/.hg/store/00changelog.i"));
            // A lone surrogate is rejected rather than stored as {@code ?} (hg also rejects a user or message that is not UTF-8)
            kind(() -> hg.commit().setParent(new ParentSpec.Node(tip)).setUser(new HgUser("a\ud800b")).setMessage("m").setDate(WHEN)
                    .addChange(new FileChange.Put("b", text("b"), null)).call(), HgErrorKind.USER);
            kind(() -> hg.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("a\udc00b").setDate(WHEN)
                    .addChange(new FileChange.Put("b", text("b"), null)).call(), HgErrorKind.MESSAGE);
            // A NUL in the user cannot be observed through hg (arguments cannot contain NUL), so the library rejects it
            kind(() -> hg.commit().setParent(new ParentSpec.Node(tip)).setUser(new HgUser("a\0b")).setMessage("m").setDate(WHEN)
                    .addChange(new FileChange.Put("b", text("b"), null)).call(), HgErrorKind.USER);
            assertThat(Files.size(work.resolve("r/.hg/store/00changelog.i"))).isEqualTo(before);
            assertThatThrownBy(() -> new FileChange.Put("a\ud800", text("b"), null)).isInstanceOf(IllegalArgumentException.class);
            // A NUL in the message is stored as it is by hg (observed)
            var r = hg.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("ab\0cd").setDate(WHEN)
                    .addChange(new FileChange.Put("b", text("b"), null)).call();
            // Angle brackets and an empty email are stored as they are (hg does not validate the user text)
            for (String u : new String[] {"a<b", "<a@b>", "a <b", "Name <>"}) {
                var rr = hg.commit().setParent(new ParentSpec.Node(r.node())).setUser(new HgUser(u)).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Put("u" + u.hashCode(), text("b"), null)).call();
                if (TestHg.available()) {
                    TestHg.Out o = TestHg.run(work.resolve("r"), "log", "-r", rr.node().toHex(), "-T", "{author}");
                    assertThat(o.out()).isEqualTo(u);
                }
            }
            if (TestHg.available()) {
                TestHg.Out o = TestHg.run(work.resolve("r"), "log", "-r", r.node().toHex(), "-T", "{desc|json}");
                assertThat(o.out()).isEqualTo("\"ab\\u0000cd\"");
                assertThat(TestHg.run(work.resolve("r"), "verify", "-q").rc()).isZero();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 하위_저장소_예약_이름은_대소문자_끝의_점과_공백_무시_문자_변형까지_거절한다() throws Exception {
        Path work = SafeFiles.newTempDir("v22sh");
        try (Hg hg = repoWithOneCommit(work.resolve("r"), null)) {
            NodeId tip = tip(hg);
            for (String bad : new String[] {".hgsub", ".hgsubstate", ".hglf", ".hglf/x", ".HGSUB", ".HgSubState", ".HgLf/x", ".hgsub.", ".hgsub ",
                ".hgsub. .", ".hg‌sub", ".hgsub﻿", ".hglf./x", ".hglf /x", ".h‪gsubstate", ".hglf‍/a/b"}) {
                kind(() -> hg.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Put(bad, text("x"), null)).call(), HgErrorKind.PATH);
            }
            int n = 0;
            for (String ok : new String[] {"d/.hgsub", "d/.hgsubstate", ".hgsubx", ".hgsubstatex", ".hglfx", ".hglfx/y", "x/.hglf", ".hgsu", "hglf",
                ".hgtags", ".hgignore"}) {
                var r = hg.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("m" + n++).setDate(WHEN)
                        .addChange(new FileChange.Put(ok, text("x"), null)).call();
                assertThat(r.node()).as(ok).isNotNull();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 부모_지정의_가장자리는_unknown_으로_거절한다() throws Exception {
        Path work = SafeFiles.newTempDir("v22sh");
        try (Hg hg = repoWithOneCommit(work.resolve("r"), null)) {
            for (long rev : new long[] {-1, -5, 1, 1_000_000_000_000L, Long.MAX_VALUE}) {
                kind(() -> hg.commit().setParent(new ParentSpec.Rev(rev)).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Put("b", text("b"), null)).call(), HgErrorKind.UNKNOWN);
            }
            for (String bm : new String[] {"tip", ".", "null", "0", "7", "x".repeat(40), "ffffffffffffffffffffffffffffffffffffffff"}) {
                kind(() -> hg.commit().setParent(new ParentSpec.Bookmark(bm)).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Put("b", text("b"), null)).call(), HgErrorKind.UNKNOWN);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 긴_경로와_깊은_경로는_성공하거나_저장소를_바꾸지_않고_거절하며_verify_가_통과한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22sh");
        try (Hg hg = repoWithOneCommit(work.resolve("r"), null)) {
            NodeId tip = tip(hg);
            String longPart = "a".repeat(300);
            String atLimit = ("d".repeat(99) + "/").repeat(40) + "f".repeat(4096 - 4000);
            String over = "d/".repeat(5000) + "f";
            String overFlat = ("p".repeat(200) + "/").repeat(40) + "f";
            for (String path : new String[] {longPart, atLimit, "\u00e9".repeat(200), over, overFlat}) {
                boolean tooLong = path.getBytes(StandardCharsets.UTF_8).length > 4096;
                int before = Files.readAllBytes(work.resolve("r/.hg/store/00changelog.i")).length;
                try {
                    var r = hg.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("m").setDate(WHEN)
                            .addChange(new FileChange.Put(path, text("x"), null)).call();
                    assertThat(tooLong).as("길이 " + path.length() + " 는 받아야 한다").isFalse();
                    assertThat(r.node()).isNotNull();
                } catch (HgException e) {
                    assertThat(tooLong).as("길이 " + path.length() + " 는 거절하면 안 된다: " + e.getMessage()).isTrue();
                    assertThat(e.kind()).isEqualTo(HgErrorKind.PATH);
                    assertThat(Files.readAllBytes(work.resolve("r/.hg/store/00changelog.i")).length).isEqualTo(before);
                }
                TestHg.Out vo = TestHg.run(work.resolve("r"), "verify", "-q");
                assertThat(vo.rc()).as("verify after " + path.length() + ": " + vo.out()).isZero();
                assertThat(Files.exists(work.resolve("r/.hg/store/journal"))).isFalse();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
