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
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S11 3.1 R-1(읽기 보강 R3b3-18): 서버 저장소에 dirstate 가 있고 모양이 이상할 때 {@code .} 의 해석을 실제 hg 7.2 의 {@code hg log -r .} 와 견준다.
 * 없거나 비었으면 영 node, 모르는 p1 은 영 node(hg 는 경고만), p2 만 있어도 p1 이 기준, 40바이트 미만은 hg 가 {@code working directory state
 * appears damaged} 로 중단한다.
 */
class S11DirstateDotTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out();
    }

    private static String hgDot(Path dir) throws Exception {
        TestHg.Out o = TestHg.run(dir, "log", "-r", ".", "-T", "{node}");
        if (o.rc() != 0) {
            return "ERR";
        }
        String out = o.out().trim();
        String[] lines = out.split("\n");
        String last = lines[lines.length - 1]; // 앞의 경고 줄(모르는 부모)은 같은 출력에 섞여 나온다
        return last.isEmpty() ? "0".repeat(40) : last;
    }

    private static String ours(Path dir) {
        try (Hg h = Hg.open(dir, options())) {
            return h.resolve().setName(".").call().toHex();
        } catch (HgException e) {
            return "ERR";
        }
    }

    @Test
    void dotFollowsTheDirstateParentLikeHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("dsdot");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            for (int i = 0; i < 3; i++) {
                Files.writeString(dir.resolve("f" + i), i + "\n");
                hg(dir, "commit", "-A", "-m", "c" + i, "-u", "t", "-d", "0 0");
            }
            Path ds = dir.resolve(".hg/dirstate");
            byte[] good = Files.readAllBytes(ds);
            byte[] p1 = Arrays.copyOfRange(good, 0, 20);
            byte[] unknown = new byte[20];
            Arrays.fill(unknown, (byte) 0x11);
            byte[] zero = new byte[20];
            record Case(String name, byte[] bytes) {}
            Case[] cases = {
                new Case("정상", good),
                new Case("빈 파일", new byte[0]),
                new Case("30바이트", Arrays.copyOf(good, 30)),
                new Case("39바이트", Arrays.copyOf(good, 39)),
                new Case("40바이트(p1 만)", Arrays.copyOf(good, 40)),
                new Case("모르는 p1", concat(unknown, Arrays.copyOfRange(good, 20, good.length))),
                new Case("p1 영, p2 있음", concat(concat(zero, p1), Arrays.copyOfRange(good, 40, good.length))),
                new Case("p1 = p2", concat(concat(p1, p1), Arrays.copyOfRange(good, 40, good.length))),
            };
            for (Case c : cases) {
                Files.write(ds, c.bytes());
                String want = hgDot(dir);
                String got = ours(dir);
                assertThat(got).as("dirstate 모양: %s", c.name()).isEqualTo(want);
            }
            Files.delete(ds);
            assertThat(ours(dir)).as("dirstate 없음").isEqualTo(hgDot(dir)).isEqualTo("0".repeat(40));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
