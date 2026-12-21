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

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import vectors.RepoBundle;

/** {@link S06Scenes}(패키지 비공개)를 다른 시험 패키지에 여는 다리. */
public final class S06ScenesBridge {
    private S06ScenesBridge() {}

    public static Map<String, Object> expected() throws IOException {
        return S06Scenes.expected();
    }

    public static RepoBundle repos() throws IOException {
        return S06Scenes.repos();
    }

    public static Path unpack(Map<String, Object> sc, RepoBundle repos) throws IOException {
        return S06Scenes.unpack(sc, repos);
    }

    public static String stateHash(Path repo) throws IOException {
        return S06Scenes.stateHash(repo);
    }

    public static String stateText(Path home, Path repo) throws IOException, InterruptedException {
        return S06Scenes.stateText(home, repo);
    }

    /** 실제 hg 블랙박스 실행. */
    public record Run(int code, String out, String err) {}

    public static Run hg(String binary, Path home, Path cwd, List<String> args, int timeoutSeconds) throws IOException, InterruptedException {
        S06Scenes.Run r = S06Scenes.hg(binary, home, cwd, args, timeoutSeconds);
        return new Run(r.code(), r.out(), r.err());
    }
}
