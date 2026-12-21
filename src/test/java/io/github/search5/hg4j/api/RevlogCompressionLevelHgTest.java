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
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.repo.RepositoryFormat;
import io.github.search5.hg4j.repo.RevlogCompression;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.SafeFiles;

/**
 * S16 Z-6: 저장할 때의 압축 수준 설정 {@code storage.revlog.zlib.level}(0~9, 기본 6), {@code storage.revlog.zstd.level}(0~22, 기본 3)을 읽는다.
 * 실제 hg 7.2 의 관찰(정답 녹화 {@code gapa-revlog-levels.jsonl.xz}): 범위를 벗어난 값은 쓰기에서
 * {@code abort: invalid value for `storage.revlog.zlib.level` config: 10}, 정수가 아니면 {@code is not a valid integer} 로 거절하고, 저장
 * 방식과 관계없이 두 키를 모두 검사한다. 압축 결과의 바이트는 라이브러리 판에 따라 다를 수 있어 같은지 보지 않고 수준이 높을수록 크기가 줄어드는
 * 방향과 hg 의 크기에서 크게 벗어나지 않음만 본다.
 */
class RevlogCompressionLevelHgTest {
    private static final String HG = "/usr/bin/hg";
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static byte[] text() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 3000; i++) {
            sb.append(i).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static String script(String fmt, String key, String value) {
        return "export HGRCPATH= HGUSER=t LC_ALL=C.UTF-8 HGPLAIN=1\nhg() { (ulimit -v 4000000; command \"$HGBIN\" \"$@\"); }\n"
                + "hg init . --config format.revlog-compression=" + fmt + "\nprintf '[storage]\\n" + key + " = " + value + "\\n' > .hg/hgrc\n"
                + "seq 1 3000 > f; hg ci -Aqm 1\n";
    }

    private static long storedSize(Path repo) throws Exception {
        long n = 0;
        for (String e : new String[] {"data/f.i", "data/f.d"}) {
            Path p = repo.resolve(".hg/store/" + e);
            if (Files.exists(p)) {
                n += Files.size(p);
            }
        }
        return n;
    }

    private static Map<String, Object> hgObserve(Path work, String name, String fmt, String key, String value) throws Exception {
        Path repo = work.resolve("hg-" + name);
        Files.createDirectories(repo);
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", script(fmt, key, value)).directory(repo.toFile()).redirectErrorStream(true);
        pb.environment().put("HGBIN", HG);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1).trim();
        int rc = p.waitFor();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accepted", rc == 0);
        String[] lines = out.isEmpty() ? new String[] {""} : out.split("\n");
        m.put("message", rc == 0 ? "" : lines[lines.length - 1]);
        m.put("size", rc == 0 ? storedSize(repo) : 0L);
        return m;
    }

    private record Ours(boolean accepted, String message, long size, HgErrorKind kind) {}

    private static Ours ours(Path work, String name, String fmt, String key, String value) throws Exception {
        Path repo = work.resolve("ours-" + name);
        OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        RepositoryFormat f = RepositoryFormat.builder().revlogCompression(fmt.equals("zlib") ? RevlogCompression.ZLIB : RevlogCompression.ZSTD).build();
        Hg.init().setDirectory(repo).setOptions(o).setFormat(f).call().close(); // 저장소의 hgrc 에 수준을 적는다(hg 대본과 같다)
        Files.writeString(repo.resolve(".hg/hgrc"), "[storage]\n" + key + " = " + value + "\n");
        try (Hg h = Hg.open(repo, o)) {
            h.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("1").setDate(WHEN)
                    .addChange(new FileChange.Put("f", FileContent.of(text()), null)).call();
            return new Ours(true, "", storedSize(repo), null);
        } catch (HgException e) {
            return new Ours(false, String.valueOf(e.getMessage()), 0, e.kind());
        }
    }

    @Test
    void 압축_수준_설정을_읽고_틀린_값은_hg_처럼_거절한다() throws Exception {
        HgRecording rec = HgRecording.open("gapa-revlog-levels", HG);
        assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        String[][] cases = {
            {"zlib", "revlog.zlib.level", "0"}, {"zlib", "revlog.zlib.level", "1"}, {"zlib", "revlog.zlib.level", "6"},
            {"zlib", "revlog.zlib.level", "9"}, {"zstd", "revlog.zstd.level", "1"}, {"zstd", "revlog.zstd.level", "3"},
            {"zstd", "revlog.zstd.level", "22"}, {"zstd", "revlog.zstd.level", "0"},
            {"zlib", "revlog.zlib.level", "10"}, {"zlib", "revlog.zlib.level", "-1"}, {"zlib", "revlog.zlib.level", "abc"},
            {"zstd", "revlog.zlib.level", "10"}, {"zstd", "revlog.zstd.level", "23"}, {"zlib", "revlog.zstd.level", "23"},
            {"zstd", "revlog.zstd.level", "xyz"},
        };
        Path work = SafeFiles.newTempDir("gapa-levels");
        Map<String, Long> sizes = new LinkedHashMap<>();
        try {
            for (String[] c : cases) {
                String name = c[0] + "-" + c[1] + "-" + c[2].replace("-", "m");
                Map<String, Object> hg = rec.obtain(name, script(c[0], c[1], c[2]),
                        () -> hgObserve(work, name, c[0], c[1], c[2]));
                Ours mine = ours(work, name, c[0], c[1], c[2]);
                boolean hgAccepts = (Boolean) hg.get("accepted");
                assertThat(mine.accepted()).as(name + ": hg " + hg.get("message") + " 우리 " + mine.message()).isEqualTo(hgAccepts);
                if (hgAccepts) {
                    long hgSize = ((Number) hg.get("size")).longValue();
                    double tolerance = c[0].equals("zlib") ? 0.05 : 0.15;
                    assertThat((double) mine.size()).as(name + " 크기 hg " + hgSize + " 우리 " + mine.size())
                            .isBetween(hgSize * (1 - tolerance), hgSize * (1 + tolerance));
                    sizes.put(name, mine.size());
                } else {
                    assertThat(mine.kind()).as(name).isEqualTo(HgErrorKind.CONFIG);
                    String hm = String.valueOf(hg.get("message"));
                    if (hm.contains("invalid value")) {
                        assertThat(hm).contains(mine.message());
                    } else {
                        assertThat(mine.message()).contains("is not a valid integer");
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
        rec.flush(false);
        assertThat(rec.mismatches()).isEmpty();
        assertThat(sizes.get("zlib-revlog.zlib.level-0")).as("수준 0 은 압축하지 않아 가장 크다").isGreaterThan(sizes.get("zlib-revlog.zlib.level-9"));
        assertThat(sizes.get("zstd-revlog.zstd.level-1")).as("zstd 수준 1 은 22 보다 크다").isGreaterThan(sizes.get("zstd-revlog.zstd.level-22"));
        assertThat(sizes.get("zstd-revlog.zstd.level-0")).as("zstd 수준 0 은 기본값(3)과 같다").isEqualTo(sizes.get("zstd-revlog.zstd.level-3"));
    }

    @Test
    void 수준을_읽어도_다른_수준으로_쓴_저장소를_읽는다() throws Exception {
        // 저장 형식은 그대로여서 어느 수준으로 쓴 조각이든 같은 글로 읽힌다
        Path work = SafeFiles.newTempDir("gapa-levels2");
        try {
            for (String level : new String[] {"0", "1", "9"}) {
                Path repo = work.resolve("r" + level);
                OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                        .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
                Hg.init().setDirectory(repo).setOptions(o)
                        .setFormat(RepositoryFormat.builder().revlogCompression(RevlogCompression.ZLIB).build()).call().close();
                Files.writeString(repo.resolve(".hg/hgrc"), "[storage]\nrevlog.zlib.level = " + level + "\n");
                try (Hg h = Hg.open(repo, o)) {
                    h.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("1").setDate(WHEN)
                            .addChange(new FileChange.Put("f", FileContent.of(text()), null)).call();
                }
                if (TestHg.available()) {
                    assertThat(TestHg.run(repo, "verify").rc()).as("hg verify 수준 " + level).isZero();
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
