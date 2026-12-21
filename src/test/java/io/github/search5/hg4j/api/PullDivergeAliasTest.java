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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Verifies through the public API that the suffix of a diverged bookmark in a local pull follows the {@code [paths]} alias rules observed in real hg. */
class PullDivergeAliasTest {
    private static String bookmarksAfterPull(String aliasValue, String source) throws Exception {
        Path work = SafeFiles.newTempDir("pull-alias");
        try {
            TestHg.run(work, "init", "a");
            Path a = work.resolve("a");
            Files.writeString(a.resolve("f"), "1\n");
            TestHg.run(a, "add", "f");
            TestHg.run(a, "commit", "-m", "base", "-u", "t", "-d", "0 0");
            TestHg.run(work, "clone", "-q", "a", "b");
            Path b = work.resolve("b");
            Files.writeString(a.resolve("g"), "a\n");
            TestHg.run(a, "add", "g");
            TestHg.run(a, "commit", "-m", "ca", "-u", "t", "-d", "1 0");
            TestHg.run(a, "bookmark", "x");
            Files.writeString(b.resolve("h"), "b\n");
            TestHg.run(b, "add", "h");
            TestHg.run(b, "commit", "-m", "cb", "-u", "t", "-d", "2 0");
            TestHg.run(b, "bookmark", "x");
            String lines = aliasValue.contains(" = ") ? aliasValue : "al = " + aliasValue;
            Files.writeString(b.resolve(".hg/hgrc"), "[paths]\n" + lines.replace("@A@", a.toString()) + "\n");
            try (Hg hg = Hg.open(b, OpenOptions.defaults().environment(
                    HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build()))) {
                hg.pull().setSource(source.replace("@A@", a.toString())).call();
            }
            return TestHg.run(b, "bookmarks").out();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aliasWithExactPathOrRelativeSpellingNamesTheSuffix() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        assertThat(bookmarksAfterPull("@A@", "@A@")).contains("x@al");
        assertThat(bookmarksAfterPull("../a/", "@A@/")).contains("x@al");
        assertThat(bookmarksAfterPull("file://@A@", "@A@")).contains("x@al");
    }

    @Test
    void aliasWithTrailingSlashOrDotsInAnAbsolutePathDoesNotMatchLikeHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        assertThat(bookmarksAfterPull("@A@/", "@A@")).contains("x@1").doesNotContain("x@al");
        assertThat(bookmarksAfterPull("@A@/.", "@A@")).contains("x@1").doesNotContain("x@al");
    }

    /** S10 B-50: with several aliases, the first by byte order of the name wins ({@code default} is not given precedence); {@code path://othername} is that alias's address. */
    @Test
    void amongSeveralAliasesTheFirstNameInByteOrderWins() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        assertThat(bookmarksAfterPull("default = @A@\naa = @A@", "@A@")).contains("x@aa");
        assertThat(bookmarksAfterPull("default = @A@\nZ = @A@", "@A@")).contains("x@Z");
        assertThat(bookmarksAfterPull("zz = @A@\ndefault = @A@", "@A@")).contains("x@default");
        assertThat(bookmarksAfterPull("zz = @A@\naa = path://zz", "@A@")).contains("x@aa");
        assertThat(bookmarksAfterPull("default-push = @A@", "@A@")).contains("x@default-push");
        assertThat(bookmarksAfterPull("aa:pushurl = @A@\nbb = @A@", "@A@")).contains("x@bb");
    }
}
