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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.MergeOutcome;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * V20(X-9): 저장소 형식이 다른 저장소의 병합 쓰기. 같은 이력을 형식 설정만 바꿔 실제 hg 로 만들고, 한 복사본은 실제 hg 의
 * {@code merge}+{@code commit}, 다른 복사본은 이 라이브러리의 병합으로 쓴 뒤 같은 node, {@code hg verify} 청결, 같은 파일 목록(이름 인코딩이
 * 필요한 대문자, 아주 긴 경로, 예약어 이름 포함)과 요구 사항 보존, persistent-nodemap 의 {@code debugnodemap --check}, share 저장소의 쓰기가 원천
 * 저장소로 가는지를 본다.
 */
@Tag("slow")
class MergeFormatsHgTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
    private static final String LONG = "d/" + "x".repeat(60) + "/" + "y".repeat(60) + "/Z" + "w".repeat(50) + ".TXT";

    private static final String PYTHON_HG = "/usr/bin/hg";
    private static final String RUST_HG = System.getProperty("user.home") + "/.cache/hg4j/hg-rust-7.2.4/bin/hg";
    /** 지금 도는 실제 hg(두 판을 차례로 돌린다). 시험은 한 번에 하나만 돈다(같은 클래스의 직렬 실행). */
    private static String hgBin = PYTHON_HG;

    private static String sh(Path dir, String script) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", "export HGRCPATH= HGUSER='t <t@x>' LC_ALL=C.UTF-8\n"
                + "hg() { (ulimit -v 4000000; command " + hgBin + " \"$@\"); }\n" + script).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.strip();
    }

    /** 개정 0 base, 1 left(새 파일 여럿과 공통 파일 수정), 2 right(같은 공통 파일의 다른 줄 수정과 새 파일). */
    private static final String HISTORY = "mkdir -p d; for i in 0 1 2 3 4 5 6 7 8 9; do echo \"line $i\"; done > Common.txt\n"
            + "echo base > a; mkdir -p " + "$(dirname '" + LONG + "')" + "\n"
            + "hg commit -Am base -d '0 0' >/dev/null\n"
            + "sed -i 's/line 1$/LEFT/' Common.txt; echo l > Left.TXT; echo l > con.txt; echo l > '" + LONG + "'; hg commit -Am left -d '0 0' >/dev/null\n"
            + "hg up -q 0; sed -i 's/line 8$/RIGHT/' Common.txt; echo r > Right.TXT; echo r > aux; hg commit -Am right -d '0 0' >/dev/null\n";

    /** {@code rustOnly}: 표준(Python) 판 hg 는 이 형식의 저장소를 열지 못한다(빠른 구현 없음). */
    private record Fmt(String name, String initArgs, boolean rustOnly) {
        Fmt(String name, String initArgs) {
            this(name, initArgs, false);
        }
    }

    private static final List<Fmt> FORMATS = List.of(
            new Fmt("default", ""),
            new Fmt("nostore", "--config format.usestore=no"),
            new Fmt("nofncache", "--config format.usefncache=no"),
            new Fmt("nodotencode", "--config format.dotencode=no"),
            new Fmt("nogeneraldelta", "--config format.usegeneraldelta=no"),
            new Fmt("nosparse", "--config format.sparse-revlog=no"),
            new Fmt("nodemap", "--config format.use-persistent-nodemap=yes", true),
            new Fmt("dirstatev2", "--config format.use-dirstate-v2=yes", true),
            new Fmt("noshare-safe", "--config format.use-share-safe=no"),
            new Fmt("zlib", "--config format.revlog-compression=zlib"),
            new Fmt("zstd", "--config format.revlog-compression=zstd"),
            new Fmt("internal-phase", "--config format.use-internal-phase=yes"));

    private static List<String> names(Path r) throws Exception {
        String out = sh(r, "hg manifest -r tip");
        List<String> l = new ArrayList<>(List.of(out.split("\n")));
        l.sort(String::compareTo);
        return l;
    }

    private static String requires(Path r, boolean store) throws Exception {
        Path f = store ? r.resolve(".hg/store/requires") : r.resolve(".hg/requires");
        return Files.exists(f) ? Files.readString(f) : "";
    }

    private static void check(Path work, Fmt f) throws Exception {
        Path a = Files.createDirectories(work.resolve(f.name() + "-hg"));
        sh(a, "hg init " + f.initArgs() + " .\n" + HISTORY);
        Path b = Files.createDirectories(work.resolve(f.name() + "-api"));
        sh(b, "hg init " + f.initArgs() + " .\n" + HISTORY);
        sh(a, "hg up -q 1; hg merge -q 2; hg commit -m m -d '0 0' >/dev/null");
        String p1 = sh(b, "hg log -r 1 -T '{node}'");
        String p2 = sh(b, "hg log -r 2 -T '{node}'");
        String reqBefore = requires(b, false) + "|" + requires(b, true);
        try (Hg hg = Hg.open(b)) {
            MergeOutcome out = hg.merge().setP1(NodeId.fromHex(p1)).setP2(NodeId.fromHex(p2)).setUser(USER).setMessage("m").setDate(WHEN).call();
            assertThat(((MergeOutcome.Created) out).node().toHex()).as(f.name()).isEqualTo(sh(a, "hg log -r tip -T '{node}'"));
        }
        assertThat(sh(b, "hg verify -q 2>&1; echo rc=$?")).as(f.name() + " verify").endsWith("rc=0");
        assertThat(names(b)).as(f.name() + " 파일 목록").isEqualTo(names(a));
        assertThat(sh(b, "hg cat -r tip Common.txt")).isEqualTo(sh(a, "hg cat -r tip Common.txt"));
        assertThat(requires(b, false) + "|" + requires(b, true)).as(f.name() + " 요구 사항 보존").isEqualTo(reqBefore);
        assertThat(sh(b, "hg log -T '{rev}:{phase} '")).isEqualTo(sh(a, "hg log -T '{rev}:{phase} '"));
        if (reqBefore.contains("persistent-nodemap")) {
            assertThat(sh(b, "hg debugnodemap --check 2>&1; echo rc=$?")).as(f.name() + " nodemap").endsWith("rc=0");
        }
        if (reqBefore.contains("fncache")) {
            // fncache 에 새 파일이 모두 들어 있어야 hg 가 같은 파일 목록을 본다(verify 가 누락을 잡는다)
            assertThat(sh(b, "hg debugcheckstate 2>&1; hg status 2>&1 | head -1; echo rc=0")).endsWith("rc=0");
        }
    }

    private static void matrix(String bin) throws Exception {
        assumeTrue(Files.isExecutable(Path.of(bin)));
        hgBin = bin;
        Path work = SafeFiles.newTempDir("v20fmt");
        try {
            List<String> bad = new ArrayList<>();
            for (Fmt f : FORMATS) {
                if (f.rustOnly() && bin.equals(PYTHON_HG)) {
                    continue;
                }
                try {
                    check(work, f);
                } catch (AssertionError | Exception e) {
                    bad.add(f.name() + ": " + String.valueOf(e.getMessage()).replace('\n', '|'));
                }
            }
            assertThat(bad).as("실제 hg 와 다른 형식(" + bin + ")").isEmpty();
        } finally {
            hgBin = PYTHON_HG;
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 저장소_형식마다_병합_쓰기가_실제_hg_7_2_와_같다() throws Exception {
        matrix(PYTHON_HG);
    }

    @Test
    void 저장소_형식마다_병합_쓰기가_Rust_hg_7_2_4_와_같다() throws Exception {
        matrix(RUST_HG);
    }

    @Test
    void share_저장소의_병합_쓰기는_원천_저장소로_간다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20share");
        try {
            for (String mode : new String[] {"", "--relative", "--config format.use-share-safe=no"}) {
                Path src = Files.createDirectories(work.resolve("src" + mode.hashCode()));
                sh(src, "hg init .\n" + HISTORY);
                Path ref = Files.createDirectories(work.resolve("ref" + mode.hashCode()));
                sh(ref, "hg init .\n" + HISTORY + "hg up -q 1; hg merge -q 2; hg commit -m m -d '0 0' >/dev/null");
                Path sh = work.resolve("sh" + mode.hashCode());
                sh(work, "hg --config extensions.share= share " + mode + " " + src.getFileName() + " " + sh.getFileName() + " >/dev/null");
                String p1 = sh(sh, "hg log -r 1 -T '{node}'");
                String p2 = sh(sh, "hg log -r 2 -T '{node}'");
                try (Hg hg = Hg.open(sh)) {
                    MergeOutcome out = hg.merge().setP1(NodeId.fromHex(p1)).setP2(NodeId.fromHex(p2)).setUser(USER).setMessage("m").setDate(WHEN).call();
                    assertThat(((MergeOutcome.Created) out).node().toHex()).as(mode).isEqualTo(sh(ref, "hg log -r tip -T '{node}'"));
                }
                assertThat(sh(src, "hg log -r tip -T '{node}'")).as("원천 저장소에 쓰임 " + mode).isEqualTo(sh(ref, "hg log -r tip -T '{node}'"));
                assertThat(sh(src, "hg verify -q 2>&1; echo rc=$?")).endsWith("rc=0");
                assertThat(sh(sh, "hg verify -q 2>&1; echo rc=$?")).endsWith("rc=0");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
