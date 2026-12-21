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
package io.github.search5.hg4j.internal.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S01 F-90a: shapes of lines in {@code .hg/shared} (a line that is literally {@code bookmarks} selects the split bookmark storage). */
class SharedFileLineShapesHgTest {
    @Test
    void onlyALineThatIsExactlyBookmarksShares() throws Exception {
        assumeTrue(TestHg.available());
        Map<String, Boolean> shapes = new LinkedHashMap<>();
        for (String s : new String[] {"bookmarks\n", "bookmarks", "bookmarks\r\n", "bookmarks\r", "\nbookmarks\n", "foo\nbookmarks\n",
                "\u00ff\nbookmarks\n", "x\rbookmarks\n"}) {
            shapes.put(s, true);
        }
        for (String s : new String[] {" bookmarks\n", "bookmarks \n", "bookmarks\t\n", "Bookmarks\n", "bookmarksx\n",
                "bookmarks,x\n", "foo bookmarks\n", "bookmarks\u0000\n", "\u00ef\u00bb\u00bfbookmarks\n", "x\fbookmarks\n", ""}) {
            shapes.put(s, false);
        }
        Path d = SafeFiles.newTempDir("sharedshape");
        try {
            String[] ext = {"--config", "extensions.share="};
            assertThat(TestHg.run(d, "init", "src").rc()).isZero();
            TestHg.Out o = TestHg.run(d, ext[0], ext[1], "share", "-U", "-B", "src", "sh");
            assertThat(o.rc()).as(o.out()).isZero();
            for (var e : shapes.entrySet()) {
                Files.write(d.resolve("sh/.hg/shared"), e.getKey().getBytes(StandardCharsets.ISO_8859_1));
                assertThat(RepoLayout.open(d.resolve("sh")).sharesBookmarksWithSource())
                        .as(e.getKey().replace("\r", "\\r").replace("\n", "\\n")).isEqualTo(e.getValue());
            }
        } finally {
            SafeFiles.deleteTree(d);
        }
    }
}
