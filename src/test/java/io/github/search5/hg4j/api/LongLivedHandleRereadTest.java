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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 오래 사는 핸들. 계약: 연 핸들은 한 시점의 파일과 모순되지 않게 읽고, 다시 열면 바깥 변경이
 * 보인다. 바깥 hg 의 커밋, amend(marker), obsstore 교체, bookmark, phase(share 이면 원본에서)를 사이에 두고, 두고 쓰는 핸들의 조회가
 * 어느 한 시점의 답이고(섞이지 않음), 그 핸들의 쓰기가 바깥 변경을 지우지 않는다.
 */
class LongLivedHandleRereadTest {
    private static void hg(Path repo, String... args) throws Exception {
        List<String> a = new ArrayList<>(List.of("-R", repo.toString(), "--config", "experimental.evolution=all", "--config",
                "extensions.share="));
        a.addAll(List.of(args));
        TestHg.Out o = TestHg.run(repo, a.toArray(String[]::new));
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static List<String> seen(Hg hg) throws Exception {
        List<String> out = new ArrayList<>();
        try (HgCursor<io.github.search5.hg4j.model.Changeset> c = hg.log().setStart(hg.tip().call()).call()) {
            for (var cs : c) {
                out.add(cs.node().toString() + " " + cs.phase() + " " + cs.obsolete());
            }
        }
        for (var b : hg.bookmarks().call()) {
            out.add(b.toString());
        }
        return out;
    }

    private static List<String> now(Path repo) throws Exception {
        try (Hg fresh = Hg.open(repo)) {
            return seen(fresh);
        }
    }

    private static String hgView(Path repo) throws Exception {
        TestHg.Out o = TestHg.run(repo, "-R", repo.toString(), "--config", "experimental.evolution=all", "--config",
                "extensions.share=", "log", "-T", "{node} {phase} {bookmarks}\n");
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out();
    }

    private void scenario(boolean share) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path dir = SafeFiles.newTempDir("llh");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("a"), "1\n");
            hg(src, "ci", "-qAm", "one");
            Path read = src;
            if (share) {
                read = dir.resolve("shared");
                hg(src, "share", "-U", src.toString(), read.toString());
            }
            List<List<String>> states = new ArrayList<>();
            try (Hg kept = Hg.open(read); Hg tipOnly = Hg.open(read)) {
                states.add(now(read));
                assertThat(seen(kept)).isEqualTo(states.get(0));
                tipOnly.tip().call();
                List<String[]> steps = List.of(new String[] {"ci", "-qm", "two"}, new String[] {"ci", "-q", "--amend", "-m", "two!"},
                        // 표식 하나를 지우면 obsstore 가 새 파일로 바뀌어 감춰진 changeset 이 다시 보인다
                        new String[] {"debugobsolete", "--delete", "0"}, new String[] {"bookmark", "-r", "0", "m"},
                        new String[] {"phase", "-p", "-r", "0"});
                int i = 2;
                for (String[] step : steps) {
                    Files.writeString(src.resolve("a"), i++ + "\n");
                    hg(src, step);
                    states.add(now(read));
                    assertThat(seen(kept)).as(String.join(" ", step)).isIn(states);
                    assertThat(seen(tipOnly)).as("tip 만 읽은 핸들: " + String.join(" ", step)).isIn(states);
                }
                // 낡은 핸들의 쓰기: 바깥에서 생긴 changeset, bookmark, phase 가 남아야 한다
                String before = hgView(read);
                kept.bookmark().setName("mine").setTarget(kept.tip().call()).call();
                tipOnly.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(tipOnly.tip().call()))
                        .setUser(new io.github.search5.hg4j.HgUser("t <t@example.org>")).setMessage("kept")
                        .addChange(new io.github.search5.hg4j.write.FileChange.Put("kept",
                                io.github.search5.hg4j.FileContent.of(new byte[] {1}), null)).call();
                String after = hgView(read);
                assertThat(TestHg.run(read, "-R", read.toString(), "--config", "extensions.share=", "verify", "-q").rc()).isZero();
                for (String line : before.split("\n")) {
                    String[] f = line.split(" ", 3);
                    assertThat(after).contains(f[0] + " " + f[1]);
                    if (f.length > 2 && !f[2].isBlank()) {
                        assertThat(after).contains(f[2].strip());
                    }
                }
                assertThat(after).contains("mine");
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void aKeptHandleStaysConsistentAndDoesNotUndoOutsideChanges() throws Exception {
        scenario(false);
    }

    @Test
    void aKeptHandleOnAShareStaysConsistentWithChangesToTheSource() throws Exception {
        scenario(true);
    }
}
