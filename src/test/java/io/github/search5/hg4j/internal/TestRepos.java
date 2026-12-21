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
package io.github.search5.hg4j.internal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import vectors.RepoBundle;
import vectors.Vectors;

/** Copies a reference repository bundle into a fresh temp directory per test, filling in the {@code @ROOT@} placeholder in each repo's {@code .hg/sharedpath}. */
public final class TestRepos {
    private TestRepos() {}

    /** Copy of the whole S01 {@code repos.tar.xz} bundle (a temp directory containing one directory per repository). */
    public static Path s01Repos() throws IOException {
        return copy("repos.tar.xz");
    }

    /** Copy of the whole S01 {@code repos2.tar.xz} bundle. */
    public static Path s01Repos2() throws IOException {
        return copy("repos2.tar.xz");
    }

    /** Copy of the whole S01 {@code delta-info.tar.xz} bundle. */
    public static Path s01DeltaInfo() throws IOException {
        return copy("delta-info.tar.xz");
    }

    private static Path copy(String name) throws IOException {
        RepoBundle b = Vectors.bundle("S01", name);
        Path dest = b.freshCopy(b.names().toArray(String[]::new));
        try (Stream<Path> s = Files.list(dest)) {
            for (Path repo : (Iterable<Path>) s::iterator) {
                Path sp = repo.resolve(".hg/sharedpath");
                if (Files.isRegularFile(sp)) {
                    String t = Files.readString(sp, StandardCharsets.ISO_8859_1);
                    Files.writeString(sp, t.replace("@ROOT@", dest.toString()), StandardCharsets.ISO_8859_1);
                }
            }
        }
        return dest;
    }
}
