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
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.repo.RepositoryFormat;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.SafeFiles;

/**
 * Compares the write side of S01 F-24a (delta-info-revlog) with a real hg 7.2: a new filelog header is {@code 000f0001}, a new manifest header is {@code 000b0001},
 * the changelog header is {@code 00000001}, and filelog revisions whose text starts with {@code \1\n} get the {@code 0x0800} flag (for both copy metadata and content escaping).
 * An existing revlog keeps its own header, even when it switches from inline to split storage, and new revisions in it also get {@code 0x0800}. Finally, the repository written by this library
 * is checked with a real hg {@code verify} and {@code debugrename} (copy tracing). The hg observations come from the reference recording {@code gapa-delta-info-write.jsonl.xz}.
 */
class DeltaInfoWriteHgTest {
    private static final String HG = "/usr/bin/hg";
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String[] LOGS = {"00changelog", "00manifest", "data/f", "data/g", "data/esc"};

    private static final String SCRIPT = """
            export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8 HGPLAIN=1 TZ=UTC
            hg() { (ulimit -v 4000000; command "$HGBIN" "$@"); }
            hg init . --config format.use-delta-info-flags=yes
            printf 'a\\nb\\n' > f; printf '\\001\\nhello\\n' > esc
            hg ci -Aqm 1 -d '1700000000 0' -u 't'
            hg cp f g; hg ci -qm 2 -d '1700000001 0' -u 't'
            printf 'a\\nb\\nc\\n' > f; hg ci -qm 3 -d '1700000002 0' -u 't'
            """;

    /** The revlog header (hex) and, per revision, the {@code 0x0800} bit; inline revlogs are handled as well. */
    private static Map<String, Object> inspect(Path repo, String log) throws Exception {
        Path idx = repo.resolve(".hg/store/" + log + ".i");
        Map<String, Object> m = new LinkedHashMap<>();
        if (!Files.exists(idx)) {
            m.put("header", "none");
            return m;
        }
        byte[] b = Files.readAllBytes(idx);
        int header = ByteBuffer.wrap(b).getInt(0);
        m.put("header", String.format("%08x", header));
        boolean inline = (header & 0x10000) != 0;
        List<Object> bits = new ArrayList<>();
        int off = 0;
        while (off + 64 <= b.length) {
            int flags = ((b[off + 6] & 0xff) << 8) | (b[off + 7] & 0xff);
            bits.add((flags & 0x0800) != 0 ? "1" : "0");
            off += 64 + (inline ? ByteBuffer.wrap(b).getInt(off + 8) : 0);
        }
        m.put("meta", bits);
        return m;
    }

    private static Map<String, Object> hgObserve(Path work) throws Exception {
        Path repo = work.resolve("hgrepo");
        Files.createDirectories(repo);
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", SCRIPT).directory(repo.toFile()).redirectErrorStream(true);
        pb.environment().put("HGBIN", HG);
        Process q = pb.start();
        q.getInputStream().readAllBytes();
        assertThat(q.waitFor()).isZero();
        Map<String, Object> out = new LinkedHashMap<>();
        for (String log : LOGS) {
            out.put(log, inspect(repo, log));
        }
        out.put("repo", HgRecording.snapshotRepo(repo));
        return out;
    }

    private static Hg open(Path repo) throws Exception {
        return Hg.open(repo, options());
    }

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static NodeId commit(Hg hg, ParentSpec parent, String msg, FileChange... changes) throws Exception {
        var c = hg.commit().setParent(parent).setUser(USER).setMessage(msg).setDate(WHEN);
        for (FileChange ch : changes) {
            c.addChange(ch);
        }
        return c.call().node();
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    @Test
    void 새_저장소의_헤더와_0x0800_이_실제_hg_와_같다() throws Exception {
        HgRecording rec = HgRecording.open("gapa-delta-info-write", HG);
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Path work = SafeFiles.newTempDir("gapa-di");
        try {
            Map<String, Object> hg = rec.obtain("seq", SCRIPT, () -> hgObserve(work));
            rec.flush(false);
            Path mine = work.resolve("mine");
            try (Hg h = Hg.init().setDirectory(mine).setOptions(options())
                    .setFormat(RepositoryFormat.builder().deltaInfoFlags(true).build()).call()) {
                NodeId c1 = commit(h, new ParentSpec.Root(), "1", put("f", "a\nb\n"), put("esc", "\1\nhello\n"));
                NodeId c2 = commit(h, new ParentSpec.Node(c1), "2",
                        new FileChange.Copy("f", "g", null, null));
                commit(h, new ParentSpec.Node(c2), "3", put("f", "a\nb\nc\n"));
            }
            for (String log : LOGS) {
                assertThat(inspect(mine, log)).as(log).isEqualTo(hg.get(log));
            }
            if (TestHg.available()) {
                assertThat(TestHg.run(mine, "verify").rc()).as("hg verify").isZero();
                TestHg.Out l = TestHg.run(mine, "debugrename", "-r", "1", "g");
                assertThat(l.out()).as("복사 추적(debugrename)").contains("g renamed from f:");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void 이미_있는_revlog_의_헤더는_지키고_분리로_바뀔_때도_지킨다() throws Exception {
        HgRecording rec = HgRecording.open("gapa-delta-info-write", HG);
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Path work = SafeFiles.newTempDir("gapa-di2");
        try {
            Map<String, Object> hg = rec.obtain("seq", SCRIPT, () -> hgObserve(work));
            rec.flush(false);
            Path repo = work.resolve("restored");
            HgRecording.restoreRepo((Map<String, Object>) hg.get("repo"), repo);
            Random rnd = new Random(11);
            NodeId tip;
            try (Hg h = open(repo)) {
                tip = h.resolve().setName("tip").call();
                // Append 10 KiB of random text thirty times to push f past the inline limit (128 KiB), and add a revision starting with \1\n to esc
                for (int i = 0; i < 30; i++) {
                    StringBuilder sb = new StringBuilder();
                    for (int k = 0; k < 10_000; k++) {
                        sb.append((char) ('a' + rnd.nextInt(26)));
                        if (k % 70 == 69) {
                            sb.append('\n');
                        }
                    }
                    tip = commit(h, new ParentSpec.Node(tip), "r" + i, put("f", sb.toString()),
                            put("esc", "\1\nhello " + i + "\n"));
                }
            }
            Map<String, Object> f = inspect(repo, "data/f");
            assertThat(Files.exists(repo.resolve(".hg/store/data/f.d"))).as("f 가 분리형으로 바뀜").isTrue();
            assertThat(f.get("header")).as("분리 뒤에도 정보 비트를 지킨다").isEqualTo("000e0001");
            assertThat(inspect(repo, "00manifest").get("header")).isEqualTo(((Map<String, Object>) hg.get("00manifest")).get("header"));
            assertThat(inspect(repo, "00changelog").get("header")).isEqualTo("00000001");
            List<Object> esc = (List<Object>) inspect(repo, "data/esc").get("meta");
            assertThat(esc).as("esc 의 모든 개정은 \\1\\n 머리").containsOnly("1");
            assertThat(esc).hasSize(31);
            if (TestHg.available()) {
                assertThat(TestHg.run(repo, "verify").rc()).as("hg verify").isZero();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
