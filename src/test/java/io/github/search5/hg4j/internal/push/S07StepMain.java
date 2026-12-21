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

import io.github.search5.hg4j.internal.push.S07Replay.Got;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import vectors.Json;
import vectors.Vectors;

/**
 * Entry point of the separate JVM that the two-process test (S07TwoProcessTest) launches: it runs one step of an S07
 * reference scene against an already prepared repository and writes the outcome to a file.
 * Arguments: repository path, scene name, step number, result file. The first line of the result file is the response kind
 * and the rest is the response body.
 */
public final class S07StepMain {
    private S07StepMain() {}

    public static void main(String[] args) throws Exception {
        Path repo = Path.of(args[0]);
        Map<String, Object> root = Json.map(Vectors.json("S07", "expected.json.xz"));
        Map<String, Object> step = null;
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            if (Json.str(sc.get("name")).equals(args[1])) {
                List<Object> steps = Json.list(sc.get("steps"));
                step = Json.map(steps.get(Integer.parseInt(args[2])));
            }
        }
        if (step == null) {
            throw new IllegalArgumentException("장면 없음: " + args[1]);
        }
        PushReceiver receiver = new PushReceiver(S07Replay.open(repo), new PushPolicy());
        Got got = S07Replay.call(receiver, step);
        byte[] kind = (got.kind() + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] all = new byte[kind.length + got.data().length];
        System.arraycopy(kind, 0, all, 0, kind.length);
        System.arraycopy(got.data(), 0, all, kind.length, got.data().length);
        Files.write(Path.of(args[3]), all);
    }
}
