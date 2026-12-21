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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.TagInfo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S11 T-1, T-8, T-10: a tag line with an empty name, the location of localtags in a share, and a local tag name that is not UTF-8. */
class TagEdgeCasesHgTest {

    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out();
    }

    private static List<String> ours(Path dir) throws Exception {
        try (Hg h = Hg.open(dir)) {
            return h.tags().call().stream().map((TagInfo t) -> t.name() + "|" + t.node().toHex()).toList();
        }
    }

    private static List<String> theirs(Path dir) throws Exception {
        return hg(dir, "tags", "-T", "{tag}|{node}\\n").lines().toList();
    }

    private static Path repo(Path work) throws Exception {
        Path d = Files.createDirectories(work.resolve("r"));
        hg(d, "init", ".");
        Files.writeString(d.resolve("a"), "a\n");
        hg(d, "commit", "-A", "-m", "a", "-u", "t", "-d", "0 0");
        return d;
    }

    @Test
    void 이름이_빈_태그_줄은_hg_처럼_목록에_나온다(@TempDir Path work) throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path d = repo(work);
        String n = hg(d, "log", "-r", "0", "-T", "{node}");
        Files.writeString(d.resolve(".hgtags"), n + " \n" + n + " named\n");
        hg(d, "commit", "-A", "-m", "tags", "-u", "t", "-d", "0 0");
        assertThat(ours(d)).isEqualTo(theirs(d));
        Files.writeString(d.resolve(".hg/localtags"), n + "   \n");
        assertThat(ours(d)).isEqualTo(theirs(d));
    }

    @Test
    void share_의_지역_태그는_share_자신의_것이다(@TempDir Path work) throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path d = repo(work);
        Path share = work.resolve("s");
        hg(work, "--config", "extensions.share=", "share", d.toString(), share.toString());
        hg(d, "tag", "--local", "-r", "0", "insource");
        hg(share, "tag", "--local", "-r", "0", "inshare");
        assertThat(ours(share)).isEqualTo(theirs(share)).anyMatch(s -> s.startsWith("inshare|")).noneMatch(s -> s.startsWith("insource|"));
        assertThat(ours(d)).isEqualTo(theirs(d)).anyMatch(s -> s.startsWith("insource|")).noneMatch(s -> s.startsWith("inshare|"));
    }

    @Test
    void UTF8_아닌_지역_태그_이름이_있어도_다른_태그를_읽는다(@TempDir Path work) throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path d = repo(work);
        String n = hg(d, "log", "-r", "0", "-T", "{node}");
        Files.write(d.resolve(".hg/localtags"), (n + " gé\n" + n + " plain\n").getBytes(StandardCharsets.ISO_8859_1));
        assertThat(ours(d)).anyMatch(s -> s.startsWith("plain|")).anyMatch(s -> s.startsWith("g"));
    }
}
