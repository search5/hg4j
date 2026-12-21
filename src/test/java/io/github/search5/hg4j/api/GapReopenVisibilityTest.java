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
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 A-57: 다른 프로세스(실제 hg)가 같은 크기로, 같은 mtime 으로 바꿔 놓은 bookmarks, phaseroots, changelog 가 새로 연 저장소에서 보인다.
 * 이미 읽어 둔 핸들의 조회는 그 시점의 것이지만({@link Hg} 의 설명) 그 핸들의 쓰기는 바깥에서 바뀐 것을 덮지 않는다.
 */
class GapReopenVisibilityTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out().strip();
    }

    /** 파일 크기와 mtime 을 기억했다가, 바뀐 뒤 크기가 같은지 보고 mtime 을 되돌린다. */
    private static void disguised(Path file, Body change) throws Exception {
        long size = Files.size(file);
        FileTime time = Files.getLastModifiedTime(file);
        change.run();
        assertThat(Files.size(file)).as("같은 크기: " + file.getFileName()).isEqualTo(size);
        Files.setLastModifiedTime(file, time);
    }

    private interface Body {
        void run() throws Exception;
    }

    private static Map<String, String> view(Hg h) throws Exception {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("tip", h.resolve().setName("tip").call().toHex());
        m.put("mark", h.resolve().setName("mark").call().toHex());
        NodeId second = h.resolve().setName("1").call();
        m.put("phase1", h.changesets().addNode(second).call().get(second).phase().name());
        return m;
    }

    private static Map<String, String> reopened(Path repo) throws Exception {
        try (Hg fresh = Hg.open(repo, options())) {
            return view(fresh.includingSecret());
        }
    }

    @Test
    void 같은_크기와_같은_mtime_의_교체도_새로_열면_보이고_먼저_연_핸들의_쓰기는_덮지_않는다() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path work = SafeFiles.newTempDir("gap-a57");
        try {
            Path repo = work.resolve("r");
            hg(work, "init", repo.toString());
            for (String n : new String[] {"1", "2", "3"}) {
                Files.writeString(repo.resolve("f" + n), n + "\n");
                hg(repo, "commit", "-Aqm", "c" + n, "-d", "1700000000 0");
            }
            hg(repo, "bookmark", "-i", "-r", "0", "mark");
            hg(repo, "phase", "-f", "-s", "-r", "2");
            try (Hg early = Hg.open(repo, options())) {
                Map<String, String> first = view(early.includingSecret()); // 이 핸들은 여기까지를 읽어 둔다
                assertThat(first.get("phase1")).isEqualTo("DRAFT");
                disguised(repo.resolve(".hg/bookmarks"), () -> hg(repo, "bookmark", "-f", "-i", "-r", "1", "mark"));
                disguised(repo.resolve(".hg/store/phaseroots"), () -> {
                    hg(repo, "phase", "-d", "-r", "2");
                    hg(repo, "phase", "-f", "-s", "-r", "1");
                });
                Map<String, String> second = reopened(repo);
                assertThat(second.get("phase1")).isEqualTo("SECRET");
                assertThat(second.get("mark")).isEqualTo(hg(repo, "log", "-r", "mark", "-T", "{node}"));
                // tip 을 떼어 내고 같은 길이의 다른 changeset 을 올린다(changelog 색인의 크기가 같다)
                disguised(repo.resolve(".hg/store/00changelog.i"), () -> {
                    hg(repo, "--config", "extensions.strip=", "strip", "--no-backup", "-r", "2");
                    hg(repo, "update", "-qC", "1");
                    Files.writeString(repo.resolve("f3"), "9\n");
                    hg(repo, "commit", "-Aqm", "d3", "-s", "-d", "1700000000 0");
                });
                String replaced = hg(repo, "log", "-r", "2", "-T", "{node}");
                try (Hg fresh = Hg.open(repo, options()).includingSecret()) {
                    assertThat(fresh.resolve().setName("2").call()).isEqualTo(NodeId.fromHex(replaced));
                }
                // 낡은 것을 읽어 둔 핸들의 쓰기는 잠금 안에서 다시 읽으므로 바깥의 bookmark, phase, changeset 을 덮지 않는다
                early.bookmark().setName("later").setTarget(NodeId.fromHex(hg(repo, "log", "-r", "0", "-T", "{node}"))).call();
                assertThat(hg(repo, "log", "-r", "mark", "-T", "{rev}")).isEqualTo("1");
                assertThat(hg(repo, "log", "-r", "later", "-T", "{rev}")).isEqualTo("0");
                assertThat(hg(repo, "log", "-T", "{rev}:{phase} ")).isEqualTo("2:secret 1:secret 0:draft");
                assertThat(hg(repo, "log", "-r", "2", "-T", "{node}")).isEqualTo(replaced);
                hg(repo, "verify");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
