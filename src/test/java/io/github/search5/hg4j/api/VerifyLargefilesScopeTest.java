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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.VerifyReport;
import io.github.search5.hg4j.verify.VerifyProblem;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * verify 의 largefiles 검사에서 현재 개정(lfa 없이), 모든 개정(lfa), 내용 SHA-1(lfc)을 가르는 시험(S15 V 항목 9).
 * 정답은 실제 hg 7.2 의 {@code verify --large/--lfa/--lfc} 를 같은 저장소에 돌려 본 관찰이다(2026-12-04).
 */
class VerifyLargefilesScopeTest {
    private static final String LF = "--config=extensions.largefiles=";

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static void hg(Path dir, String... args) throws Exception {
        String[] all = new String[args.length + 3];
        all[0] = LF;
        all[1] = "--config=ui.username=t";
        // 사용자 캐시를 시험 폴더 안으로 돌린다: hg 가 객체를 하드 링크로 걸어 두므로 기본 캐시(~/.cache/largefiles)를 건드린다
        all[2] = "--config=largefiles.usercache=" + dir.getParent().resolve("cache");
        System.arraycopy(args, 0, all, 3, args.length);
        TestHg.Out o = TestHg.run(dir, all);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
    }

    private static void write(Path p, String s) throws Exception {
        Files.writeString(p, s);
    }

    /** 객체 파일의 내용을 바꾼다. 하드 링크로 걸린 다른 파일이 바뀌지 않게 지우고 새로 쓴다. */
    private static void replaceObject(Path d, String name, String content) throws Exception {
        Path f = d.resolve(".hg/largefiles/" + name);
        Files.delete(f);
        Files.writeString(f, content, StandardCharsets.US_ASCII);
    }

    /** big1 이 세 번 바뀌고(개정 0 1 2) big2 가 개정 3 에 생긴 저장소. 작업 사본 부모는 tip(3). 객체 이름은 내용의 SHA-1. */
    private static Path repo() throws Exception {
        Path d = SafeFiles.newTempDir("lfscope").resolve("r");
        Files.createDirectories(d.getParent());
        Files.createDirectories(d);
        hg(d, "init");
        write(d.resolve("big1"), "one\n");
        hg(d, "add", "--large", "big1");
        hg(d, "commit", "-m", "c1");
        write(d.resolve("big1"), "two\n");
        hg(d, "commit", "-m", "c2");
        write(d.resolve("big1"), "three\n");
        hg(d, "commit", "-m", "c3");
        write(d.resolve("big2"), "other\n");
        hg(d, "add", "--large", "big2");
        hg(d, "commit", "-m", "c4");
        return d;
    }

    private static final String OBJ_REV0 = "c7059bb19433cc3cabaa6236c83d56668a843dd2"; // big1 "one"
    private static final String OBJ_REV1 = "7bbef45b3bc70855010e02460717643125c3beca"; // big1 "two"
    private static final String OBJ_BIG2 = "bea43e7033e19327183416f23fe2ee1b64c25f4a"; // big2 (tip)

    private static VerifyReport run(Path d, boolean large, boolean lfa, boolean lfc) throws Exception {
        try (Hg h = Hg.open(d, options())) {
            VerifyCommand c = h.verify();
            if (large) {
                c.setCheckLargefiles(true).setCheckAllLargefileRevisions(lfa).setCheckLargefileContents(lfc);
            } else {
                c.setCheckAllLargefileRevisions(lfa).setCheckLargefileContents(lfc);
            }
            VerifyReport r = c.call();
            if (r.largefiles() != null) {
                assertThat(r.largefiles().allRevisions()).isEqualTo(lfa);
            }
            assertThat(r.errorCount()).as("항목 %s", r.problems()).isEqualTo(r.problems().stream().filter(x -> x.severity() == io.github.search5.hg4j.verify.Severity.ERROR).count());
            return r;
        }
    }

    private static List<String> texts(VerifyReport r) {
        return r.problems().stream().map(VerifyProblem::description).toList();
    }

    @Test
    void 온전한_저장소는_어느_선택이든_오류가_없다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path d = repo();
        try {
            assertThat(run(d, true, false, false).errorCount()).isZero();
            assertThat(run(d, false, true, false).errorCount()).isZero();
            assertThat(run(d, false, false, true).errorCount()).isZero();
            assertThat(run(d, true, true, true).errorCount()).isZero();
        } finally {
            SafeFiles.deleteTree(d.getParent());
        }
    }

    @Test
    void 옛_개정의_없는_객체는_lfa_일_때만_오류다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path d = repo();
        try {
            Files.delete(d.resolve(".hg/largefiles/" + OBJ_REV0));
            VerifyReport current = run(d, true, false, false);
            assertThat(current.errorCount()).as("현재 개정만: hg 는 오류 0").isZero();
            assertThat(run(d, false, false, true).errorCount()).as("--lfc 만도 현재 개정만").isZero();
            VerifyReport all = run(d, false, true, false);
            assertThat(all.errorCount()).isEqualTo(1);
            assertThat(texts(all).get(0)).contains("references missing").contains(OBJ_REV0);
            assertThat(all.problems().get(0).target()).isEqualTo("big1");
            assertThat(all.problems().get(0).revision()).isEqualTo(0L);
        } finally {
            SafeFiles.deleteTree(d.getParent());
        }
    }

    @Test
    void 내용이_바뀐_객체는_lfc_일_때만_오류이고_현재_개정만_보는지_모든_개정인지는_lfa_가_정한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path d = repo();
        try {
            replaceObject(d, OBJ_REV1, "garbage\n"); // 개정 1 의 객체
            assertThat(run(d, true, true, false).errorCount()).as("존재만 보면 오류 0").isZero();
            assertThat(run(d, true, false, true).errorCount()).as("현재 개정(3)의 객체는 온전함").isZero();
            VerifyReport all = run(d, true, true, true);
            assertThat(all.errorCount()).isEqualTo(1);
            assertThat(texts(all).get(0)).contains("references corrupted").contains(OBJ_REV1);
            assertThat(all.problems().get(0).revision()).isEqualTo(1L);
            // 현재 개정의 객체를 바꾸면 현재만 봐도(lfc) 잡힌다
            replaceObject(d, OBJ_BIG2, "X\n");
            VerifyReport cur = run(d, false, false, true);
            assertThat(cur.errorCount()).isEqualTo(1);
            assertThat(texts(cur).get(0)).contains("references corrupted").contains(OBJ_BIG2);
            assertThat(cur.problems().get(0).revision()).isEqualTo(3L);
        } finally {
            SafeFiles.deleteTree(d.getParent());
        }
    }

    @Test
    void 현재_개정은_작업_사본_부모이고_없으면_아무것도_보지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path d = repo();
        try {
            Files.delete(d.resolve(".hg/largefiles/" + OBJ_REV0));
            hg(d, "update", "-q", "0"); // 작업 사본 부모가 개정 0: 없는 객체를 가리킴(작업 사본 파일은 hg 가 만듦)
            Files.deleteIfExists(d.resolve(".hg/largefiles/" + OBJ_REV0));
            assertThat(run(d, true, false, false).errorCount()).isEqualTo(1);
            hg(d, "update", "-q", "null");
            assertThat(run(d, true, false, true).errorCount()).as("부모가 null 이면 볼 개정이 없다").isZero();
            assertThat(run(d, true, true, false).errorCount()).as("lfa 는 모든 개정").isEqualTo(1);
        } finally {
            SafeFiles.deleteTree(d.getParent());
        }
    }

    /** hg 의 두 줄({@code searching ...}, {@code verified ...})을 보고의 센 값으로 만든 것. */
    private static List<String> lines(VerifyReport r) {
        var l = r.largefiles();
        return l == null ? List.of() : List.of("searching " + l.changesetsSearched() + " changesets for largefiles",
                "verified " + (l.contentsChecked() ? "contents" : "existence") + " of " + l.revisions() + " revisions of " + l.largefiles()
                        + " largefiles");
    }

    private static List<String> hgLines(Path d, String... options) throws Exception {
        String[] all = new String[options.length + 3];
        all[0] = LF;
        all[1] = "--config=largefiles.usercache=" + d.getParent().resolve("cache");
        all[2] = "verify";
        System.arraycopy(options, 0, all, 3, options.length);
        return TestHg.run(d, all).out().lines().filter(x -> x.startsWith("searching ") || x.startsWith("verified ")).toList();
    }

    private static void sameCounts(Path d) throws Exception {
        assertThat(lines(run(d, true, false, false))).isEqualTo(hgLines(d, "--large"));
        assertThat(lines(run(d, false, true, false))).isEqualTo(hgLines(d, "--lfa"));
        assertThat(lines(run(d, false, false, true))).isEqualTo(hgLines(d, "--lfc"));
        assertThat(lines(run(d, true, true, true))).isEqualTo(hgLines(d, "--large", "--lfa", "--lfc"));
    }

    @Test
    void largefiles_센_값은_실제_hg_의_두_줄과_같다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path d = repo();
        try {
            sameCounts(d);
            write(d.resolve("big1"), "one\n"); // A-B-A 와 같은 내용의 두 이름
            write(d.resolve("big3"), "other\n");
            hg(d, "add", "--large", "big3");
            hg(d, "commit", "-m", "c5");
            hg(d, "mv", "big2", "big4");
            hg(d, "commit", "-m", "c6");
            sameCounts(d);
            Files.delete(d.resolve(".hg/largefiles/" + OBJ_BIG2)); // 없는 객체도 센다
            sameCounts(d);
            hg(d, "update", "-q", "null");
            sameCounts(d);
            try (Hg h = Hg.open(d, options())) {
                assertThat(h.verify().call().largefiles()).isNull();
            }
        } finally {
            SafeFiles.deleteTree(d.getParent());
        }
    }

    @Test
    void 빈_저장소의_센_값() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path d = SafeFiles.newTempDir("lfempty").resolve("r");
        try {
            Files.createDirectories(d);
            hg(d, "init");
            sameCounts(d);
        } finally {
            SafeFiles.deleteTree(d.getParent());
        }
    }
}
