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

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.lfs.LfsMode;
import io.github.search5.hg4j.model.LfsFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * changeset 의 files 칸이 manifest 와 어긋난 이력(옛 이력이나 다른 도구가 만든 것)에서
 * {@code Hg.lfsFiles()} 의 "바꾼 것" 모드는 files 칸을 믿는다. 칸에 있는 경로 가운데 그 changeset 에서 LFS 인 것만 경로의 바이트
 * 순으로 한 번씩 낸다. 칸에 없는 경로는 manifest 가 바뀌었어도 내지 않고, manifest 에 없는 경로는 오류 없이 건너뛴다(지운 것
 * 포함이면 부모가 LFS 였던 경우만). 실제 hg 는 {@code log -T "{files}"} 로 같은 칸을 그대로 읽는다. 이 모드에는 hg 의 대응 명령이 없어
 * (hg 의 {@code files "set:lfs()"} 는 manifest 전체) 규칙은 명세(S09 L-16)와 이 시험이 정한다.
 */
class LfsFilesColumnMismatchTest {
    private static final String HEAD = "version https://git-lfs.github.com/spec/v1\n";

    private static byte[] pointer(char oidChar, int size) {
        return (HEAD + "oid sha256:" + String.valueOf(oidChar).repeat(64) + "\nsize " + size + "\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    /** 둘째 changeset 의 files 칸만 {@code column} 으로 바꾼 저장소에서 둘째 changeset 의 바꾼 파일 목록. */
    private static List<String> changedBy(String name, List<String> column, boolean includeDeleted) throws Exception {
        RepoBuilder rb = new RepoBuilder("--config", "format.use-persistent-nodemap=false");
        try {
            Files.writeString(rb.hgDir().resolve("store/requires"), "lfs\n", StandardCharsets.ISO_8859_1, StandardOpenOption.APPEND);
            rb.fileFlags = p -> p.equals("p") ? 0 : 0x2000;
            Map<String, byte[]> c0 = new TreeMap<>();
            c0.put("a", pointer('1', 10));
            c0.put("b", pointer('2', 20));
            c0.put("p", "plain\n".getBytes(StandardCharsets.UTF_8));
            rb.commit(c0, -1, -1, 1);
            rb.changesetPatch = text -> {
                // files 칸(셋째 줄 뒤부터 첫 빈 줄 앞)을 글 그대로 바꾼다(부호화기는 정렬하고 중복을 없애므로 쓸 수 없다)
                String raw = new String(text, StandardCharsets.ISO_8859_1);
                int third = raw.indexOf('\n', raw.indexOf('\n', raw.indexOf('\n') + 1) + 1) + 1;
                int blank = raw.indexOf("\n\n");
                String cut = raw.substring(0, third - 1) + (column.isEmpty() ? "" : "\n" + String.join("\n", column)) + raw.substring(blank);
                return cut.getBytes(StandardCharsets.ISO_8859_1);
            };
            Map<String, byte[]> c1 = new TreeMap<>();
            c1.put("a", pointer('3', 30));
            c1.put("c", pointer('4', 40));
            rb.commit(c1, 0, -1, 2);
            if (TestHg.available()) {
                // 실제 hg 가 같은 changeset 의 글을 읽을 수 있고(색인 해시 검사 통과) 칸이 우리가 쓴 그대로다
                TestHg.Out o = TestHg.run(rb.root, "--config", "extensions.lfs=", "debugdata", "-c", "1");
                assertThat(o.rc()).as(name + " hg 의 changeset 읽기").isZero();
                String raw = o.out();
                int headEnd = raw.indexOf("\n", raw.indexOf("\n", raw.indexOf("\n") + 1) + 1);
                String filesPart = raw.substring(Math.min(headEnd + 1, raw.indexOf("\n\n")), raw.indexOf("\n\n"));
                if (column.isEmpty()) {
                    filesPart = "";
                }
                assertThat(filesPart).as(name + " hg 가 읽은 files 칸").isEqualTo(String.join("\n", column));
            }
            try (Hg hg = Hg.open(rb.root)) {
                List<LfsFile> out = hg.lfsFiles().setRevision(new RevisionSelector.Rev(1)).setMode(LfsMode.CHANGED_BY)
                        .setIncludeDeleted(includeDeleted).call();
                return out.stream().map(f -> f.path() + (f.deleted() ? "(deleted)" : "")).toList();
            }
        } finally {
            SafeFiles.deleteTree(rb.root);
        }
    }

    @Test
    void theFilesColumnIsTrustedAndEachPathIsListedOnce() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Map<String, List<String>> columns = new LinkedHashMap<>();
        columns.put("normal", List.of("a", "c"));
        columns.put("unsorted", List.of("c", "a"));
        columns.put("duplicate", List.of("a", "a", "c", "a"));
        columns.put("ghost-path", List.of("a", "c", "ghost"));
        columns.put("manifest-changed-but-not-listed", List.of("c"));
        columns.put("unchanged-listed", List.of("a", "b", "c", "p"));
        columns.put("empty", List.of());
        Map<String, List<String>> want = new LinkedHashMap<>();
        want.put("normal", List.of("a", "c"));
        want.put("unsorted", List.of("a", "c"));
        want.put("duplicate", List.of("a", "c"));
        want.put("ghost-path", List.of("a", "c"));
        want.put("manifest-changed-but-not-listed", List.of("c"));
        want.put("unchanged-listed", List.of("a", "b", "c"));
        want.put("empty", List.of());
        for (var e : columns.entrySet()) {
            assertThat(changedBy(e.getKey(), e.getValue(), false)).as(e.getKey()).isEqualTo(want.get(e.getKey()));
            // 지운 것 포함: manifest 에 없는 칸의 경로는 부모에도 없으면(ghost) 건너뛴다. 새 값이 있는 경로는 그대로
            assertThat(changedBy(e.getKey(), e.getValue(), true)).as(e.getKey() + " 지운 것 포함").isEqualTo(want.get(e.getKey()));
        }
    }

    /** R3b3-12: 두 조작 모두 경로의 바이트 순이다(UTF-8 이 아닌 경로가 섞여도 글자 순이 아니다). */
    @Test
    void pathsAreOrderedByBytesInBothModes() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        RepoBuilder rb = new RepoBuilder("--config", "format.use-persistent-nodemap=false");
        try {
            Files.writeString(rb.hgDir().resolve("store/requires"), "lfs\n", StandardCharsets.ISO_8859_1, StandardOpenOption.APPEND);
            rb.fileFlags = p -> 0x2000;
            Map<String, byte[]> c0 = new TreeMap<>();
            // 키는 바이트 하나가 글자 하나인 ISO-8859-1 글: "\u00c3\u00a9" 는 UTF-8 로 é, "\u00e9" 는 UTF-8 이 아닌 한 바이트.
            // U+FF01(ef bc 81)과 U+10000(f0 90 80 80)은 Java 글자 순이 바이트 순과 반대이고, 한 바이트 0xff(결과 글 ÿ)도 그렇다
            for (String path : new String[] {"z", "a", "\u00c3\u00a9", "\u00e9", "B", "\u00ff",
                "\u00f0\u0090\u0080\u0080", "\u00ef\u00bc\u0081"}) {
                c0.put(path, pointer((char) ('0' + c0.size()), 5));
            }
            rb.commit(c0, -1, -1, 1);
            try (Hg hg = Hg.open(rb.root)) {
                for (LfsMode mode : LfsMode.values()) {
                    List<String> paths = hg.lfsFiles().setRevision(new RevisionSelector.Rev(0)).setMode(mode).call().stream()
                            .map(LfsFile::path).toList();
                    assertThat(paths).as(mode.toString()).containsExactly("B", "a", "z", "\u00e9", "\u00e9", "\uff01", "\ud800\udc00", "\u00ff");
                }
            }
        } finally {
            SafeFiles.deleteTree(rb.root);
        }
    }
}
