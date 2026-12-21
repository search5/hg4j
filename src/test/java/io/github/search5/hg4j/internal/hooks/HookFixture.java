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
package io.github.search5.hg4j.internal.hooks;

import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.hooks.HookContext;
import io.github.search5.hg4j.hooks.HookPoint;
import io.github.search5.hg4j.internal.config.ConfigLoader;
import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import vectors.SafeFiles;

/** 훅 시험 도구: 임시 저장소 폴더, hgrc 글에서 설정 만들기, 훅을 돌려 출력을 모으기. */
final class HookFixture implements AutoCloseable {
    final Path dir;
    final Path repo;
    final Map<String, String> baseEnv = new HashMap<>(Map.of("PATH", "/usr/bin:/bin"));
    HgHooks environmentHooks = HgHooks.builder().build();
    Path hgExecutable;

    HookFixture() throws IOException {
        dir = SafeFiles.newTempDir("hook");
        repo = dir.resolve("repo");
        Files.createDirectories(repo.resolve(".hg"));
    }

    ConfigSet config(String... hgrcTexts) throws java.io.IOException, IOException {
        StringBuilder path = new StringBuilder();
        for (int i = 0; i < hgrcTexts.length; i++) {
            Path f = dir.resolve("rc" + i + ".rc");
            Files.writeString(f, hgrcTexts[i]);
            path.append(i == 0 ? "" : ":").append(f);
        }
        return ConfigLoader.load(Map.of("HGRCPATH", path.toString()), null).config();
    }

    HookRunner runner(ConfigSet cfg, HgHooks request) {
        return new HookRunner(cfg, new HookRuntime(repo, baseEnv, hgExecutable, environmentHooks), request);
    }

    HookRunner runner(String hgrc) throws java.io.IOException, IOException {
        return runner(config(hgrc), null);
    }

    /** 훅을 돌린 결과와 모인 출력. */
    record Ran(HookResult result, String output) {}

    Ran run(HookRunner r, String type, Map<String, String> env) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HookResult res = r.run(type, env, null, out);
        return new Ran(res, out.toString(StandardCharsets.UTF_8));
    }

    Ran run(String hgrc, String type) throws java.io.IOException, IOException {
        return run(runner(hgrc), type, Map.of());
    }

    @Override
    public void close() throws IOException {
        SafeFiles.deleteTree(dir);
    }

    /** 시험용 Java 훅 문맥. 저장소는 주지 않는다. */
    static HookContext context(HookPoint point, Map<String, String> env) {
        Map<String, String> copy = new LinkedHashMap<>(env);
        return new HookContext() {
            @Override
            public HookPoint point() {
                return point;
            }

            @Override
            public io.github.search5.hg4j.api.Hg repository() {
                throw new UnsupportedOperationException("시험용 문맥에는 저장소가 없다");
            }

            @Override
            public Map<String, String> env() {
                return Map.copyOf(copy);
            }
        };
    }
}
