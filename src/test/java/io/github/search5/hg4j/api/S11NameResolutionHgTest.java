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
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S11 3.1(읽기 보강 R3b3-16, 17, 19): 이름 해석의 가장자리 입력을 실제 hg 7.2 의 같은 입력(따옴표를 친 기호)과 견준다. 정수의 비표준 모양,
 * 20자리 넘는 십진수, 대소문자만 다른 이름, 유니코드 정규화 차이(NFC 와 NFD), 공백이 든 이름, 선행 후행 공백, 16진 접두. 기본 범위가 아닌
 * secret 포함 범위로 견준다(hg 를 저장소 컴퓨터에서 실행한 것과 같음: 3.1 R-3).
 */
class S11NameResolutionHgTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String hg(Path dir, String... args) throws Exception {
        String[] full = new String[args.length + 2];
        full[0] = "--encoding";
        full[1] = "utf-8";
        System.arraycopy(args, 0, full, 2, args.length);
        TestHg.Out o = TestHg.run(dir, full);
        assertThat(o.rc()).as(String.join(" ", full) + ": " + o.out()).isZero();
        return o.out();
    }

    private static String hgResolve(Path dir, String name) throws Exception {
        String[] full = {"--encoding", "utf-8", "log", "-r", "'" + name.replace("\\", "\\\\").replace("'", "\\'") + "'", "-T", "{node}"};
        TestHg.Out o = TestHg.run(dir, full);
        if (o.rc() == 0) {
            return o.out();
        }
        String m = o.out();
        if (m.contains("ambiguous identifier")) {
            return "AMBIGUOUS";
        }
        if (m.contains("hidden")) {
            return "HIDDEN";
        }
        return "UNKNOWN";
    }

    private static String ours(Hg h, String name) {
        try {
            return h.resolve().setName(name).call().toHex();
        } catch (HgException e) {
            HgErrorKind k = e.kind();
            return k == HgErrorKind.AMBIGUOUS ? "AMBIGUOUS" : k == HgErrorKind.HIDDEN ? "HIDDEN" : "UNKNOWN";
        }
    }

    /**
     * 의도한 차이(S11 D-2)의 다른 얼굴: 접두가 f 로만 이루어졌고(대소문자 무관) 이 접두로 시작하는 실제 개정이 정확히 하나면, hg 는 가상 개정(wdir,
     * ffff...)도 후보라서 AMBIGUOUS 로 답하지만 이 서버에는 wdir 가 없어 그 개정으로 풀린다. 그 경우 기대값을 그 개정으로 바꾼다.
     */
    private static String withoutWdirAmbiguity(String probe, String want, String allNodes) {
        if (!want.equals("AMBIGUOUS") || !probe.matches("(?i)f{1,40}")) {
            return want;
        }
        List<String> real = new ArrayList<>();
        for (String node : allNodes.trim().split("\n")) {
            if (node.startsWith(probe.toLowerCase())) {
                real.add(node);
            }
        }
        return real.size() == 1 ? real.get(0) : want;
    }

    /** 위 변환이 실제로 쓰이는 저장소를 일부러 만든다: 시각을 바꿔 가며 해시가 f 로 시작하는 태그 개정을 찾는다(탐색은 고정 순서라 결정적). */
    @Test
    void fPrefixWithOneRealNodeIsAmbiguousInHgButUniqueHere() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nres3");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            for (int i = 0; i < 3; i++) {
                Files.writeString(dir.resolve("f" + i), i + "\n");
                hg(dir, "commit", "-A", "-m", "c" + i, "-u", "t", "-d", "0 0");
            }
            String fNode = null;
            for (int t = 1; t <= 400 && fNode == null; t++) {
                hg(dir, "tag", "-r", "1", "T" + t, "-u", "t", "-d", t + " 0");
                String tip = hg(dir, "log", "-r", "tip", "-T", "{node}");
                fNode = tip.startsWith("f") ? tip : null;
            }
            Assumptions.assumeTrue(fNode != null, "f 로 시작하는 해시가 400회 안에 안 나옴");
            String all = hg(dir, "log", "-T", "{node}\n");
            long fCount = all.lines().filter(n -> n.startsWith("f")).count();
            assertThat(fCount).as("f 로 시작하는 실제 개정").isEqualTo(1);
            assertThat(hgResolve(dir, "f")).isEqualTo("AMBIGUOUS");
            try (Hg h = Hg.open(dir, options()).includingSecret()) {
                assertThat(ours(h, "f")).isEqualTo(fNode);
                assertThat(withoutWdirAmbiguity("f", "AMBIGUOUS", all)).isEqualTo(fNode);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void edgeNamesResolveLikeTheRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nres");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            for (int i = 0; i < 4; i++) {
                Files.writeString(dir.resolve("f" + i), i + "\n");
                hg(dir, "commit", "-A", "-m", "c" + i, "-u", "t", "-d", "0 0");
            }
            hg(dir, "bookmark", "-r", "1", "Case");
            hg(dir, "bookmark", "-r", "2", "case");
            hg(dir, "bookmark", "-r", "3", "é");
            hg(dir, "bookmark", "-r", "0", "é");
            hg(dir, "bookmark", "-r", "2", "with space");
            // 태그 개정의 시각을 고정한다: 현재 시각이면 개정 해시가 실행마다 달라 f 로 시작하는 해시가 가끔 생기고 아래 f 접두 기대값이 흔들린다
            hg(dir, "tag", "-r", "1", "v 1", "-u", "t", "-d", "1000 0");
            hg(dir, "tag", "-r", "2", "Tag", "-u", "t", "-d", "2000 0");
            List<String> probes = new ArrayList<>(List.of("0", "1", "3", "5", "-1", "-4", "-5", "-6", "00", "000", "007", "-0", "+3", "0x10", "0b1",
                    "99999999999999999999", "123456789012345678901", "123456789012345678901234567890123456789",
                    "99999999999999999999999999999999999999999", " 3", "3 ", "３", "TIP", "Null", "NULL", ".", "tip", "null", "case", "Case",
                    "CASE", "é", "é", "É", "with space", "with  space", "with space ", "v 1", "Tag", "tag", "default", "Default", "@",
                    "a", "b", "e", "f", "0000", "000000000000", "0000000000000000000000000000000000000000", "x~1", "0:3", "tip^", "max(0)"));
            // 모든 node 의 접두(1, 2, 4, 12, 40 자와 대문자)
            String all = hg(dir, "log", "-T", "{node}\n");
            for (String node : all.trim().split("\n")) {
                for (int len : new int[] {1, 2, 4, 12, 39, 40}) {
                    probes.add(node.substring(0, len));
                }
                probes.add(node.toUpperCase());
                probes.add(node.substring(0, 8).toUpperCase());
                probes.add(node + "0");
                probes.add(node.substring(0, 6) + "g");
            }
            try (Hg h = Hg.open(dir, options()).includingSecret()) {
                List<String> diffs = new ArrayList<>();
                for (String p : probes) {
                    String want = hgResolve(dir, p);
                    String got = ours(h, p);
                    if (want.matches("f{40}")) {
                        want = "UNKNOWN"; // 의도한 차이(S11 D-2): hg 는 f, ff... 를 작업 사본 가상 개정(wdir)으로 풀지만 이 서버는 없음 오류
                    }
                    want = withoutWdirAmbiguity(p, want, all);
                    if (!want.equals(got)) {
                        diffs.add("[" + p + "] hg=" + want + " 우리=" + got);
                    }
                }
                assertThat(diffs).as("실제 hg 와 다른 해석").isEmpty();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void oddInputsNeverEscapeAsProgramErrors() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("nres2");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            Files.writeString(dir.resolve("f"), "x\n");
            hg(dir, "commit", "-A", "-m", "c", "-u", "t", "-d", "0 0");
            try (Hg h = Hg.open(dir, options())) {
                for (String p : new String[] {"", " ", " tip", "tip ", "tip\n", "ti\u0000p", "\u0000", "\n", "\r\n", "\ud800", "\udfff", "x".repeat(100_000),
                        "-".repeat(100), "9".repeat(100), "0".repeat(41), "‮", "tip\u0000"}) {
                    String got = ours(h, p);
                    assertThat(got).as("[%s]", p.length() > 20 ? p.substring(0, 20) : p).isEqualTo("UNKNOWN");
                }
                // null 인자는 프로그램 오류(IllegalArgumentException, 2절)
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.resolve().setName(null).call())
                        .isInstanceOf(IllegalArgumentException.class);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
