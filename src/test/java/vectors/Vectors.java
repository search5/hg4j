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
 * 정답 파일의 위치와 읽기. 정답은 저장소 루트의 {@code vectors/S01 ... S18} 에 있다
 * (시스템 속성 {@code hg4j.vectors.dir} 로 바꿀 수 있다).
 */
public final class Vectors {
    private Vectors() {}

    public static Path dir() {
        String p = System.getProperty("hg4j.vectors.dir");
        return (p != null ? Path.of(p) : Path.of("vectors")).toAbsolutePath().normalize();
    }

    /** 예: {@code file("S01", "expected.jsonl.xz")}. 없으면 오류. */
    public static Path file(String unit, String name) {
        Path f = dir().resolve(unit).resolve(name);
        if (!Files.isRegularFile(f)) {
            throw new IllegalStateException("정답 파일이 없음: " + f);
        }
        return f;
    }

    /** {@code .xz} 이면 풀어서, 아니면 그대로 UTF-8 글로 읽는다. */
    public static String readText(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            InputStream src = file.getFileName().toString().endsWith(".xz") ? new XZInputStream(in) : in;
            return new String(src.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** JSON 파일 하나(예: expected.json.xz)를 읽는다. */
    public static Object json(String unit, String name) throws IOException {
        return Json.parse(readText(file(unit, name)));
    }

    /** 한 줄에 JSON 하나인 파일(예: expected.jsonl.xz)을 줄마다 객체로 읽는다. */
    public static List<Map<String, Object>> jsonl(String unit, String name) throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : Json.parseLines(readText(file(unit, name)))) {
            out.add(Json.map(o));
        }
        return out;
    }

    /** 저장소 묶음 파일(예: repos.tar.xz)을 풀어 둔 원본(JVM 마다 한 번). */
    public static RepoBundle bundle(String unit, String name) throws IOException {
        return RepoBundle.of(file(unit, name));
    }
}
