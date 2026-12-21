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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.TagInfo;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * S11, S16 E-5 (read hardening): when stored text (user, description, branch, tag or bookmark name) is not valid UTF-8, the
 * whole value is decoded with {@code ui.fallbackencoding} (default ISO-8859-1). Requires {@code hg}; skipped otherwise. The
 * expected values are what a real hg prints (with {@code HGENCODING=utf-8}) under the same configuration, except where noted
 * as an intended difference.
 */
class S11FallbackEncodingTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static byte[] enc(String s, String cs) {
        return s.getBytes(Charset.forName(cs));
    }

    private static String hg(Path dir, String fallback, String... args) throws Exception {
        String[] full = new String[args.length + (fallback == null ? 2 : 4)];
        int i = 0;
        full[i++] = "--encoding";
        full[i++] = "utf-8";
        if (fallback != null) {
            full[i++] = "--config";
            full[i++] = "ui.fallbackencoding=" + fallback;
        }
        System.arraycopy(args, 0, full, i, args.length);
        TestHg.Out o = TestHg.run(dir, full);
        assertThat(o.rc()).as(String.join(" ", full) + ": " + o.out()).isZero();
        return o.out();
    }

    private void check(String charset, String text, String configured) throws Exception {
        check(charset, text, configured, true);
    }

    /** If {@code withHg} is false the setting is one where a real hg answers differently (S16 U-S16-3 A, an intended difference); the expected value is then the whole value decoded as ISO-8859-1. */
    private void check(String charset, String text, String configured, boolean withHg) throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        RepoBuilder b = new RepoBuilder();
        try {
            byte[] raw = enc(text, charset);
            // revision 0: user, description and branch are all non-UTF-8 bytes
            byte[] user = concat(raw, " <u@x>".getBytes(StandardCharsets.US_ASCII));
            b.commitRaw(Map.of("f", "x\n".getBytes(StandardCharsets.UTF_8)), -1, -1, 1, user, concat(raw, " end".getBytes(StandardCharsets.US_ASCII)),
                    List.of(new ExtraEntry("branch".getBytes(StandardCharsets.US_ASCII), raw)));
            // revision 1: a .hgtags whose tag name is non-UTF-8 bytes
            String node0 = new String(b.hg("log", "-r", "0", "-T", "{node}").out());
            byte[] tags = concat((node0 + " ").getBytes(StandardCharsets.US_ASCII), concat(raw, "\n".getBytes(StandardCharsets.US_ASCII)));
            b.commitRaw(Map.of(".hgtags", tags), 0, -1, 2, "t <t@x>".getBytes(StandardCharsets.US_ASCII), "tag".getBytes(StandardCharsets.US_ASCII), List.of());
            // the bookmark name is non-UTF-8 bytes as well
            Files.write(b.hgDir().resolve("bookmarks"), concat((node0 + " ").getBytes(StandardCharsets.US_ASCII), concat(raw, "\n".getBytes(StandardCharsets.US_ASCII))));
            if (configured != null) {
                Files.writeString(b.hgDir().resolve("hgrc"), "[ui]\nfallbackencoding = " + configured + "\n");
            }
            String latin = new String(raw, StandardCharsets.ISO_8859_1);
            String hgDesc = withHg ? hg(b.root, configured, "log", "-r", "0", "-T", "{desc}") : latin + " end";
            String hgUser = withHg ? hg(b.root, configured, "log", "-r", "0", "-T", "{author}") : latin + " <u@x>";
            String hgBranch = withHg ? hg(b.root, configured, "log", "-r", "0", "-T", "{branch}") : latin;
            String hgTag = withHg ? hg(b.root, configured, "tags", "-T", "{tag}\n").lines().filter(l -> !l.equals("tip")).findFirst().orElse("") : latin;
            String hgBookmark = withHg ? hg(b.root, configured, "bookmarks", "-T", "{bookmark}\n").trim() : latin;
            try (Hg h = Hg.open(b.root, options())) {
                Changeset c = h.changesets().addNode(NodeId.fromHex(node0)).call().values().iterator().next();
                assertThat(c.description()).as("설명 %s/%s", charset, configured).isEqualTo(hgDesc);
                assertThat(c.user().text()).as("사용자").isEqualTo(hgUser);
                assertThat(c.branch().value()).as("branch").isEqualTo(hgBranch);
                List<TagInfo> tg = h.tags().call();
                assertThat(tg.stream().map(TagInfo::name).filter(n -> !n.equals("tip")).toList()).as("tag").containsExactly(hgTag);
                assertThat(h.bookmarks().call().get(0).name()).as("bookmark").isEqualTo(hgBookmark);
                // the decoded names also resolve to the changeset (names are accepted as text)
                assertThat(h.resolve().setName(hgTag).call().toHex()).isEqualTo(node0);
                assertThat(h.resolve().setName(hgBookmark).call().toHex()).isEqualTo(node0);
            }
        } finally {
            b.cleanup();
        }
    }

    private static byte[] concat(byte[] a, byte[] c) {
        byte[] r = new byte[a.length + c.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(c, 0, r, a.length, c.length);
        return r;
    }

    @Test
    void defaultFallbackIsLatin1() throws Exception {
        check("ISO-8859-1", "café über", null);
    }

    @Test
    void configuredFallbackDecodesTheWholeValue() throws Exception {
        check("windows-1251", "Привет мир", "cp1251");
        check("EUC-KR", "한글 설명", "euc-kr");
        check("Shift_JIS", "日本語", "shift_jis");
    }

    @Test
    void unknownFallbackNameUsesLatin1() throws Exception {
        // A real hg aborts with "unknown encoding"; this library uses the default (ISO-8859-1) and emits one warning line (S16 E-5, intended difference)
        check("ISO-8859-1", "caf\u00e9", "no-such-charset", false);
    }

    @Test
    void aFallbackThatCannotDecodeTheValueFallsBackToLatin1WholeValue() throws Exception {
        // S16 E-5: if the configured fallback (utf-8, us-ascii) cannot decode a byte in the value, the whole value is decoded as ISO-8859-1 (hg substitutes U+FFFD; intended difference)
        check("ISO-8859-1", "caf\u00e9 \u00fc", "utf-8", false);
        check("ISO-8859-1", "caf\u00e9 \u00fc", "us-ascii", false);
    }
}
