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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.archive.ArchiveNames;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.ArchiveReader;
import vectors.SafeFiles;

/**
 * The 44 archive rows of the S11 vectors whose members are compared: member name, type, mode, size, SHA-1, timestamp, link target,
 * metadata text and the stored flag of zip entries. Of the 233 archive rows in total, the 188 meta_only rows (which hold only the
 * metadata text) belong to {@code S11ArchiveMetaVectorTest}, and the single large-file row belongs to the heavy test.
 */
class S11ArchiveVectorTest {
    private static final Map<String, String> SUFFIX = Map.of("files", "", "tar", ".tar", "tgz", ".tar.gz", "tbz2", ".tar.bz2",
            "txz", ".tar.xz", "zip", ".zip", "uzip", ".zip", "rar", ".rar");

    @Test
    void allArchiveRows() throws Exception {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map<String, Object> row : S11QueryVectorTest.rows()) {
            if (!"archive".equals(row.get("k")) || "big".equals(row.get("repo")) || row.get("meta_only") != null) {
                continue;
            }
            total++;
            boolean secret = row.get("s") != null;
            String type = (String) row.get("type");
            Path work = SafeFiles.newTempDir("s11arch");
            try {
                Query q = Query.of(S11QueryVectorTest.state((String) row.get("repo")), (secret ? io.github.search5.hg4j.HgScope.INCLUDING_SECRET : io.github.search5.hg4j.HgScope.VISIBLE));
                Object want = row.get("x");
                String result;
                try {
                    int rev = q.resolve((String) row.get("node")).rev();
                    String destRequested = (String) row.get("dest");
                    String destName = destRequested != null
                            ? ArchiveNames.expand(destRequested, q.state().revlog().node(rev), rev)
                            : "a" + SUFFIX.get(type);
                    String prefix = (String) row.get("prefix");
                    if (prefix != null) {
                        prefix = ArchiveNames.expand(prefix, q.state().revlog().node(rev), rev);
                    } else if (!type.equals("files")) {
                        prefix = type.equals("uzip") ? destName : destName.substring(0, destName.length() - SUFFIX.get(type).length());
                    }
                    List<String> inc = new ArrayList<>();
                    for (Object o : (List<?>) row.getOrDefault("include", List.of())) {
                        inc.add((String) o);
                    }
                    List<String> exc = new ArrayList<>();
                    for (Object o : (List<?>) row.getOrDefault("exclude", List.of())) {
                        exc.add((String) o);
                    }
                    Archiver.Request req = new Archiver.Request(type, prefix, inc, exc, row.get("nometa") == null);
                    Path dest = work.resolve(destName);
                    if (type.equals("files")) {
                        Archiver.writeFiles(q, rev, req, dest);
                    } else {
                        try (OutputStream o = Files.newOutputStream(dest)) {
                            Archiver.write(q, rev, req, o);
                        }
                    }
                    result = ArchiveReader.read(dest, type).toString();
                } catch (Exception e) {
                    result = "error " + e.getClass().getSimpleName() + " " + e.getMessage();
                }
                String expected = want instanceof List<?> l ? l.toString() : "error";
                boolean ok = want instanceof Map ? result.startsWith("error") : normalized(result).equals(normalized(expected));
                if (!ok) {
                    failures.add(row.get("repo") + " " + type + " " + row.get("node") + " prefix=" + row.get("prefix") + " got "
                            + result.substring(0, Math.min(350, result.length())) + " want " + expected.substring(0, Math.min(350, expected.length())));
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        assertThat(total).isGreaterThan(30);
        assertThat(failures).as("failed %d of %d, first: %s", failures.size(), total, failures.stream().limit(4).toList()).isEmpty();
    }

    /** Normalizes the number notation of the vector fields (for example 1000 versus 1000L). */
    private static String normalized(String s) {
        return s.replace("L", "").replace(".0", "");
    }
}
