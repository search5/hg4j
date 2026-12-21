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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 읽기 규칙 후보 R3-22(S07 3.1 표 pushvars 파트): 키 모양은 {@code TwoChangegroupPartsTest} 가 이미 실제 hg 와 견주었다. 여기서는 남은
 * payload 모양(같은 키 중복, 대소문자만 다른 키, 값의 NUL, 개행, 비 ASCII 글자(한글), 아주 긴 값, 많은 개수)을 실제 hg 7.2 의
 * {@code unbundle} 이 훅에 넘기는 {@code HG_USERVAR_*} 와 push 의 성패에 견준다.
 */
class PushvarsPayloadShapesHgTest {
    private static byte[] changegroupPart(Path bundle) throws Exception {
        try (InputStream in = Files.newInputStream(bundle);
                BundleReader r = BundleReader.open(in, ExchangeLimits.defaults())) {
            Part p;
            while ((p = r.nextPart()) != null) {
                if (p.kind().equals("changegroup")) {
                    return p.payload().readAllBytes();
                }
            }
        }
        throw new IllegalStateException("no changegroup part");
    }

    private static byte[] body(Path b1, List<PartParam> pushvars) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03".getBytes(StandardCharsets.ISO_8859_1));
            w.writePart("PUSHVARS", pushvars, new byte[0]);
            try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")))) {
                po.write(changegroupPart(b1));
            }
            w.finish();
        }
        return out.toByteArray();
    }

    private static Path newDest(Path dir, String name) throws Exception {
        Path dest = dir.resolve(name);
        assertThat(TestHg.run(dir, "init", dest.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        Files.writeString(dest.resolve(".hg/hgrc"), "[push]\npushvars.server = true\n[hooks]\n"
                + "pretxnchangegroup = env | grep -a '^HG_USERVAR' | sort >> uservars.log\n");
        return dest;
    }

    private static List<String> log(Path dest) throws Exception {
        Path f = dest.resolve("uservars.log");
        return Files.exists(f) ? Files.readAllLines(f, StandardCharsets.ISO_8859_1) : List.of();
    }

    private record Observed(boolean ok, List<String> env, String tip) {}

    private static Observed hg(String hgBin, Path dir, String name, Path bodyFile) throws Exception {
        Path dest = newDest(dir, name);
        TestHg.Out o = TestHg.runWith(hgBin, dir, "-R", dest.toString(), "unbundle", bodyFile.toString());
        String tip = TestHg.runWith(hgBin, dir, "-R", dest.toString(), "log", "-T", "{rev}", "-r", "tip").out().trim();
        return new Observed(o.rc() == 0, log(dest), o.rc() == 0 ? tip : "");
    }

    private static Observed ours(Path dir, String name, byte[] body) throws Exception {
        Path dest = newDest(dir, name);
        PushResponse r;
        try {
            OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
            r = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(body)));
        } catch (RuntimeException | java.io.IOException e) {
            return new Observed(false, log(dest), "");
        }
        String tip = TestHg.run(dir, "-R", dest.toString(), "log", "-T", "{rev}", "-r", "tip").out().trim();
        return new Observed(!r.rejected(), log(dest), r.rejected() ? "" : tip);
    }

    private static List<PartParam> many(int n, Function<Integer, String> value) {
        List<PartParam> l = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            l.add(PartParam.advisory("k" + i, value.apply(i)));
        }
        return l;
    }

    @Test
    void payloadShapesGiveTheSameHookEnvironmentAndOutcomeAsRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("pvshape-");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
            Files.writeString(src.resolve("f"), "v\n");
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "c", "-d", "1 0").rc()).isZero();
            Path b1 = dir.resolve("b1.hg");
            assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "--type", "none-v2", "--base", "null", b1.toString()).rc())
                    .isZero();
            java.util.LinkedHashMap<String, List<PartParam>> cases = new java.util.LinkedHashMap<>();
            cases.put("dup-same-key", List.of(PartParam.advisory("a", "1"), PartParam.advisory("a", "2")));
            cases.put("case-collision", List.of(PartParam.advisory("ab", "1"), PartParam.advisory("AB", "2"), PartParam.advisory("aB", "3")));
            cases.put("value-newline", List.of(PartParam.advisory("a", "x\ny")));
            cases.put("value-cr-tab", List.of(PartParam.advisory("a", "x\r\ty")));
            cases.put("value-empty", List.of(PartParam.advisory("a", "")));
            cases.put("value-nul", List.of(PartParam.advisory("a", "x\0y")));
            cases.put("value-nonascii", List.of(PartParam.advisory("a", "한글")));
            // UTF-8 로 해석되지 않는 값 바이트(예: x 0xe9 0xff y)는 이 비교에 넣지 않는다. 실제 hg 는 바이트를 그대로 훅 환경에 싣지만
            // 이 라이브러리는 훅 환경 값을 Java 문자열로 다루므로 해석되지 않는 바이트가 U+FFFD 로 바뀌어 두 결과가 같지 않다(관찰한 차이).
            cases.put("value-long", List.of(PartParam.advisory("a", "z".repeat(100_000))));
            cases.put("mandatory-key", List.of(PartParam.mandatory("a", "1")));
            cases.put("many-250", many(250, i -> "v" + i));
            cases.put("empty-key", List.of(PartParam.advisory("", "1")));
            for (var e : cases.entrySet()) {
                byte[] body = body(b1, e.getValue());
                Path bodyFile = dir.resolve("body-" + e.getKey() + ".hg");
                Files.write(bodyFile, body);
                Observed h = hg("/usr/bin/hg", dir, "h-" + e.getKey(), bodyFile);
                Observed u = ours(dir, "u-" + e.getKey(), body);
                if (e.getKey().equals("dup-same-key")) {
                    // 의도한 차이(S04 E-11, D-1 확정: 같은 파트 안의 같은 키는 깨끗한 거절). 실제 hg 는 받아들여 나중 값을 쓴다.
                    assertThat(h.ok()).isTrue();
                    assertThat(h.env()).containsExactly("HG_USERVAR_A=2");
                    assertThat(u.ok()).isFalse();
                    assertThat(u.env()).isEmpty();
                    assertThat(TestHg.run(dir, "-R", dir.resolve("u-" + e.getKey()).toString(), "verify", "-q").rc()).isZero();
                    assertThat(TestHg.run(dir, "-R", dir.resolve("u-" + e.getKey()).toString(), "log", "-T", "{rev}").out()).isEmpty();
                    continue;
                }
                assertThat(u.ok()).as(e.getKey() + " ok").isEqualTo(h.ok());
                assertThat(u.env()).as(e.getKey() + " env").isEqualTo(h.env());
                assertThat(u.tip()).as(e.getKey() + " tip").isEqualTo(h.tip());
                if (TestHg.rustAvailable()) {
                    Observed rh = hg(TestHg.RUST, dir, "r-" + e.getKey(), bodyFile);
                    assertThat(rh).as(e.getKey() + " rust vs python").isEqualTo(h);
                }
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
