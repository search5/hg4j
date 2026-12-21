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
package io.github.search5.hg4j.internal.wire;

import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** Unpacks one recorded repository (S05 repos.tar.xz) as a fresh copy for implementation tests and builds the handler objects (test-only). */
final class WireFixture implements AutoCloseable {
    final Path work;
    final Path repo;
    final WireOptions options = new WireOptions();
    /** Limits set by the application (set before the server is created; null means the defaults). */
    io.github.search5.hg4j.HgLimits limits;
    final List<String> warnings = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Skipped pull bundle lines, as {@code lineNumber:reason}. */
    final List<String> skippedLines = new java.util.concurrent.CopyOnWriteArrayList<>();
    private OpenRepo open;
    private WireServer server;

    private WireFixture(Path work, Path repo) {
        this.work = work;
        this.repo = repo;
        options.warn = warnings::add;
        options.skippedLine = (line, reason) -> skippedLines.add(line + ":" + reason);
    }

    static WireFixture of(String repoName, String extraHgrc) throws Exception {
        RepoBundle repos = Vectors.bundle("S05", "repos.tar.xz");
        Path work = SafeFiles.newTempDir("s05r-");
        Path copy = repos.freshCopy(repoName);
        Path repo = work.resolve("r");
        Files.move(copy.resolve(repoName), repo);
        Files.writeString(repo.resolve(".hg/hgrc"), "\n[web]\nallow-push = *\npush_ssl = false\n[storage]\n"
                + "revlog.persistent-nodemap.slow-path = allow\n" + extraHgrc + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        return new WireFixture(work, repo);
    }

    /** Builds the handler objects over an already created repository (test-only; {@code close} deletes {@code work}). */
    static WireFixture over(Path work, Path repo, String extraHgrc) throws Exception {
        Files.writeString(repo.resolve(".hg/hgrc"), "\n[web]\nallow-push = *\npush_ssl = false\n[storage]\n"
                + "revlog.persistent-nodemap.slow-path = allow\n" + extraHgrc + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        return new WireFixture(work, repo);
    }

    /** Makes the repository be reopened (after a test changed it from outside; the directory is not deleted). */
    void reopen() throws IOException {
        if (open != null) {
            open.close();
        }
        open = null;
        server = null;
    }

    WireServer server() throws IOException {
        if (server == null) {
            open = limits == null ? WireReplay.open(repo) : WireReplay.open(repo, limits);
            server = new WireServer(open, options);
        }
        return server;
    }

    OpenRepo open() throws IOException {
        server();
        return open;
    }

    /** Calls a command and reads the body as well. Arguments are {@code name, value, name, value...}. */
    WireReplay.Got call(WireRequest.Transport transport, String cmd, String... nameValue) throws IOException {
        return call(transport, cmd, List.of(), null, nameValue);
    }

    WireReplay.Got call(WireRequest.Transport transport, String cmd, List<String> peerCaps, byte[] body, String... nameValue)
            throws IOException {
        WireRequest r = WireRequest.of(cmd, transport).peerCaps(peerCaps);
        for (int i = 0; i < nameValue.length; i += 2) {
            r.arg(nameValue[i], nameValue[i + 1].getBytes(StandardCharsets.ISO_8859_1));
        }
        if (body != null) {
            r.body(new ByteArrayInputStream(body));
        }
        try (WireResponse resp = server().execute(r)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            resp.writeTo(b);
            return new WireReplay.Got(resp.kind().name().toLowerCase(java.util.Locale.ROOT), b.toByteArray());
        }
    }

    WireReplay.Got http(String cmd, String... nameValue) throws IOException {
        return call(WireRequest.Transport.HTTP, cmd, nameValue);
    }

    String text(WireReplay.Got g) {
        return new String(g.data(), StandardCharsets.ISO_8859_1);
    }

    @Override
    public void close() throws IOException {
        SafeFiles.deleteTree(work);
    }
}
