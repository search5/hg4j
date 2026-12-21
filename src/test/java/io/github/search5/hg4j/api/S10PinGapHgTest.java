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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S10 B-67b(재감사 2차 ② 공백, T-2): 작업 사본 부모({@code .})와 local tag 가 가리키는 개정은 hidden 이 되지 않아 오류가 아니다. 실제 hg(블랙박스)가
 * 같은 이름에 내는 답과 견준다(스냅샷 녹화가 dirstate 와 localtags 를 담지 않으므로 녹화 없이 직접 돌린다).
 */
class S10PinGapHgTest {
    private static String hg(Path dir, String... args) throws Exception {
        String[] full = new String[args.length + 2];
        full[0] = "--config";
        full[1] = "experimental.evolution.createmarkers=true";
        System.arraycopy(args, 0, full, 2, args.length);
        TestHg.Out o = TestHg.run(dir, full);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    private static String hgAnswer(Path dir, String name) throws Exception {
        TestHg.Out o = TestHg.run(dir, "--config", "experimental.evolution.createmarkers=true", "log", "--rev=" + name, "-T", "{node}");
        return o.rc() == 0 ? "OK " + o.out().trim() : "ERR";
    }

    @Test
    void b67bTheWorkingCopyParentAndALocalTagKeepAnObsoleteChangesetVisible() throws Exception {
        assumeTrue(TestHg.available(), "hg 가 없다");
        Path work = SafeFiles.newTempDir("s10pin");
        try {
            Path dir = work.resolve("r");
            Files.createDirectories(dir);
            hg(dir, "init", ".");
            for (int i = 0; i < 4; i++) {
                Files.writeString(dir.resolve("f" + i), i + "\n");
                hg(dir, "commit", "-A", "-m", "c" + i, "-u", "t", "-d", "0 0");
                if (i < 3) {
                    hg(dir, "update", "-q", "-r", "0");
                }
            }
            // 개정 1, 2, 3 은 각각 0 의 자식(별도 head)
            String n1 = hg(dir, "--hidden", "log", "-r", "1", "-T", "{node}");
            String n2 = hg(dir, "--hidden", "log", "-r", "2", "-T", "{node}");
            String n3 = hg(dir, "--hidden", "log", "-r", "3", "-T", "{node}");
            hg(dir, "debugobsolete", n1);
            hg(dir, "debugobsolete", n2);
            hg(dir, "debugobsolete", n3);
            // 개정 1 은 local tag 가, 개정 2 는 작업 사본 부모가 가리킨다. 개정 3 은 아무도 가리키지 않아 hidden 이다
            Files.writeString(dir.resolve(".hg/localtags"), n1 + " pinned\n");
            hg(dir, "--hidden", "update", "-q", "-r", n2);
            assertThat(hgAnswer(dir, ".")).isEqualTo("OK " + n2);
            assertThat(hgAnswer(dir, "pinned")).isEqualTo("OK " + n1);
            assertThat(hgAnswer(dir, n3)).as("가리키는 이가 없으면 hg 도 오류").isEqualTo("ERR");
            OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            try (Hg h = Hg.open(dir, opts)) {
                assertThat(h.resolve().setName(".").call().toHex()).isEqualTo(n2);
                assertThat(h.resolve().setName("pinned").call().toHex()).isEqualTo(n1);
                assertThat(h.resolve().setName(n1).call().toHex()).isEqualTo(n1);
                assertThat(h.resolve().setName(n2).call().toHex()).isEqualTo(n2);
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.resolve().setName(n3).call()).isInstanceOf(HgException.class);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
