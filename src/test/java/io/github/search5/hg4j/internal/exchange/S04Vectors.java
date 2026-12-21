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
package io.github.search5.hg4j.internal.exchange;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import vectors.Json;
import vectors.RepoBundle;
import vectors.Vectors;

/** Test helper that loads the S04 reference data (expected.json.xz, files.tar.xz, repos.tar.xz) once and caches it. */
final class S04Vectors {
    private static Map<String, Object> root;
    private static RepoBundle files;
    private static RepoBundle repos;

    private S04Vectors() {}

    static synchronized Map<String, Object> root() throws IOException {
        if (root == null) {
            root = Json.map(Vectors.json("S04", "expected.json.xz"));
        }
        return root;
    }

    static Map<String, Object> map(String name) throws IOException {
        return Json.map(root().get(name));
    }

    static List<Object> list(String name) throws IOException {
        return Json.list(root().get(name));
    }

    static synchronized Path filesDir() throws IOException {
        if (files == null) {
            files = Vectors.bundle("S04", "files.tar.xz");
        }
        return files.master();
    }

    static synchronized Path repo(String name) throws IOException {
        if (repos == null) {
            repos = Vectors.bundle("S04", "repos.tar.xz");
        }
        return repos.master().resolve(name);
    }

    static InputStream open(String name) throws IOException {
        return Files.newInputStream(filesDir().resolve(name));
    }

    /** Deferred features (packed1, changegroup 04, treemanifest, writing bundles that contain markers) are excluded from the pass criteria (spec section 15). */
    static boolean held(String ident) {
        for (String w : new String[] {"tree", "packed1", "cg04", "cg.version=04", "obsolescence=true"}) {
            if (ident.contains(w)) {
                return true;
            }
        }
        return false;
    }
}
