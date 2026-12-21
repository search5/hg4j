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

import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 읽기 규칙 후보 R3b1-24, R3b1-25(S05 10a, G-4): clone bundle 자동 생성의 설정 {@code trigger.revs} 와
 * {@code trigger.below-bundled-ratio} 의 값 모양(0, 음수, 낱말, 빈 값, 소수, 모순). 실제 hg 7.2
 * ({@code clonebundles} 확장의 {@code hg admin::clone-bundles-refresh})와 이 라이브러리의 {@code cloneBundles()} 에 같은 순서를 준다:
 * 개정 10개로 점검, 개정 하나를 더하고 다시 점검. 새로 만들었는지(목록의 개정 수)와 성패를 견준다. hg 가 값을 잘못된 설정으로 보고 점검
 * 자체를 거절하면 우리도 거절하는지(저장소는 그대로)를 본다.
 */
class CloneBundleTriggerShapesHgTest {
    private record Obs(boolean firstOk, String afterFirst, boolean secondOk, String afterSecond) {}

    private static final Pattern COUNT = Pattern.compile("full-[a-z0-9]+-v2-(\\d+)_revs");

    /** 목록(manifest)에 광고 중인 bundle 이 담은 개정 수. */
    private static String listing(Path repo) throws Exception {
        Path m = repo.resolve(".hg/clonebundles.manifest");
        if (!Files.isRegularFile(m)) {
            return "-";
        }
        TreeSet<String> counts = new TreeSet<>();
        Matcher mm = COUNT.matcher(Files.readString(m, java.nio.charset.StandardCharsets.ISO_8859_1));
        while (mm.find()) {
            counts.add(mm.group(1));
        }
        return counts.isEmpty() ? "-" : String.join(",", counts);
    }

    private static void commit(Path repo, String name) throws Exception {
        Files.writeString(repo.resolve(name), name + "\n");
        assertThat(TestHg.run(repo, "add", name).rc()).isZero();
        assertThat(TestHg.run(repo, "commit", "-m", name).rc()).isZero();
    }

    private static Path make(Path dir, String name, String conf, boolean realHg) throws Exception {
        Path r = dir.resolve(name);
        assertThat(TestHg.run(dir, "init", r.toString()).rc()).isZero();
        // 실제 hg 의 자동 생성은 올리기 명령이 있어야 돈다(없으면 파이썬 예외): 아무것도 하지 않는 명령을 준다. 이 라이브러리는 그 설정을 읽지 않고 inline 으로 낸다.
        String mode = realHg ? "upload-command=true\ndelete-command=true\nurl-template=http://example.invalid/{basename}\n" : "serve-inline=true\n";
        Files.writeString(r.resolve(".hg/hgrc"), "[extensions]\nclonebundles=\n[clone-bundles]\nauto-generate.formats=gzip-v2\n" + mode + conf);
        for (int i = 0; i < 10; i++) {
            commit(r, "a" + i);
        }
        return r;
    }

    private static Obs hg(Path repo) throws Exception {
        boolean a = TestHg.run(repo, "admin::clone-bundles-refresh").rc() == 0;
        String l1 = listing(repo);
        commit(repo, "b0");
        boolean b = TestHg.run(repo, "admin::clone-bundles-refresh").rc() == 0;
        return new Obs(a, l1, b, listing(repo));
    }

    private static Obs ours(Path repo) throws Exception {
        boolean a = refresh(repo);
        String l1 = listing(repo);
        commit(repo, "b0");
        boolean b = refresh(repo);
        return new Obs(a, l1, b, listing(repo));
    }

    private static boolean refresh(Path repo) {
        try (Hg h = Hg.open(repo)) {
            h.cloneBundles().call();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Test
    void triggerSettingShapesBehaveLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("cbtrigger-");
        try {
            Map<String, String> c = new LinkedHashMap<>();
            c.put("default", "");
            c.put("revs-0", "trigger.revs=0\n");
            c.put("revs-1", "trigger.revs=1\n");
            c.put("revs-2", "trigger.revs=2\n");
            c.put("revs-negative", "trigger.revs=-1\n");
            c.put("revs-word", "trigger.revs=lots\n");
            c.put("revs-empty", "trigger.revs=\n");
            c.put("revs-fraction", "trigger.revs=1.5\n");
            c.put("revs-padded", "trigger.revs= 1 \n");
            c.put("revs-huge", "trigger.revs=99999999999999999999\n");
            c.put("ratio-0", "trigger.below-bundled-ratio=0\n");
            c.put("ratio-1", "trigger.below-bundled-ratio=1\n");
            c.put("ratio-2", "trigger.below-bundled-ratio=2\n");
            c.put("ratio-negative", "trigger.below-bundled-ratio=-0.5\n");
            c.put("ratio-word", "trigger.below-bundled-ratio=high\n");
            c.put("ratio-empty", "trigger.below-bundled-ratio=\n");
            c.put("ratio-nan", "trigger.below-bundled-ratio=nan\n");
            c.put("ratio-inf", "trigger.below-bundled-ratio=inf\n");
            c.put("ratio-exp", "trigger.below-bundled-ratio=1e0\n");
            c.put("ratio-two-dots", "trigger.below-bundled-ratio=0.5.5\n");
            c.put("ratio-percent", "trigger.below-bundled-ratio=95%\n");
            c.put("contradiction-revs-huge-ratio-2", "trigger.revs=1000\ntrigger.below-bundled-ratio=2\n");
            c.put("contradiction-revs-1-ratio-0", "trigger.revs=1\ntrigger.below-bundled-ratio=0\n");
            StringBuilder diffs = new StringBuilder();
            for (Map.Entry<String, String> e : c.entrySet()) {
                Obs h = hg(make(dir, "h-" + e.getKey(), e.getValue(), true));
                Obs o = ours(make(dir, "o-" + e.getKey(), e.getValue(), false));
                System.err.println(e.getKey() + " hg=" + h + " ours=" + o);
                // S05 6절(2026-12-08): 음수, nan, inf, 지수는 파이썬 float 의 우연이라 설정 오류다
                if (java.util.Set.of("revs-negative", "ratio-negative", "ratio-nan", "ratio-inf", "ratio-exp").contains(e.getKey())) {
                    assertThat(o).as(e.getKey()).isEqualTo(ours(make(dir, "w-" + e.getKey(), "trigger.revs=lots\n", false)));
                } else if (!h.equals(o)) {
                    diffs.append(e.getKey()).append(" hg=").append(h).append(" ours=").append(o).append('\n');
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
