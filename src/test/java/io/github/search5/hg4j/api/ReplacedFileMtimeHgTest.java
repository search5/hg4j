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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.SafeFiles;

/**
 * S02 C-3: when a file (bookmarks) is replaced repeatedly within the same second, the mtime of the new file rises to at least the previous mtime's second plus one (observed with real hg 7.2:
 * five consecutive replacements each raise the mtime by one second or more). Recording: {@code gapa-replaced-mtime.jsonl.xz}.
 */
class ReplacedFileMtimeHgTest {
    private static final String HG = "/usr/bin/hg";
    private static final String SCRIPT = """
            export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8 HGPLAIN=1
            hg() { (ulimit -v 4000000; command "$HGBIN" "$@"); }
            hg init .; echo x > f; hg ci -Aqm 1 -d '1700000000 0'
            for i in 1 2 3 4 5 6; do hg bookmark -f b$((i % 2)); stat -c %Y .hg/bookmarks; done
            """;

    private static Map<String, Object> hgObserve(Path work) throws Exception {
        Path dir = work.resolve("hg");
        Files.createDirectories(dir);
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", SCRIPT).directory(dir.toFile()).redirectErrorStream(true);
        pb.environment().put("HGBIN", HG);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThat(p.waitFor()).isZero();
        List<Object> secs = new ArrayList<>();
        for (String l : out.trim().split("\n")) {
            secs.add(Long.parseLong(l.trim()));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("increase", new ArrayList<Object>(deltas(secs)));
        return m;
    }

    private static List<Long> deltas(List<?> secs) {
        List<Long> d = new ArrayList<>();
        for (int i = 1; i < secs.size(); i++) {
            d.add(((Number) secs.get(i)).longValue() - ((Number) secs.get(i - 1)).longValue());
        }
        return d;
    }

    @Test
    void 연달아_교체한_파일의_mtime_이_매번_1초_이상_늘어난다() throws Exception {
        HgRecording rec = HgRecording.open("gapa-replaced-mtime", HG);
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Path work = SafeFiles.newTempDir("gapa-mtime");
        try {
            Map<String, Object> hg = rec.obtain("bookmarks", SCRIPT, () -> hgObserve(work));
            rec.flush(false);
            assertThat((List<?>) hg.get("increase")).isNotEmpty().allSatisfy(x -> assertThat(((Number) x).longValue()).isGreaterThanOrEqualTo(1));
            Path repo = work.resolve("mine");
            OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            List<Long> secs = new ArrayList<>();
            try (Hg h = Hg.init().setDirectory(repo).setOptions(o).call()) {
                NodeId c = h.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t")).setMessage("1")
                        .setDate(OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC))
                        .addChange(new FileChange.Put("f", FileContent.of("x\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)), null))
                        .call().node();
                NodeId d = h.commit().setParent(new ParentSpec.Node(c)).setUser(new HgUser("t")).setMessage("2")
                        .setDate(OffsetDateTime.of(2023, 11, 14, 22, 13, 21, 0, ZoneOffset.UTC))
                        .addChange(new FileChange.Put("f", FileContent.of("y\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)), null))
                        .call().node();
                for (int i = 1; i <= 6; i++) {
                    // the destination must differ each time for the file to be rewritten
                    h.bookmark().setName("b").setTarget(i % 2 == 1 ? c : d).setForce(true).call();
                    secs.add(Files.getLastModifiedTime(repo.resolve(".hg/bookmarks")).to(TimeUnit.SECONDS));
                }
            }
            assertThat(deltas(secs)).as("우리 mtime 초 " + secs).hasSize(5).allSatisfy(d -> assertThat(d).isGreaterThanOrEqualTo(1));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
