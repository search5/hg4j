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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.Json;
import vectors.SafeFiles;

/**
 * 정답 밖의 식까지 실제 hg(블랙박스)와 비교한다: 같은 {@code lfs.track} 로 파일 다섯 개를 커밋했을 때 hg 가 LFS 로 둔 파일 집합이
 * {@link LfsTrack} 의 판정과 같고, hg 가 거절하는 식은 우리도 거절한다.
 *
 * <p>정답 녹화: 평소에는 {@code src/test/resources/hg-recordings/lfs-track.jsonl.xz} 의 식마다 hg 판정을 재생한다. 모드와 키는
 * {@link HgRecording}({@code HG4J_HG_LIVE=1} 재녹화, {@code HG4J_HG_CHECK=1} 실제 hg 와 확인).
 */
class LfsTrackHgDifferentialTest {
    private static final Map<String, byte[]> FILES = new LinkedHashMap<>();

    static {
        FILES.put("a.txt", "hello\n".getBytes(StandardCharsets.UTF_8));
        FILES.put("d/e.bin", "abcde".getBytes(StandardCharsets.UTF_8));
        FILES.put("Makefile", "make\n".getBytes(StandardCharsets.UTF_8));
        FILES.put("x.py", "x".getBytes(StandardCharsets.UTF_8));
        FILES.put("sub/y.py", "yy".getBytes(StandardCharsets.UTF_8));
    }

    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = SafeFiles.newTempDir("s09-diff-");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (tmp != null) {
            SafeFiles.deleteTree(tmp);
        }
    }

    /**
     * hg 에 시키는 일의 서술(녹화 키의 해시가 이 글에서 나온다): 식, 파일 이름과 내용, 절차. viaHg 의 절차를 바꾸면 이 글도 같이 바꾼다.
     */
    private static String recipe(String expr) {
        StringBuilder sb = new StringBuilder("hgrc [extensions] lfs= [lfs] track=").append(expr).append("\n");
        FILES.forEach((k, v) -> sb.append(k).append('=').append(new String(v, StandardCharsets.UTF_8)).append('\n'));
        return sb.append("hg commit -Aqm c; hg debugdata <file> 0 -> lfs 포인터면 LFS").toString();
    }

    /** hg 가 LFS 로 둔 파일 집합(녹화 값): {"lfs": [...]} 이고 식을 거절하면 {"lfs": null}. */
    private Map<String, Object> hgDecision(int n, String expr) throws Exception {
        List<String> r = viaHg(n, expr);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lfs", r == null ? null : new ArrayList<Object>(r));
        return m;
    }

    /** hg 가 LFS 로 둔 파일 집합. 식을 거절하면 null. */
    private List<String> viaHg(int n, String expr) throws Exception {
        Path repo = tmp.resolve("r" + n);
        assertThat(TestHg.run(tmp, "init", repo.toString()).rc()).isZero();
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\ntrack=" + expr + "\nusercache=" + tmp.resolve("uc") + "\n");
        for (Map.Entry<String, byte[]> f : FILES.entrySet()) {
            Path p = repo.resolve(f.getKey());
            Files.createDirectories(p.getParent());
            Files.write(p, f.getValue());
        }
        TestHg.Out c = TestHg.run(repo, "commit", "-Aqm", "c");
        if (c.rc() != 0) {
            return null;
        }
        List<String> lfs = new ArrayList<>();
        for (String name : FILES.keySet()) {
            TestHg.Out d = TestHg.run(repo, "debugdata", name, "0");
            if (d.out().startsWith("version https://git-lfs.github.com/spec/v1")) {
                lfs.add(name);
            }
        }
        return lfs;
    }

    private static List<String> viaUs(String expr) {
        try {
            LfsTrack t = LfsTrack.compile(null, expr, null);
            List<String> lfs = new ArrayList<>();
            for (Map.Entry<String, byte[]> f : FILES.entrySet()) {
                if (t.isLfs(f.getKey().getBytes(StandardCharsets.UTF_8), f.getValue().length)) {
                    lfs.add(f.getKey());
                }
            }
            return lfs;
        } catch (RepoFormatException e) {
            return null;
        }
    }

    @Test
    void sameDecisionsAsTheRealHg() throws Exception {
        String[] exprs = {"**", "**.py", "**e.bin", "**Make*", "**.BIN", "path:d", "path:d/e.bin", "path:Make", "path:sub", "path:d/",
                "path:.", "**.py or **.bin", "**.py|**.bin", "**.py+path:sub", "**.py & size(\">1\")", "**.py and not path:sub",
                "not **.py", "!**.py & !**.bin", "!!**.py", "**.py -**.bin", "**.py - sub/**", "**.py-**.bin", "(**.py)", "(**.py or **.bin) and size(\"5\")",
                "size(\"5\")", "size(5)", "size(\">=5\")", "size(\"1b\")", "size('>=5')", "size(\"<2\")", "all()", "none()", "all( )", "none ( )",
                "\"**.bin\"", "'path:d'", "*.py", "Makefile", "a.txt", "glob:*.py", "re:x", "all", "none", "all() or", "", "**.py **.bin",
                "**.py,**.bin", "size()", "size(<5)", "binary()", "exec()", "bogus()", "ALL()", "path:"};
        HgRecording rec = HgRecording.open("lfs-track", "/usr/bin/hg");
        Assumptions.assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        List<String> diffs = new ArrayList<>();
        int n = 0;
        for (String e : exprs) {
            int num = n++;
            Object lfs = rec.obtain("expr:" + e, recipe(e), () -> hgDecision(num, e)).get("lfs");
            List<String> theirs = lfs == null ? null : Json.list(lfs).stream().map(Json::str).toList();
            List<String> ours = viaUs(e);
            if (theirs == null ? ours != null : !theirs.equals(ours)) {
                diffs.add("[" + e + "] hg=" + theirs + " ours=" + ours);
            }
        }
        rec.flush(true);
        System.out.println(rec.summary());
        rec.notices().forEach(System.out::println);
        assertThat(diffs).as("실제 hg 와 다른 식").isEmpty();
        assertThat(rec.mismatches()).as("녹화와 실제 hg 가 다른 식").isEmpty();
    }
}
