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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * init 설정 값과 조합(읽기 보강 R3b2-46, 47): format.revlog-compression 의 빈 값, 쉼표, 대문자, 수준 접미, 중복, 모순 조합, 보류 형식 설정의
 * 모르는 값. 같은 {@code --config} 로 실제 hg 7.2 의 {@code hg init} 을 돌려 성공과 실패, 성공이면 요구 목록이 같아야 한다.
 */
class InitConfigCombosTest {
    private static final List<List<String>> CASES = List.of(
            List.of("format.revlog-compression="), List.of("format.revlog-compression=,"), List.of("format.revlog-compression=ZSTD"),
            List.of("format.revlog-compression=zstd:3"), List.of("format.revlog-compression=zstd,zstd"),
            List.of("format.revlog-compression=zlib,zstd"), List.of("format.revlog-compression= zstd"),
            List.of("format.revlog-compression=bogus"), List.of("format.revlog-compression=bogus,zlib"),
            List.of("format.revlog-compression=zlib"),
            List.of("format.usestore=no", "format.usefncache=yes", "format.dotencode=yes"),
            List.of("format.usegeneraldelta=no", "format.sparse-revlog=yes"), List.of("format.usegeneraldelta=no"),
            List.of("format.usegeneraldelta=no", "format.sparse-revlog=no"), List.of("format.usestore=no"),
            List.of("format.usefncache=no"), List.of("format.usefncache=no", "format.dotencode=yes"),
            List.of("experimental.revlogv2=bogus"), List.of("experimental.revlogv2=enable-unstable-format-and-corrupt-my-data"),
            List.of("experimental.revlogv2=no"), List.of("experimental.treemanifest=maybe"), List.of("experimental.treemanifest=no"),
            List.of("experimental.treemanifest="), List.of("format.use-internal-phase=maybe"),
            List.of("experimental.treemanifest=yes"), List.of("experimental.treemanifest=bogus"), List.of("experimental.revlogv2="),
            List.of("experimental.revlogv2=yes"), List.of("format.exp-archived-phase="), List.of("format.exp-archived-phase=yes"),
            List.of("format.exp-use-changelog-v2=yes"), List.of("format.exp-use-changelog-v2=bogus"),
            List.of("format.exp-use-changelog-v2=enable-unstable-format-and-corrupt-my-data"),
            List.of("format.exp-use-copies-side-data-changeset="), List.of("format.exp-use-copies-side-data-changeset=yes"),
            List.of("format.exp-use-copies-side-data-changeset=no"), List.of("format.sparse-revlog=yes", "format.usegeneraldelta=yes"));

    private static Map<String, Map<String, String>> sections(List<String> lines) {
        Map<String, Map<String, String>> o = new LinkedHashMap<>();
        for (String s : lines) {
            int eq = s.indexOf('=');
            String key = s.substring(0, eq);
            int dot = key.indexOf('.');
            o.computeIfAbsent(key.substring(0, dot), k -> new LinkedHashMap<>()).put(key.substring(dot + 1), s.substring(eq + 1));
        }
        return o;
    }

    private static String requires(Path repo) throws Exception {
        TreeSet<String> all = new TreeSet<>();
        for (String f : new String[] {".hg/requires", ".hg/store/requires"}) {
            Path p = repo.resolve(f);
            if (Files.exists(p)) {
                all.addAll(Files.readAllLines(p));
            }
        }
        return String.join(" ", all);
    }

    @Test
    void 설정_조합마다_성공과_요구_목록이_실제_hg_와_같다() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("icc");
        List<String> diffs = new ArrayList<>();
        try {
            int n = 0;
            for (List<String> c : CASES) {
                Path hgDir = Files.createDirectory(work.resolve("h" + n));
                Path libDir = Files.createDirectory(work.resolve("l" + n)).resolve("r");
                n++;
                List<String> args = new ArrayList<>(List.of("init"));
                for (String s : c) {
                    args.add("--config");
                    args.add(s);
                }
                args.add("r");
                boolean hgOk = TestHg.run(hgDir, args.toArray(String[]::new)).rc() == 0;
                String libReq = null;
                try {
                    RepoInit.create(libDir, RepoInit.specFrom(new EffectiveConfig(new ConfigSet(), sections(c))));
                    libReq = requires(libDir);
                } catch (Exception e) {
                    libReq = null;
                }
                String hgReq = hgOk ? requires(hgDir.resolve("r")) : null;
                boolean held = hgReq != null && (hgReq.contains("treemanifest") || hgReq.contains("exp-"));
                if (held) {
                    // 보류 형식(S15 I-6): hg 는 만들어 주지만 이 라이브러리는 거절한다(의도적 차이)
                    if (libReq != null) {
                        diffs.add(c + ": 보류 형식을 만듦 " + libReq);
                    }
                    continue;
                }
                if (!java.util.Objects.equals(hgReq, libReq)) {
                    diffs.add(c + ": hg=" + hgReq + " lib=" + libReq);
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
        assertThat(diffs).as("실제 hg 와 다른 설정 조합").isEmpty();
    }
}
