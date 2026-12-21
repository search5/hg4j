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
package io.github.search5.hg4j.internal.push;

import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** Unpacks one reference scene into a temporary directory so that implementation tests can reuse and rewrite its request body (test only). */
final class SceneFixture implements AutoCloseable {
    final Path work;
    final Path repo;
    final Map<String, Object> scene;
    final PushPolicy policy = new PushPolicy();
    /** Limits chosen by the caller; {@code null} means the defaults. */
    io.github.search5.hg4j.HgLimits limits;
    private OpenRepo open;

    private SceneFixture(Path work, Path repo, Map<String, Object> scene) {
        this.work = work;
        this.repo = repo;
        this.scene = scene;
    }

    static SceneFixture of(String name, String extraHgrc) throws Exception {
        Map<String, Object> root = Json.map(Vectors.json("S07", "expected.json.xz"));
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            if (Json.str(sc.get("name")).equals(name)) {
                RepoBundle repos = Vectors.bundle("S07", "repos.tar.xz");
                Path work = SafeFiles.newTempDir("s07r-");
                Path copy = repos.freshCopy(Json.str(sc.get("repo")));
                Path repo = work.resolve("r");
                Files.move(copy.resolve(Json.str(sc.get("repo"))), repo);
                Files.writeString(repo.resolve(".hg/hgrc"), "\n" + Json.str(sc.get("hgrc")) + "\n" + extraHgrc,
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                if (sc.get("files") != null) {
                    for (Map.Entry<String, Object> e : Json.map(sc.get("files")).entrySet()) {
                        Path p = repo.resolve(e.getKey());
                        Files.createDirectories(p.getParent());
                        if (e.getValue() == null) {
                            Files.createSymbolicLink(p, Path.of("otherhost/1:1"));
                        } else {
                            Files.writeString(p, Json.str(e.getValue()), StandardCharsets.UTF_8);
                        }
                    }
                }
                return new SceneFixture(work, repo, sc);
            }
        }
        throw new IllegalArgumentException("no scene " + name);
    }

    PushReceiver receiver() throws IOException {
        open = limits == null ? S07Replay.open(repo) : S07Replay.open(repo, limits);
        return new PushReceiver(open, policy);
    }

    OpenRepo open() {
        return open;
    }

    Map<String, Object> step(int i) {
        return Json.map(Json.list(scene.get("steps")).get(i));
    }

    byte[] body(int i) {
        return Base64.getDecoder().decode(Json.str(step(i).get("body")));
    }

    /** The {@code heads} argument of reference step {@code i}, or {@code null} when the step has none. */
    String heads(int i) {
        for (Object a : Json.list(step(i).get("args"))) {
            List<Object> kv = Json.list(a);
            if (Json.str(kv.get(0)).equals("heads")) {
                return new String(S07Replay.HEX.parseHex(Json.str(kv.get(1))), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    UnbundleRequest request(int i) {
        UnbundleRequest rq = new UnbundleRequest(new ByteArrayInputStream(body(i)));
        String h = heads(i);
        if (h != null) {
            rq.headsArg(h);
        }
        return rq;
    }

    @Override
    public void close() throws IOException {
        SafeFiles.deleteTree(work);
    }
}
