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
package io.github.search5.hg4j.internal.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * V06: additional config reading rules. The reference is what real hg 7.2 and Rust hg 7.2.4 do (observed 2026-12-03): a {@code [} in a section line, the range and enumeration errors of server setting values (R3-11),
 * the expanded name in include error messages and {@code ~user}, errors for {@code ui.report_untrusted} values, resource limits (S16 9.2) and random input (R-4).
 */
class ConfigReadHardeningTest {
    private Path d;

    @BeforeEach
    void setUp() throws IOException {
        d = SafeFiles.newTempDir("cfgv06");
        Files.createDirectories(d.resolve("repo/.hg"));
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(d);
    }

    private Path write(String rel, String text) throws IOException {
        Path p = d.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
        return p;
    }

    private ConfigSet load(Map<String, String> env) throws IOException {
        return ConfigLoader.load(env, d.resolve("repo")).config();
    }

    private ServerSettings server(String body) throws IOException {
        write("repo/.hg/hgrc", "[server]\n" + body + "\n");
        return new ServerSettings(load(Map.of("HGRCPATH", "")));
    }

    // ---- (1) the [ in a section line ----

    @Test
    void section_줄에_대괄호가_들면_이름은_여는_괄호_없는_구간이고_여는_괄호가_이름_안에_있으면_오류다() throws IOException {
        // observation (the standard build and the Rust build agree): the name is the longest run after the opening [ that contains no further [, up to ]; text after the ] is ignored
        String[][] ok = {{"[a]b]", "a]b"}, {"[a][b]", "a"}, {"[ab]c]", "ab]c"}, {"[x]]]", "x]]"}, {"[ a ]", " a "},
            {"[a] x [b]", "a"}, {"[a]x", "a"}};
        for (String[] c : ok) {
            write("repo/.hg/hgrc", c[0] + "\nk=1\n");
            assertThat(load(Map.of("HGRCPATH", "")).get(c[1], "k")).as(c[0]).isEqualTo("1");
        }
        String[] bad = {"[a[b]", "[[a]", "[a[b]]", "[[]]", "[b[", "[\\[a]", "[a", "[]", "[", "]"};
        for (String line : bad) {
            write("repo/.hg/hgrc", line + "\nk=1\n");
            assertThatThrownBy(() -> load(Map.of("HGRCPATH", ""))).as(line).isInstanceOf(RepoFormatException.class)
                .hasMessageContaining(":1: " + line);
        }
    }

    // ---- (8) R3-11: range and enumeration errors of server settings ----

    @Test
    void compressionengines_의_모르는_이름과_대문자와_bzip2_는_설정_오류이고_알려진_이름은_순서와_중복을_정리한다() throws IOException {
        for (String bad : new String[] {"foo,zlib", "foo", "ZLIB", "bzip2", "zlib,bzip2,none", "\" zlib\""}) {
            ServerSettings s = server("compressionengines=" + bad);
            assertThatThrownBy(s::compressionEngines).as(bad).isInstanceOf(RepoFormatException.class)
                .hasMessageStartingWith("invalid compression engine defined in server.compressionengines: ")
                .satisfies(e -> assertThat(((RepoFormatException) e).kind()).isEqualTo(HgErrorKind.CONFIG));
        }
        assertThat(server("compressionengines=zlib,zlib").compressionEngines()).containsExactly("zlib");
        assertThat(server("compressionengines=none,zlib,zstd").compressionEngines()).containsExactly("none", "zlib", "zstd");
        assertThat(server("compressionengines = zlib , none").compressionEngines()).containsExactly("zlib", "none");
        assertThat(server("compressionengines=zlib none").compressionEngines()).containsExactly("zlib", "none");
        assertThat(server("compressionengines=zlib,,none").compressionEngines()).containsExactly("zlib", "none");
        assertThat(server("compressionengines=bz2").compressionEngines()).containsExactly("bz2");
        assertThat(server("compressionengines=").compressionEngines()).isEmpty();
    }

    @Test
    void compressionengines_오류는_광고_계산에서도_같은_설정_오류로_나온다() throws IOException {
        write("repo/.hg/hgrc", "[server]\ncompressionengines=foo\n");
        ConfigSet c = load(Map.of("HGRCPATH", ""));
        RepoFacts facts = new RepoFacts(java.util.Set.of("revlogv1"), false, false, false, false);
        assertThatThrownBy(() -> ServerCapabilities.words(c, facts, ServerCapabilities.Transport.HTTP))
            .isInstanceOf(RepoFormatException.class).hasMessageContaining("server.compressionengines: foo");
    }

    @Test
    void 압축_수준_범위_밖은_형_오류와_같은_설정_오류_길이다() throws IOException {
        for (String v : new String[] {"99", "-2", "10"}) {
            assertThatThrownBy(server("zliblevel=" + v)::zlibLevel).as("zliblevel=" + v).isInstanceOf(RepoFormatException.class)
                .hasMessageContaining("server.zliblevel").satisfies(e -> assertThat(((RepoFormatException) e).kind()).isEqualTo(HgErrorKind.CONFIG));
        }
        for (String v : new String[] {"-1", "0", "1", "9"}) {
            assertThat(server("zliblevel=" + v).zlibLevel()).isEqualTo(Long.parseLong(v));
        }
        for (String v : new String[] {"23", "99"}) {
            assertThatThrownBy(server("zstdlevel=" + v)::zstdLevel).as("zstdlevel=" + v).isInstanceOf(RepoFormatException.class)
                .hasMessageContaining("server.zstdlevel");
        }
        // negative values and 0 are accepted by hg too (the fast levels of zstd); the extreme values at the end are clamped and accepted
        for (String v : new String[] {"-1", "0", "3", "22", "-131072", "-1000000", "1_0"}) {
            server("zstdlevel=" + v).zstdLevel();
        }
        assertThatThrownBy(server("zstdlevel=3.5")::zstdLevel).hasMessage("server.zstdlevel is not a valid integer ('3.5')");
        assertThatThrownBy(server("zliblevel=abc")::zlibLevel).hasMessage("server.zliblevel is not a valid integer ('abc')");
    }

    @Test
    void maxhttpheaderlen_은_범위를_검사하지_않고_0과_음수도_그대로_광고한다() throws IOException {
        assertThat(server("maxhttpheaderlen=0").maxHttpHeaderLen()).isZero();
        assertThat(server("maxhttpheaderlen=-5").maxHttpHeaderLen()).isEqualTo(-5);
        assertThat(server("maxhttpheaderlen=100000000").maxHttpHeaderLen()).isEqualTo(100_000_000);
        for (String v : new String[] {"0", "-5"}) {
            write("repo/.hg/hgrc", "[server]\nmaxhttpheaderlen=" + v + "\n");
            RepoFacts facts = new RepoFacts(java.util.Set.of("revlogv1"), false, false, false, false);
            List<String> w = ServerCapabilities.words(load(Map.of("HGRCPATH", "")), facts, ServerCapabilities.Transport.HTTP);
            assertThat(w).contains("httpheader=" + v);
        }
    }

    @Test
    void concurrent_push_mode_의_모르는_값은_오류가_아니라_strict_로_다루고_광고에서_checkheads_가_빠진다() throws IOException {
        for (String v : new String[] {"bogus", "STRICT", "Check-Related", ""}) {
            ServerSettings s = server("concurrent-push-mode=" + v);
            assertThat(s.concurrentPushMode()).as(v).isEqualTo(ServerSettings.ConcurrentPushMode.STRICT);
            write("repo/.hg/hgrc", "[server]\nconcurrent-push-mode=" + v + "\n");
            RepoFacts facts = new RepoFacts(java.util.Set.of("revlogv1"), false, false, false, false);
            String caps = ServerCapabilities.body(load(Map.of("HGRCPATH", "")), facts, ServerCapabilities.Transport.SSH);
            assertThat(caps).as(v).doesNotContain("checkheads");
        }
        assertThat(server("concurrent-push-mode=check-related").concurrentPushMode())
            .isEqualTo(ServerSettings.ConcurrentPushMode.CHECK_RELATED);
    }

    // ---- C-13: include error messages carry the expanded name; ~user ----

    @Test
    void include_오류_글의_이름은_환경_변수와_물결표를_펼친_것이고_폴더_기준으로_합치기_전의_이름이다() throws IOException {
        Files.createDirectories(d.resolve("dd"));
        write("rc8", "%include $EV\n");
        assertThatThrownBy(() -> ConfigLoader.load(Map.of("HGRCPATH", d.resolve("rc8").toString(), "EV", d.resolve("dd").toString()), null))
            .hasMessage("config error at " + d.resolve("rc8") + ":1: cannot include " + d.resolve("dd") + " (Is a directory)");
        write("rc9", "%include ${EV}/\n");
        assertThatThrownBy(() -> ConfigLoader.load(Map.of("HGRCPATH", d.resolve("rc9").toString(), "EV", d.resolve("dd").toString()), null))
            .hasMessage("config error at " + d.resolve("rc9") + ":1: cannot include " + d.resolve("dd") + "/ (Is a directory)");
        write("rc7", "%include ~\n");
        assertThatThrownBy(() -> ConfigLoader.load(Map.of("HGRCPATH", d.resolve("rc7").toString(), "HOME", d.resolve("dd").toString()), null))
            .hasMessage("config error at " + d.resolve("rc7") + ":1: cannot include " + d.resolve("dd") + " (Is a directory)");
    }

    @Test
    void 사용자_이름_물결표는_그_사용자의_홈으로_펼치고_모르는_사용자는_그대로_두어_없는_파일처럼_건너뛴다() throws IOException {
        write("home-alice/h.rc", "[h]\nfrom=alice\n");
        write("rc", "%include ~alice/h.rc\n%include ~nosuchuser/f\n[a]\nk=1\n");
        ConfigSet c = ConfigLoader.load(Map.of("HGRCPATH", d.resolve("rc").toString()), null,
            name -> name.equals("alice") ? d.resolve("home-alice").toString() : null).config();
        assertThat(c.get("h", "from")).isEqualTo("alice");
        assertThat(c.get("a", "k")).isEqualTo("1");
        // if the home is a directory, this is a "cannot include a directory" error as in hg, and the message shows the expanded name
        write("rc2", "%include ~alice\n");
        assertThatThrownBy(() -> ConfigLoader.load(Map.of("HGRCPATH", d.resolve("rc2").toString()), null,
            name -> d.resolve("home-alice").toString()))
            .hasMessage("config error at " + d.resolve("rc2") + ":1: cannot include " + d.resolve("home-alice") + " (Is a directory)");
        // ~user in an HGRCPATH entry follows the same rule
        ConfigSet viaPath = ConfigLoader.load(Map.of("HGRCPATH", "~alice/h.rc"), null,
            name -> name.equals("alice") ? d.resolve("home-alice").toString() : null).config();
        assertThat(viaPath.get("h", "from")).isEqualTo("alice");
    }

    @Test
    void 기본_사용자_조회는_없는_사용자를_null_로_본다() throws IOException {
        write("rc", "%include ~no-such-user-v06-x/f\n[a]\nk=1\n");
        assertThat(ConfigLoader.load(Map.of("HGRCPATH", d.resolve("rc").toString()), null).config().get("a", "k")).isEqualTo("1");
    }

    // ---- (7) ui.report_untrusted ----

    @Test
    void report_untrusted_값이_참거짓이_아니면_hg_처럼_설정_오류다() throws IOException {
        write("rc", "[ui]\nreport_untrusted=maybe\n");
        assertThatThrownBy(() -> ConfigLoader.load(Map.of("HGRCPATH", d.resolve("rc").toString()), d.resolve("repo")))
            .isInstanceOf(RepoFormatException.class).hasMessage("ui.report_untrusted is not a boolean ('maybe')");
        write("rc", "[ui]\nreport_untrusted=false\n");
        assertThat(ConfigLoader.load(Map.of("HGRCPATH", d.resolve("rc").toString()), d.resolve("repo")).warnings()).isEmpty();
    }

    // ---- (4) resource limits (S16 9.2) ----

    @Test
    void include_사슬은_한도보다_훨씬_얕으면_받고_훨씬_깊으면_스택을_쓰지_않고_설정_오류로_거절한다() throws IOException {
        // 150 levels, below the limit of 200, are accepted and 5000 levels, far above it, are rejected (the exact boundary is covered by ConfigLimitBoundaryTest)
        int ok = 150;
        for (int i = 1; i <= ok; i++) {
            write("c/f" + i + ".rc", i == ok ? "[leaf]\nk=1\n" : "%include f" + (i + 1) + ".rc\n");
        }
        assertThat(ConfigLoader.load(Map.of("HGRCPATH", d.resolve("c/f1.rc").toString()), null).config().get("leaf", "k")).isEqualTo("1");
        int deep = 5000;
        for (int i = 1; i <= deep; i++) {
            write("e/f" + i + ".rc", i == deep ? "[leaf]\nk=1\n" : "%include f" + (i + 1) + ".rc\n");
        }
        assertThatThrownBy(() -> ConfigLoader.load(Map.of("HGRCPATH", d.resolve("e/f1.rc").toString()), null))
            .isInstanceOf(RepoFormatException.class).hasMessageContaining("nested too deeply");
    }

    @Test
    void 같은_파일을_여러_번_포함해_읽는_횟수가_불어나는_것은_읽은_파일_수_한도로_막는다() throws IOException {
        // when file i includes file i+1 twice, the number of reads grows as 2^depth (this is not a cycle); the files are small, so the limit on files read (10000) is hit before the total-bytes limit (64 MiB), which ConfigLimitBoundaryTest covers
        int depth = 40;
        for (int i = 1; i <= depth; i++) {
            write("b/f" + i + ".rc", i == depth ? "[leaf]\nk=1\n" : "%include f" + (i + 1) + ".rc\n%include f" + (i + 1) + ".rc\n");
        }
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> ConfigLoader.load(Map.of("HGRCPATH", d.resolve("b/f1.rc").toString()), null))
            .isInstanceOf(RepoFormatException.class).hasMessageContaining("limit");
        assertThat((System.nanoTime() - t0) / 1_000_000_000L).as("초").isLessThan(20);
    }

    @Test
    void 설정_파일_하나가_한도보다_크거나_줄_하나가_너무_길면_메모리에_올리기_전에_거절한다() throws IOException {
        Path big = d.resolve("big.rc");
        try (var out = Files.newOutputStream(big)) {
            byte[] chunk = ("[a]\n" + "k = " + "v".repeat(1000) + "\n").getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < 20_000; i++) { // about 20 MB
                out.write(chunk);
            }
        }
        assertThatThrownBy(() -> ConfigLoader.load(Map.of("HGRCPATH", big.toString()), null))
            .isInstanceOf(RepoFormatException.class).hasMessageContaining("limit");
        Path longLine = d.resolve("long.rc");
        try (var out = Files.newOutputStream(longLine)) {
            out.write("[a]\nk = ".getBytes(StandardCharsets.US_ASCII));
            byte[] chunk = "x".repeat(1 << 16).getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < 32; i++) { // one line of 2 MiB
                out.write(chunk);
            }
            out.write('\n');
        }
        assertThatThrownBy(() -> ConfigLoader.load(Map.of("HGRCPATH", longLine.toString()), null))
            .isInstanceOf(RepoFormatException.class).hasMessageContaining("limit");
    }

    @Test
    void 이어지는_줄이_끝없이_이어져도_한도에서_멈춘다() throws IOException {
        StringBuilder sb = new StringBuilder("[a]\nk = start\n");
        for (int i = 0; i < 200_000; i++) {
            sb.append("  continuation line ").append(i).append(" xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx\n");
        }
        write("rc", sb.toString());
        assertThatThrownBy(() -> ConfigLoader.load(Map.of("HGRCPATH", d.resolve("rc").toString()), null))
            .isInstanceOf(RepoFormatException.class).hasMessageContaining("limit");
    }

    @Test
    void 한도_안의_큰_설정은_그대로_읽는다() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20_000; i++) {
            sb.append("[s").append(i % 100).append("]\nk").append(i).append(" = ").append("v".repeat(50)).append('\n');
        }
        write("rc", sb.toString());
        ConfigSet c = ConfigLoader.load(Map.of("HGRCPATH", d.resolve("rc").toString()), null).config();
        assertThat(c.get("s5", "k5")).isEqualTo("v".repeat(50));
    }

    // ---- (5) R-4 random input ----

    @Test
    void 무작위_바이트와_토막_조합을_읽어도_설정_오류_말고는_예외가_나지_않고_시간이_걸리지_않는다() throws IOException {
        String[] pieces = {"[", "]", "[a]", "[a[", "k", "=", " = ", "v", "\n", "\r\n", "\t", " ", "  ", "#", ";", "%include ",
            "%unset ", "%", "x.rc", "~", "$", "${", "}", "\"", "\\", "é", "﻿", "\0", "ÿ", "%include rc\n", "[a]\nk=1\n"};
        Random rnd = new Random(20261203L);
        long t0 = System.nanoTime();
        for (int round = 0; round < 3000; round++) {
            StringBuilder sb = new StringBuilder();
            int n = 1 + rnd.nextInt(40);
            for (int i = 0; i < n; i++) {
                sb.append(pieces[rnd.nextInt(pieces.length)]);
            }
            Files.write(d.resolve("rc"), sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            Files.write(d.resolve("rnd.bin"), randomBytes(rnd, 1 + rnd.nextInt(200)));
            for (String file : new String[] {"rc", "rnd.bin"}) {
                try {
                    ConfigLoader.load(new LinkedHashMap<>(Map.of("HGRCPATH", d.resolve(file).toString())), null);
                } catch (RepoFormatException expected) {
                    assertThat(expected.kind()).isEqualTo(HgErrorKind.CONFIG);
                }
            }
        }
        assertThat((System.nanoTime() - t0) / 1_000_000_000L).as("초").isLessThan(60);
    }

    private static byte[] randomBytes(Random rnd, int n) {
        byte[] b = new byte[n];
        rnd.nextBytes(b);
        return b;
    }

    @Test
    void 무작위_설정_값을_서버_설정_접근자에_주어도_설정_오류_말고는_예외가_없다() throws IOException {
        String[] vals = {"", "0", "-1", "99", "abc", "1_0", "9999999999999999999999", " 5 ", "true", "maybe", "\"", "zlib,foo", "1.5",
            "check-related", "é", "-0", "+5", "0x10"};
        String[] keys = {"uncompressed", "maxhttpheaderlen", "compressionengines", "zliblevel", "zstdlevel", "concurrent-push-mode",
            "bundle1", "bundle1.push", "preferuncompressed", "bundle2.stream", "disablefullbundle"};
        Random rnd = new Random(7L);
        for (int round = 0; round < 400; round++) {
            StringBuilder sb = new StringBuilder("[server]\n");
            for (String k : keys) {
                sb.append(k).append(" = ").append(vals[rnd.nextInt(vals.length)]).append('\n');
            }
            write("repo/.hg/hgrc", sb.toString());
            ServerSettings s = new ServerSettings(load(Map.of("HGRCPATH", "")));
            List<ThrowingCall> calls = List.of(s::uncompressed, s::maxHttpHeaderLen, s::compressionEngines, s::zlibLevel, s::zstdLevel,
                s::concurrentPushMode, s::bundle1, s::bundle1Push, s::preferUncompressed, s::bundle2Stream, s::disableFullBundle);
            for (ThrowingCall c : calls) {
                try {
                    c.call();
                } catch (RepoFormatException expected) {
                    assertThat(expected.kind()).isEqualTo(HgErrorKind.CONFIG);
                }
            }
        }
    }

    @FunctionalInterface
    private interface ThrowingCall {
        Object call() throws IOException;
    }
}
