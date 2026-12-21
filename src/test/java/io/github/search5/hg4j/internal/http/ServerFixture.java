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
package io.github.search5.hg4j.internal.http;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import vectors.SafeFiles;

/** Test-only fixture that unpacks one reference repository (S05 {@code repos.tar.xz}) as a fresh copy and opens it with {@code Hg}. */
public final class ServerFixture implements AutoCloseable {
    public static final String BASE_RC = "[web]\nallow-push = *\npush_ssl = false\n[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";

    public final Path work;
    public final Path repo;
    public final Hg hg;

    private ServerFixture(Path work, Path repo, Hg hg) {
        this.work = work;
        this.repo = repo;
        this.hg = hg;
    }

    public static ServerFixture of(String repoName, String hgrc) throws Exception {
        return of(repoName, hgrc, null);
    }

    public static ServerFixture of(String repoName, String hgrc, HgEnvironment env) throws Exception {
        Path repo = S06Scenes.unpack(Map.of("repo", repoName, "hgrc", hgrc), S06Scenes.repos());
        OpenOptions o = OpenOptions.defaults();
        if (env != null) {
            o = o.environment(env);
        }
        return new ServerFixture(repo.getParent(), repo, Hg.open(repo, o));
    }

    public static ServerFixture linear() throws Exception {
        return of("W1-linear", BASE_RC);
    }

    @Override
    public void close() throws IOException {
        hg.close();
        SafeFiles.deleteTree(work);
    }
}
