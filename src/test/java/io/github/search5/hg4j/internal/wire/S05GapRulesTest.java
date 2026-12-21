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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.exchange.WireCanon;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.junit.jupiter.api.Test;

/** S05 재감사(2차) ② 공백 메우기: 명세 문장마다 시험 이름에 번호를 적었다. */
class S05GapRulesTest {
    private static final String Z = "0".repeat(40);
    private static final String TIP = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";

    private static String caps(WireFixture f) throws Exception {
        return f.text(f.http("capabilities"));
    }

    /** bundle2 광고를 퍼센트 부호를 풀어 줄 단위로 돌려준다. */
    private static List<String> bundle2Lines(String caps) {
        for (String w : caps.strip().split("[ \n]+")) {
            if (w.startsWith("bundle2=")) {
                return List.of(URLDecoder.decode(w.substring(8), StandardCharsets.ISO_8859_1).split("\n"));
            }
        }
        return List.of();
    }

    // ---- S05 W-10a: delta-info-revlog 저장소여도 changegroup 광고에 04 를 더하지 않는다
    @Test
    void w10aDeltaInfoRepositoryStillAdvertisesOnlyChangegroup010203() throws Exception {
        try (WireFixture plain = WireFixture.of("W1-linear", ""); WireFixture di = WireFixture.of("W1-linear", "")) {
            Files.writeString(di.repo.resolve(".hg/requires"), "delta-info-revlog\n", StandardOpenOption.APPEND);
            for (WireFixture f : List.of(plain, di)) {
                List<String> lines = bundle2Lines(caps(f));
                assertThat(lines).contains("changegroup=01,02,03");
                assertThat(lines).noneMatch(l -> l.startsWith("changegroup=") && l.contains("04"));
            }
            // 상대 bundlecaps 에 04 가 있어도 서버가 고르는 판은 01~03 중이다
            WireReplay.Got g = di.http("getbundle", "bundlecaps", "HG20,bundle2=HG20%0Achangegroup%3D04%2C03", "common", Z, "heads", TIP);
            assertThat(g.kind()).isEqualTo("stream");
            String shape = String.join("\n", WireCanon.bundle(g.data()));
            assertThat(shape).doesNotContain(hex("version") + " " + hex("04"));
        }
    }

    private static String hex(String s) {
        return java.util.HexFormat.of().formatHex(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    // ---- S05 W-11: 광고하지 않는 낱말(실험 설정을 켜도)
    @Test
    void w11NeverAdvertisedWordsStayOutEvenWhenTheExperimentalSettingsAreOn() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "[experimental]\nhttppostargs = true\n")) {
            String c = caps(f);
            for (String bad : new String[] {"exp-narrow-1", "exp-ellipses", "v3-exp", "httppostargs", "bundle2-exp", "standardbundle"}) {
                assertThat(c).as(bad).doesNotContain(bad);
            }
            assertThat(c).doesNotContain("stream=v2");
            assertThat(bundle2Lines(c)).noneMatch(l -> l.startsWith("obsmarkers"));
        }
    }

    // ---- S05 W-14a: revset 식은 평가하지 않는다(wire lookup 도 revset 을 받지 않는다)
    @Test
    void w14aLookupDoesNotEvaluateARevsetAndLeavesTheRepositoryAlone() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            byte[] before = Files.readAllBytes(f.repo.resolve(".hg/store/00changelog.i"));
            for (String expr : new String[] {"max(all())", "all()", "tip:0", "0::tip", "heads(all())"}) {
                WireReplay.Got g = f.http("lookup", "key", expr);
                assertThat(f.text(g)).as(expr).startsWith("0 ");
            }
            assertThat(f.text(f.http("lookup", "key", "tip"))).startsWith("1 ");
            assertThat(Files.readAllBytes(f.repo.resolve(".hg/store/00changelog.i"))).isEqualTo(before);
        }
    }

    // ---- S05 W-39a(쓰기가 든 경우): 상한을 넘으면 fail 이지만 이미 실행한 pushkey 는 되돌리지 않는다
    @Test
    void w39aAWriteInsideABatchThatThenExceedsTheAnswerLimitIsKept() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            f.limits = io.github.search5.hg4j.HgLimits.builder().batchResponseMaxBytes(200).build();
            StringBuilder cmds = new StringBuilder("pushkey namespace=bookmarks,key=w39a,old=,new=" + TIP);
            for (int i = 0; i < 20; i++) {
                cmds.append(";heads ");
            }
            assertThat(f.http("batch", "cmds", cmds.toString()).kind()).isEqualTo("fail");
            String bookmarks = Files.exists(f.repo.resolve(".hg/bookmarks")) ? Files.readString(f.repo.resolve(".hg/bookmarks")) : "";
            assertThat(bookmarks).as("앞의 pushkey 결과는 저장소에 남는다").contains("w39a");
            assertThat(f.http("heads").kind()).isEqualTo("text");
        }
    }

    // ---- batch 는 하나라도 실행하기 전에 모든 항목의 모양과 허용 여부를 검증한다(항목을 게으르게 풀어도 이 순서가 유지된다)
    @Test
    void aBatchWithABadOrForbiddenLaterItemRunsNoEarlierWrite() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            String write = "pushkey namespace=bookmarks,key=nowrite,old=,new=" + TIP;
            for (String tail : new String[] {";nospace", ";unbundle heads=", ";heads ;notacommand "}) {
                WireReplay.Got g = f.http("batch", "cmds", write + tail);
                assertThat(g.kind()).as(tail).isNotEqualTo("text");
                String bookmarks = Files.exists(f.repo.resolve(".hg/bookmarks")) ? Files.readString(f.repo.resolve(".hg/bookmarks")) : "";
                assertThat(bookmarks).as("뒤 항목이 틀렸으면 앞의 쓰기도 실행하지 않는다: " + tail).doesNotContain("nowrite");
            }
            assertThat(f.http("heads").kind()).isEqualTo("text");
        }
    }

    // ---- S05 G-18: clonebundles 광고는 목록 파일이 있고 확장이 켜졌을 때만
    @Test
    void g18ClonebundlesIsAdvertisedOnlyWithAManifestAndTheExtension() throws Exception {
        try (WireFixture none = WireFixture.of("W1-linear", "[extensions]\nclonebundles=\n");
                WireFixture off = WireFixture.of("W1-linear", "");
                WireFixture on = WireFixture.of("W1-linear", "[extensions]\nclonebundles=\n")) {
            Files.writeString(off.repo.resolve(".hg/clonebundles.manifest"), "https://x.example/a.hg BUNDLESPEC=gzip-v2\n");
            Files.writeString(on.repo.resolve(".hg/clonebundles.manifest"), "https://x.example/a.hg BUNDLESPEC=gzip-v2\n");
            assertThat(caps(none)).as("목록이 없으면").doesNotContain("clonebundles");
            assertThat(caps(off)).as("확장이 꺼져 있으면").doesNotContain("clonebundles");
            assertThat(caps(on)).as("둘 다 있으면").contains("clonebundles");
        }
    }

    // ---- S05 §7: pull bundle 이 disablefullbundle 보다 먼저다
    @Test
    void s7APullBundleIsServedBeforeDisableFullBundleRefuses() throws Exception {
        try (WireFixture f = WireFixture.of("X-fork", "[server]\ndisablefullbundle = true\n")) {
            String heads = f.text(f.http("heads")).strip();
            WireReplay.Got refused = f.call(WireRequest.Transport.HTTP, "getbundle", List.of("partial-pull"), null, "bundlecaps",
                    "HG20,bundle2=HG20%0Achangegroup%3D02", "common", Z, "heads", heads);
            assertThat(String.join("\n", WireCanon.bundle(refused.data()))).contains(hex("server has pull-based clones disabled"));
            Path pb = f.repo.resolve(".hg/pb.hg");
            Files.writeString(f.repo.resolve(".hg/pullbundles.manifest"), "pb.hg BUNDLESPEC=none-v2 heads=" + heads.replace(" ", ";") + "\n");
            WireReplay.Got served = f.call(WireRequest.Transport.HTTP, "getbundle", List.of("partial-pull"), null, "bundlecaps",
                    "HG20,bundle2=HG20%0Achangegroup%3D02", "common", Z, "heads", heads);
            assertThat(served.data()).isEqualTo(Files.readAllBytes(pb));
        }
    }

    // ---- S10 B-87: (교환 스위치가 꺼진 서버) listkeys obsolete 의 답은 비고 pushkey obsolete 는 0
    @Test
    void b87ObsoleteListkeysIsEmptyAndPushkeyObsoleteAnswersZero() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "[experimental]\nevolution = all\n")) {
            WireReplay.Got keys = f.http("listkeys", "namespace", "obsolete");
            assertThat(keys.kind()).isEqualTo("text");
            assertThat(keys.data()).isEmpty();
            WireReplay.Got pk = f.http("pushkey", "namespace", "obsolete", "key", "dump0", "old", "", "new", "AAAA");
            assertThat(f.text(pk)).startsWith("0");
            Path marker = f.repo.resolve(".hg/store/obsstore");
            assertThat(Files.exists(marker) ? Files.size(marker) : 0L).isZero();
        }
    }

    // ---- S10 D-11(B-56, S07 R-114b): new 가 ffff... 인 pushkey bookmarks 는 0 이고 있던 이름을 지우지 않는다
    @Test
    void d11PushkeyBookmarkToTheWorkingDirectoryNodeIsRefused() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            String head = f.text(f.http("heads")).strip().split(" ")[0];
            assertThat(f.text(f.http("pushkey", "namespace", "bookmarks", "key", "kept", "old", "", "new", head))).startsWith("1");
            Path marks = f.repo.resolve(".hg/bookmarks");
            byte[] before = Files.readAllBytes(marks);
            for (String[] c : new String[][] {{"kept", head}, {"fresh", ""}}) {
                assertThat(f.text(f.http("pushkey", "namespace", "bookmarks", "key", c[0], "old", c[1], "new", "f".repeat(40))))
                        .startsWith("0");
                assertThat(Files.readAllBytes(marks)).isEqualTo(before);
            }
        }
    }

    // ---- S05 W-30: pull bundle 줄의 REQUIREDRAM 은 서버 기계 물리 메모리의 66% 까지(읽기는 S08 R-85d)
    @Test
    void w30PullBundleRequiredRamUsesThePhysicalMemoryOfTheServer() throws Exception {
        String[][] cases = {{"708669603", "y"}, {"675M", "y"}, {"-1", "n"}, {"675%20M", "y"}, {"1_0M", "n"}, {"708669604", "n"},
            {"676M", "n"}, {"abc", "n"}, {"", "n"}, {"20KiB", "n"}, {"1TB", "n"}, {"999G%20", "n"}};
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            f.options.physicalMemory = () -> 1073741824L;
            String heads = f.text(f.http("heads")).strip();
            Path pb = f.repo.resolve(".hg/pb.hg");
            Files.writeString(pb, "PULLBUNDLE-FILE");
            for (String[] c : cases) {
                Files.writeString(f.repo.resolve(".hg/pullbundles.manifest"), "pb.hg BUNDLESPEC=none-v2 REQUIREDRAM=" + c[0] + "\n");
                WireReplay.Got got = f.call(WireRequest.Transport.HTTP, "getbundle", List.of("partial-pull"), null, "bundlecaps",
                        "HG20,bundle2=HG20%0Achangegroup%3D02", "common", "0".repeat(40), "heads", heads);
                assertThat(f.text(got).equals("PULLBUNDLE-FILE")).as(c[0]).isEqualTo(c[1].equals("y"));
            }
        }
    }
}
