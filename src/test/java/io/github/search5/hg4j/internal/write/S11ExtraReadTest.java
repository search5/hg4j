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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.model.BranchHead;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * S01 F-47~F-51, S11 B-2(읽기 보강 R3-02): changelog 의 extra 칸을 읽는 규칙을 쓰기 부호화로는 만들 수 없는 모양까지 실제 hg 7.2 와 견준다
 * (모르는 이스케이프, 홀로 있는 백슬래시, 같은 키 둘, 빈 키, 빈 값의 branch, close 의 값). 저장소는 changeset 글을 바이트로 직접 써서 만든다.
 * 기준은 {@code hg branches -c} 의 이름과 닫힘 표시와 {@code hg log -T json} 의 branch 와 extra 이다.
 */
class S11ExtraReadTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static byte[] replace(byte[] text, byte[] from, byte[] to) {
        String s = new String(text, StandardCharsets.ISO_8859_1);
        String f = new String(from, StandardCharsets.ISO_8859_1);
        int i = s.indexOf(f);
        assertThat(i).isGreaterThanOrEqualTo(0);
        return (s.substring(0, i) + new String(to, StandardCharsets.ISO_8859_1) + s.substring(i + f.length())).getBytes(StandardCharsets.ISO_8859_1);
    }

    private record Case(String name, String extraText) {}

    @Test
    void oddExtraEntriesReadLikeTheRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        List<Case> cases = List.of(
                new Case("ok-branch", "branch:feature"),
                new Case("close-1", "branch:b1\0close:1"),
                new Case("close-0", "branch:b2\0close:0"),
                new Case("close-empty", "branch:b3\0close:"),
                new Case("close-word", "branch:b4\0close:yes"),
                new Case("branch-empty", "branch:"),
                new Case("branch-escaped-newline", "branch:a\\nb"),
                new Case("unknown-escape", "k:a\\x"),
                new Case("lone-backslash", "k:a\\"),
                new Case("dup-key", "k:1\0k:2"),
                new Case("empty-key", ":v"),
                new Case("two-colons", "k:a:b"),
                new Case("escaped-nul", "k:a\\0b"));
        List<String> diffs = new ArrayList<>();
        for (Case c : cases) {
            RepoBuilder b = new RepoBuilder();
            try {
                b.changesetPatch = t -> replace(t, "zzkey:PLACEHOLDER".getBytes(StandardCharsets.ISO_8859_1), c.extraText().getBytes(StandardCharsets.ISO_8859_1));
                b.commitRaw(Map.of("f", "x\n".getBytes(StandardCharsets.UTF_8)), -1, -1, 1, "t <t@x>".getBytes(StandardCharsets.UTF_8), "d".getBytes(StandardCharsets.UTF_8),
                        List.of(new ExtraEntry("zzkey".getBytes(StandardCharsets.US_ASCII), "PLACEHOLDER".getBytes(StandardCharsets.US_ASCII))));
                TestHg.Out hgLog = TestHg.run(b.root, "--encoding", "utf-8", "log", "-r", "0", "-T", "{branch}");
                TestHg.Out hgBr = TestHg.run(b.root, "--encoding", "utf-8", "branches", "-c");
                String want;
                if (hgLog.rc() != 0 || hgBr.rc() != 0) {
                    // hg 7.2 가 예외로 죽는 입력(unknown exception encountered): 모르는 이스케이프, 홀로 있는 백슬래시. 조용히 고치지 않고
                    // CORRUPT 로 거절한다(B-74; 2026-12-04 결정)
                    want = "ERR";
                } else {
                    want = hgLog.out().trim() + "|" + (hgBr.out().contains("(closed)") ? "CLOSED" : "OPEN");
                }
                String got;
                try (Hg h = Hg.open(b.root, options()).includingSecret()) {
                    String branch = h.changesets().addNode(h.tip().call()).call().values().iterator().next().branch().value();
                    List<BranchHead> heads = h.branches().setIncludeClosed(true).call();
                    boolean closed = heads.stream().anyMatch(x -> x.state() == io.github.search5.hg4j.query.BranchState.CLOSED);
                    got = branch + "|" + (closed ? "CLOSED" : "OPEN");
                } catch (HgException | RuntimeException e) {
                    got = "ERR";
                }
                if (!want.equals(got)) {
                    diffs.add(c.name() + ": hg=" + want.replace("\n", "\\n") + " 우리=" + got.replace("\n", "\\n"));
                }
            } finally {
                b.cleanup();
            }
        }
        assertThat(diffs).as("실제 hg 와 다른 extra 읽기").isEmpty();
    }
}
