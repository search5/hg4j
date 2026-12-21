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
package io.github.search5.hg4j.dockerenv;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

/** 환경 시험의 작은 저장소(실제 hg 로 만든다). */
final class EnvRepos {
    private EnvRepos() {}

    static String hg(Path work, String... args) throws Exception {
        return DockerEnv.ok(DockerEnv.hg(work, args)).out();
    }

    /** {@code name} 파일에 {@code bytes} 바이트의 압축 안 되는 내용을 커밋한다. */
    static void commit(Path work, Path repo, String name, int bytes, long seed) throws Exception {
        byte[] b = new byte[bytes];
        new Random(seed).nextBytes(b);
        Files.write(repo.resolve(name), b);
        hg(work, "-R", repo.toString(), "commit", "-A", "-m", name);
    }

    static Path linear(Path work, String name) throws Exception {
        Path r = work.resolve(name);
        hg(work, "init", r.toString());
        commit(work, r, "a", 100, 1);
        commit(work, r, "b", 100, 2);
        return r;
    }
}
