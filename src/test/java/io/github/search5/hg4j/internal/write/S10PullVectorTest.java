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
import io.github.search5.hg4j.api.PullCommand;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S10 정답 {@code pull.json.xz}(260장면): 로컬 원본에서 pull 한 뒤 phase 와 bookmark 반영(S10 4.3, 5.4, B-50~B-52). 두 저장소의
 * changeset 은 같고 {@code phaseroots}, {@code bookmarks}, 원본의 {@code hgrc} 만 다르다. 재생기(replay.py)의 판정을 따른다:
 * 결과(ok), 쓰기 뒤 {@code bookmarks}, {@code bookmarks.current}, {@code obsstore} 는 바이트, {@code phaseroots} 는 유효 phase.
 */
class S10PullVectorTest {
    private static final HexFormat HEX = HexFormat.of();

    private static void putState(Path repo, Map<?, ?> files) throws Exception {
        for (Map.Entry<?, ?> f : files.entrySet()) {
            Path t = repo.resolve(".hg").resolve((String) f.getKey());
            Files.createDirectories(t.getParent());
            Files.write(t, HEX.parseHex((String) f.getValue()));
        }
    }

    private static String text(Object hex) {
        return new String(HEX.parseHex((String) hex), StandardCharsets.UTF_8);
    }

    // S10 B-27, B-86: 원본의 secret 은 오지 않고, pull 뒤의 상태(obsstore 포함)가 정답과 같다
    @Test
    void pullScenes() throws Exception {
        List<?> scenes = (List<?>) Vectors.json("S10", "pull.json.xz");
        assertThat(scenes).hasSize(260);
        RepoBundle bundle = Vectors.bundle("S10", "repos.tar.xz");
        List<String> failures = new ArrayList<>();
        for (Object o : scenes) {
            Map<?, ?> c = (Map<?, ?>) o;
            String name = (String) c.get("repo");
            Path srcRoot = bundle.freshCopy(name);
            Path dstRoot = bundle.freshCopy(name);
            try {
                Path src = srcRoot.resolve(name);
                Path dst = dstRoot.resolve(name);
                putState(src, (Map<?, ?>) c.get("src"));
                putState(dst, (Map<?, ?>) c.get("dst"));
                if (c.get("alias") != null) {
                    Files.writeString(dst.resolve(".hg/hgrc"), "[paths]\n" + c.get("alias") + " = " + src + "\n");
                }
                String bad = null;
                HgEnvironment env = HgEnvironment.builder()
                        .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
                try (Hg hg = Hg.open(dst, OpenOptions.defaults().environment(env)).includingSecret()) {
                    PullCommand p = hg.pull().setSource(src.toString());
                    String mode = (String) c.get("mode");
                    List<?> args = (List<?>) c.get("args");
                    if (mode.equals("rev")) {
                        p.setRevisions(args.stream().map(S10PullVectorTest::text).toList());
                    } else if (mode.equals("bookmark")) {
                        p.setBookmarks(args.stream().map(S10PullVectorTest::text).toList());
                    }
                    p.call();
                } catch (Exception e) {
                    bad = c.get("id") + " threw " + e;
                }
                if (bad == null) {
                    bad = S10WriteVectorTest.compareState(dst, name, (Map<?, ?>) c.get("after"));
                    if (bad != null) {
                        bad = c.get("id") + " " + c.get("mode") + " " + bad;
                    }
                }
                if (bad != null) {
                    failures.add(bad);
                }
            } finally {
                SafeFiles.deleteTree(srcRoot);
                SafeFiles.deleteTree(dstRoot);
            }
        }
        assertThat(failures).as("failed %d of %d, first: %s", failures.size(), scenes.size(),
                failures.stream().limit(6).toList()).isEmpty();
    }
}
