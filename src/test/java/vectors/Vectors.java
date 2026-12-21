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
package vectors;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.tukaani.xz.XZInputStream;

/**
 * Locates and reads the reference files. They live in the repository root under {@code vectors/}, one folder per unit
 * ({@code S01} and so on); the location can be changed with the system property {@code hg4j.vectors.dir}.
 */
public final class Vectors {
    private Vectors() {}

    /** Returns the absolute directory that holds the reference units. */
    public static Path dir() {
        String p = System.getProperty("hg4j.vectors.dir");
        return (p != null ? Path.of(p) : Path.of("vectors")).toAbsolutePath().normalize();
    }

    /** Returns a reference file, for example {@code file("S01", "expected.jsonl.xz")}; throws {@link IllegalStateException} if it does not exist. */
    public static Path file(String unit, String name) {
        Path f = dir().resolve(unit).resolve(name);
        if (!Files.isRegularFile(f)) {
            throw new IllegalStateException("정답 파일이 없음: " + f);
        }
        return f;
    }

    /** Reads a file as UTF-8 text, decompressing it first if its name ends with {@code .xz}. */
    public static String readText(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            InputStream src = file.getFileName().toString().endsWith(".xz") ? new XZInputStream(in) : in;
            return new String(src.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Reads and parses one JSON file, for example {@code expected.json.xz}. */
    public static Object json(String unit, String name) throws IOException {
        return Json.parse(readText(file(unit, name)));
    }

    /** Reads a JSON Lines file, for example {@code expected.jsonl.xz}, as one object per line. */
    public static List<Map<String, Object>> jsonl(String unit, String name) throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : Json.parseLines(readText(file(unit, name)))) {
            out.add(Json.map(o));
        }
        return out;
    }

    /** Returns the extracted master of a repository bundle file such as {@code repos.tar.xz}; each bundle is extracted once per JVM. */
    public static RepoBundle bundle(String unit, String name) throws IOException {
        return RepoBundle.of(file(unit, name));
    }
}
