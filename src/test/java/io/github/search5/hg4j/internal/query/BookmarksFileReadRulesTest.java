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

import io.github.search5.hg4j.HgEnvironment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S10 B-38(읽기 규칙, 실제 hg 관찰): 줄 앞뒤 공백({@code \r} 포함)을 떼고, 빈 줄은 건너뛰고, 첫 칸 하나로 node 와 이름을 나눈다. 이름의
 * 앞 공백은 그대로 남고(뒤 공백은 줄 앞뒤 공백을 뗄 때 함께 떨어진다) 같은 이름이 둘이면 뒤의 것. node 가 40자 16진이 아니거나 이름이 없으면 건너뛴다. 보이는 changelog 에 없는 node 는 조용히
 * 버리고 null node 는 남긴다. 이름 검사는 하지 않는다({@code :}, {@code tip}, {@code 5} 도 읽는다).
 */
class BookmarksFileReadRulesTest {
    private static final HexFormat HEX = HexFormat.of();

    private List<String> read(String content) throws Exception {
        Path root = Vectors.bundle("S10", "repos.tar.xz").freshCopy("line");
        try {
            Path repo = root.resolve("line");
            RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
            Path file = repo.resolve(".hg/bookmarks");
            Files.writeString(file, content.replace("N0", HEX.formatHex(st.revlog().node(0))).replace("N1", HEX.formatHex(st.revlog().node(1))),
                    StandardCharsets.UTF_8);
            List<String> out = new ArrayList<>();
            for (Bookmarks.Entry e : Bookmarks.read(file, st.revlog())) {
                out.add(new String(e.name(), StandardCharsets.UTF_8) + "=" + (HEX.formatHex(e.node()).equals("0".repeat(40)) ? "null"
                        : HEX.formatHex(e.node()).equals(HEX.formatHex(st.revlog().node(0))) ? "N0" : "N1"));
            }
            return out;
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void whitespaceAroundTheLineAndTheNameIsStrippedAndBlankLinesSkipped() throws Exception {
        assertThat(read("  N0 a  \r\n\n   \nN1   b c \t\n")).containsExactly("  b c=N1", "a=N0");
    }

    @Test
    void theLastLineOfTheSameNameWins() throws Exception {
        assertThat(read("N0 x\nN1 x\n")).containsExactly("x=N1");
        assertThat(read("N1 x\nN0 x\n")).containsExactly("x=N0");
    }

    @Test
    void malformedLinesAreSkipped() throws Exception {
        assertThat(read("N0\nzz a\n" + "1".repeat(39) + " a\n" + "N0 ok\nN0 \n")).containsExactly("ok=N0");
    }

    @Test
    void unknownNodesAreDroppedSilentlyAndTheNullNodeIsKept() throws Exception {
        assertThat(read("1111111111111111111111111111111111111111 gone\n" + "0".repeat(40) + " nul\nN0 a\n")).containsExactly("a=N0", "nul=null");
    }

    @Test
    void noNameCheckIsMadeWhenReading() throws Exception {
        assertThat(read("N0 a:b\nN0 tip\nN0 5\nN0 null\nN0 .\n")).containsExactly(".=N0", "5=N0", "a:b=N0", "null=N0", "tip=N0");
    }
}
