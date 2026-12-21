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
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.server.HgHttpServer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;
import vectors.SafeFiles;
import vectors.Vectors;

/** Fixture for the S09 serving tests: unpacks a fresh copy of an S09 reference repository, opens it and starts a server on the test container. */
final class S09Fx implements AutoCloseable {
    final Path work;
    final Path repo;
    final Hg hg;
    final MiniContainer container;

    private S09Fx(Path work, Path repo, Hg hg, MiniContainer container) {
        this.work = work;
        this.repo = repo;
        this.hg = hg;
        this.container = container;
    }

    int port() {
        return container.port();
    }

    static S09Fx start(String repoName, String hgrc) throws Exception {
        return start(repoName, hgrc, null, hg -> S06HttpVectorTest.buildServer(hg, Map.of("enforce", 1L, "anon", 1L)));
    }

    static S09Fx start(String repoName, String hgrc, HgLimits limits) throws Exception {
        return start(repoName, hgrc, limits, hg -> S06HttpVectorTest.buildServer(hg, Map.of("enforce", 1L, "anon", 1L)));
    }

    static S09Fx start(String repoName, String hgrc, HgLimits limits, Function<Hg, HgHttpServer> server) throws Exception {
        Path work = SafeFiles.newTempDir("s09fx-");
        try {
            Path copy = Vectors.bundle("S09", "repos.tar.xz").freshCopy(repoName);
            Path repo = work.resolve("r");
            Files.move(copy.resolve(repoName), repo);
            Files.writeString(repo.resolve(".hg/hgrc"), hgrc.replace("{usercache}", work.resolve("usercache").toString()), StandardCharsets.UTF_8);
            OpenOptions o = OpenOptions.defaults();
            if (limits != null) {
                o = o.environment(HgEnvironment.builder().limits(limits).build());
            }
            Hg hg = Hg.open(repo, o);
            HgHttpServer s = server.apply(hg);
            return new S09Fx(work, repo, hg, new MiniContainer(s::service));
        } catch (Exception | Error e) {
            SafeFiles.deleteTree(work);
            throw e;
        }
    }

    @Override
    public void close() throws IOException {
        try {
            container.close();
        } finally {
            try {
                hg.close();
            } finally {
                makeWritable(work);
                SafeFiles.deleteTree(work);
            }
        }
    }

    /** Restores the write permission a test revoked, so cleanup can delete the repository. */
    static void makeWritable(Path top) throws IOException {
        try (java.util.stream.Stream<Path> w = Files.walk(top)) {
            for (Path p : (Iterable<Path>) w::iterator) {
                if (!Files.isSymbolicLink(p)) {
                    p.toFile().setWritable(true);
                    p.toFile().setExecutable(true);
                    p.toFile().setReadable(true);
                }
            }
        }
    }
}
