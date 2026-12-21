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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * {@code lk_bookmarks}, {@code lk_phases} and {@code lk_namespaces} of the S10 recorded {@code read.json.xz} (422 cases): the wire server's
 * {@code listkeys} body equals what real hg produced on the same repository (phaseroots, bookmarks and obsstore are overwritten with the
 * recorded inputs). {@code lk_obsolete}, and the name lists of repositories that have markers ({@code obsolete} namespace), are not compared
 * because that namespace depends on the marker exchange switch (S10 7.2 to 7.4; the replay convention skips {@code listkeys-obsolete}).
 */
@Tag("slow")
class S10ListkeysVectorTest {
    private static final HexFormat HEX = HexFormat.of();

    private static String listkeys(WireServer server, String ns) throws Exception {
        WireRequest r = WireRequest.of("listkeys", WireRequest.Transport.HTTP);
        r.arg("namespace", ns.getBytes(StandardCharsets.ISO_8859_1));
        try (WireResponse resp = server.execute(r)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            resp.writeTo(b);
            byte[] body = b.toByteArray();
            return body.length == 0 ? "=" : HEX.formatHex(body);
        }
    }

    @Test
    void listkeysMatchesTheRealHgOnEveryVectorRepository() throws Exception {
        RepoBundle bundle = Vectors.bundle("S10", "repos.tar.xz");
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : (List<?>) Vectors.json("S10", "read.json.xz")) {
            Map<?, ?> row = (Map<?, ?>) o;
            Path root = bundle.freshCopy((String) row.get("repo"));
            try {
                Path repo = root.resolve((String) row.get("repo"));
                for (Map.Entry<?, ?> f : ((Map<?, ?>) row.get("files")).entrySet()) {
                    Path target = repo.resolve(".hg").resolve((String) f.getKey());
                    Files.createDirectories(target.getParent());
                    Files.write(target, HEX.parseHex((String) f.getValue()));
                }
                Map<?, ?> e = (Map<?, ?>) row.get("expect");
                boolean marked = !((List<?>) e.get("markers")).isEmpty();
                WireServer server = new WireServer(WireReplay.open(repo), new WireOptions());
                total++;
                check(failures, row, "bookmarks", listkeys(server, "bookmarks"), e.get("lk_bookmarks"));
                check(failures, row, "phases", listkeys(server, "phases"), e.get("lk_phases"));
                if (!marked) {
                    check(failures, row, "namespaces", listkeys(server, "namespaces"), e.get("lk_namespaces"));
                }
            } catch (Throwable t) {
                failures.add(row.get("id") + " " + t);
            } finally {
                SafeFiles.deleteTree(root);
            }
        }
        assertThat(total).isGreaterThan(400);
        assertThat(failures).as("실패 %d건, 처음 3건: %s", failures.size(), failures.stream().limit(3).toList()).isEmpty();
    }

    private static void check(List<String> failures, Map<?, ?> row, String what, String got, Object want) {
        if (!got.equals(want)) {
            failures.add(row.get("id") + " " + what + " got " + got + " want " + want);
        }
    }
}
