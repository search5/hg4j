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
package io.github.search5.hg4j.internal.merge;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import vectors.RepoBundle;
import vectors.Vectors;

/** Helper for reading the S13 golden scenes (golden/answers, extra) and opening their repositories. */
final class S13Golden {
    private S13Golden() {}

    record Scene(String id, String family, Map<?, ?> raw, List<Map<?, ?>> ops, RepoBundle bundle, String bundleName) {}

    static byte[] b64(Object o) {
        return Base64.getDecoder().decode((String) o);
    }

    static String lat(byte[] b) {
        return new String(b, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    static List<Scene> scenes() throws Exception {
        List<Scene> out = new ArrayList<>();
        RepoBundle g = Vectors.bundle("S13", "golden/repos.tar.xz");
        for (Object o : (List<?>) Vectors.json("S13", "golden/answers.json.xz")) {
            out.add(scene((Map<?, ?>) o, g));
        }
        RepoBundle x = Vectors.bundle("S13", "golden/extra-repos.tar.xz");
        for (Object o : (List<?>) Vectors.json("S13", "golden/extra.json.xz")) {
            out.add(scene((Map<?, ?>) o, x));
        }
        return out;
    }

    private static Scene scene(Map<?, ?> m, RepoBundle b) {
        List<Map<?, ?>> ops = new ArrayList<>();
        for (Object o : (List<?>) m.get("ops")) {
            ops.add((Map<?, ?>) o);
        }
        return new Scene((String) m.get("id"), (String) m.get("family"), m, ops, b, (String) m.get("id"));
    }

    static OpenRepo open(Scene s) throws Exception {
        Path root = s.bundle().freshCopy(s.bundleName());
        return OpenRepo.open(root.resolve(s.bundleName()), HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    static int rev(RepoState st, String hex) {
        return st.revlog().find(HexFormat.of().parseHex(hex));
    }
}
