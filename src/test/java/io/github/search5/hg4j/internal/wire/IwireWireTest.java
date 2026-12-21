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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** Wire command behavior for S05 W-19a, W-19b, W-29a, W-30a, W-31a, W-37b and S03 H-16a, H-16d. */
class IwireWireTest {
    private static final String Z = "0".repeat(40);

    private static String bundleCaps(String lines) {
        return "HG20,bundle2=" + URLEncoder.encode("HG20\n" + lines, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String tip(WireFixture f) throws Exception {
        return f.text(f.http("heads")).strip().split(" ")[0];
    }

    // ---- W-29a
    @Test
    void streamRefusalListsThePeerVersionsSortedWithoutDuplicates() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            String[][] cases = {{"v3,v1", "v1,v3"}, {"v1,v1", "v1"}, {"V2", "V2"}, {"", ""}, {",v1", ",v1"}};
            for (String[] c : cases) {
                String body = f.text(f.http("getbundle", "bundlecaps", bundleCaps("stream=" + c[0]), "stream", "1", "common", Z,
                        "heads", tip(f)));
                assertThat(body).as(c[0]).contains("no common supported version with the client: v2; " + c[1]);
                assertThat(body.substring(body.indexOf("v2; ") + 4)).as(c[0]).startsWith(c[1]).doesNotStartWith(c[1] + ",");
            }
        }
    }

    // ---- H-16a, W-19a, W-19b
    @Test
    void everyPushkeyNamespaceRunsTheShellHooks() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear",
                "[hooks]\nprepushkey.t = echo \"PRE $HG_NAMESPACE|$HG_KEY\" >> log\npushkey.t = echo \"POST $HG_NAMESPACE|$HG_RET\" >> log")) {
            for (String ns : new String[] {"obsolete", "foo", "", "namespaces"}) {
                Files.deleteIfExists(f.repo.resolve("log"));
                String answer = f.text(f.http("pushkey", "namespace", ns, "key", "k", "old", "", "new", "v"));
                assertThat(answer).as(ns).startsWith("0\n");
                assertThat(Files.readAllLines(f.repo.resolve("log"))).containsExactly("PRE " + ns + "|k", "POST " + ns + "|0");
            }
            assertThat(f.text(f.http("pushkey", "namespace", "obsolete", "key", "abc", "old", "", "new", "v")))
                    .isEqualTo("0\nunknown key: b'abc'");
            Files.deleteIfExists(f.repo.resolve("log"));
            f.http("pushkey", "namespace", "bookmarks", "key", "x@y", "old", "", "new", tip(f));
            assertThat(Files.readAllLines(f.repo.resolve("log"))).containsExactly("PRE bookmarks|x@y", "POST bookmarks|0");
        }
    }

    @Test
    void aRejectingPrepushkeyAnswersTheSameForAnUnknownNamespace() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "[hooks]\nprepushkey = echo no; exit 3")) {
            for (String ns : new String[] {"obsolete", "foo"}) {
                assertThat(f.text(f.http("pushkey", "namespace", ns, "key", "k", "old", "", "new", "v")))
                        .isEqualTo("0\nno\npushkey-abort: prepushkey hook exited with status 3\n");
            }
        }
    }

    @Test
    void phaseKeysAreExactlyFortyHexDigits() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "[phases]\npublish = False")) {
            String t = tip(f);
            for (String key : new String[] {t.substring(0, 12), t.substring(0, 39), t + "0"}) {
                assertThat(f.http("pushkey", "namespace", "phases", "key", key, "old", "1", "new", "0").kind()).isEqualTo("fail");
            }
            assertThat(f.text(f.http("pushkey", "namespace", "phases", "key", t.toUpperCase(java.util.Locale.ROOT), "old", "1",
                    "new", "0"))).startsWith("1\n");
        }
    }

    // ---- H-16d
    @Test
    void aNulInNamespaceOrKeyFailsCleanlyWithHooksConfigured() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "[hooks]\nprepushkey = true\npushkey = true")) {
            Path marks = f.repo.resolve(".hg/bookmarks");
            String before = Files.exists(marks) ? Files.readString(marks) : null;
            for (String[] a : new String[][] {{"book\0marks", "k"}, {"bookmarks", "a\0b"}, {"obsolete", "dump\0"}}) {
                assertThat(f.text(f.http("pushkey", "namespace", a[0], "key", a[1], "old", "", "new", ""))).isEqualTo("0\n");
            }
            assertThat(Files.exists(marks) ? Files.readString(marks) : null).isEqualTo(before);
        }
    }

    // ---- W-30a, W-31a
    @Test
    void onlyExactlyStreamV2SkipsAPullBundleLine() throws Exception {
        for (String v : new String[] {"V2", "v1", "v3", "xx", ""}) {
            assertThat(pull("x.hg BUNDLESPEC=none-v2%3Bstream%3D" + v + "\n")).as(v).isEqualTo("FILE-x");
        }
        assertThat(pull("x.hg BUNDLESPEC=none-v2%3Bstream%3Dv2\n")).isNotEqualTo("FILE-x");
        assertThat(pull("x.hg BUNDLESPEC=none-v1%3Bstream%3Dv2\n")).isNotEqualTo("FILE-x");
    }

    @Test
    void pullBundleManifestLineShapes() throws Exception {
        assertThat(pull("dir\nnosuch\nlocked\n \t\n  x.hg\r\n")).isEqualTo("FILE-x");
        assertThat(pull("# c\n#x\nx.hg")).isEqualTo("FILE-x");
        assertThat(pull("x.hg BUNDLESPEC=foo BUNDLESPEC=none-v2")).isEqualTo("FILE-x");
        assertThat(pull("x.hg BUNDLESPEC=none-v2 BUNDLESPEC=foo")).isNotEqualTo("FILE-x");
        assertThat(pull("%78.hg\ny.hg\n")).isEqualTo("FILE-y");
        assertThat(pull("empty.hg\nx.hg\n")).isEmpty();
    }

    /** A field without {@code =} is skipped on its own (S04 E-48, S05 W-31a; real hg fails the whole request). */
    @Test
    void aPullBundleFieldWithoutEqualsIsIgnoredAlone() throws Exception {
        assertThat(pull("x.hg flag\ny.hg\n")).isEqualTo("FILE-x");
        assertThat(pull("x.hg flag BUNDLESPEC=none-v2\ny.hg\n")).isEqualTo("FILE-x");
        assertThat(pull("x.hg =v\ny.hg\n")).isEqualTo("FILE-x"); // hg also picks x
        assertThat(pull("x.hg flag BUNDLESPEC=foo\ny.hg\n")).isEqualTo("FILE-y"); // the other fields on the same line are still honored
        assertThat(pull("x.hg flag heads=zz\ny.hg\n")).isEqualTo("FILE-y");
    }

    /** W-31a: a non-UTF-8 line before the matching one has no effect on later lines. */
    @Test
    void aNonUtf8LineBeforeTheMatchingOneHasNoEffect() throws Exception {
        assertThat(pull(new byte[] {(byte) 0xff, (byte) 0xfe, ' ', 'k', '=', (byte) 0xe9, '\n', 'x', '.', 'h', 'g', '\n'}))
                .isEqualTo("FILE-x");
    }

    /** Makes an HTTP getbundle with the manifest and returns the file text sent as a pull bundle (or the text of the ordinary answer). */
    private static String pull(String manifest) throws Exception {
        return pull(manifest.getBytes(StandardCharsets.UTF_8));
    }

    private static String pull(byte[] manifest) throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "[server]\npullbundle = True")) {
            Path hg = f.repo.resolve(".hg");
            Files.writeString(hg.resolve("x.hg"), "FILE-x");
            Files.writeString(hg.resolve("y.hg"), "FILE-y");
            Files.writeString(hg.resolve("empty.hg"), "");
            Files.createDirectory(hg.resolve("dir"));
            Path locked = Files.writeString(hg.resolve("locked"), "FILE-locked");
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
            Assumptions.assumeFalse(Files.isReadable(locked));
            Files.write(hg.resolve("pullbundles.manifest"), manifest);
            WireReplay.Got g = f.call(WireRequest.Transport.HTTP, "getbundle", List.of("partial-pull"), null, "bundlecaps",
                    bundleCaps("changegroup=02"), "common", Z, "heads", tip(f));
            return f.text(g);
        }
    }

    // ---- W-37b
    @Test
    void inlineBundlePathShapes() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            Path cache = Files.createDirectories(f.repo.resolve(".hg/bundle-cache/sub")).getParent();
            Files.writeString(cache.resolve("x"), "XX");
            Files.writeString(cache.resolve("sub/in"), "IN");
            Files.writeString(cache.resolve("zero"), "");
            Path outside = Files.writeString(f.work.resolve("secret"), "SECRET");
            Files.createSymbolicLink(cache.resolve("ln-in"), cache.resolve("x"));
            Files.createSymbolicLink(cache.resolve("ln-out"), outside);
            Files.createSymbolicLink(cache.resolve("ln-broken"), cache.resolve("none"));
            for (String ok : new String[] {"x", "./x", "sub/../x", "../bundle-cache/x", "ln-in",
                    cache.toAbsolutePath() + "/x"}) {
                assertThat(inline(f, ok)).as(ok).isEqualTo("stream:\2XX");
            }
            for (String ok : new String[] {"sub/in", "sub//in", "sub/./in"}) {
                assertThat(inline(f, ok)).as(ok).isEqualTo("stream:\2IN");
            }
            assertThat(inline(f, "zero")).isEqualTo("stream:\0");
            for (String bad : new String[] {"x/", "x/.", "x/../x", "nosuch/../x", "", ".", "..", "sub", outside.toString(), "ln-out",
                    "ln-broken", " x", "x ", "x\n", "ÿþ", "n".repeat(300), "sub\\in", "~/x", "$HOME", "x\0y"}) {
                assertThat(inline(f, bad)).as(bad).startsWith("fail:");
            }
        }
    }

    private static String inline(WireFixture f, String path) throws Exception {
        WireReplay.Got g = f.call(WireRequest.Transport.SSH, "get_cached_bundle_inline", "path", path);
        return g.kind() + ":" + f.text(g);
    }
}
