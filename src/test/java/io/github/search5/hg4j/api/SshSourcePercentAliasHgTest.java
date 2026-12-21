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
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S10 B-50a: pulls from an ssh source containing percent escapes and compares the suffix name of the divergent bookmark with real hg 7.2.
 * Percent escapes in the source are decoded so that it matches the alias, while escapes in the alias are not decoded.
 */
class SshSourcePercentAliasHgTest {
    @Test
    void percentEncodedSshSourceNamesTheDivergentBookmarkAsHgDoes() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path root = SafeFiles.newTempDir("sshalias-");
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(root)) {
            Path src = root.resolve("src");
            ok(root, "init", src.toString());
            commit(src, "base");
            Path base = root.resolve("base");
            ok(root, "clone", "-q", src.toString(), base.toString());
            commit(src, "theirs");
            ok(src, "bookmark", "x");
            commit(base, "mine");
            ok(base, "bookmark", "x");
            Path fakessh = root.resolve("fakessh");
            Files.writeString(fakessh, "#!/bin/sh\nfor a in \"$@\"; do last=\"$a\"; done\nexec sh -c \"$last\"\n");
            assertThat(fakessh.toFile().setExecutable(true)).isTrue();

            String authority = "ssh://u@127.0.0.1:" + ssh.port + "/";
            String plain = authority + src;
            String encodedPath = authority + src.getParent() + "/%73rc";
            String encodedUser = "ssh://%75@127.0.0.1:" + ssh.port + "/" + src;
            List<String[]> cases = List.of(new String[] {plain, encodedPath}, new String[] {plain, encodedUser},
                    new String[] {encodedPath, encodedPath}, new String[] {encodedPath, plain});
            int n = 0;
            for (String[] c : cases) {
                Path theirs = copy(base, root.resolve("h" + n), c[0]);
                Path ours = copy(base, root.resolve("o" + n), c[0]);
                n++;
                ok(theirs, "pull", "-e", fakessh.toString(), "--remotecmd", "/usr/bin/hg", c[1]);
                try (Hg h = Hg.open(ours, OpenOptions.defaults().environment(HgEnvironment.builder()
                        .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build()))) {
                    h.pull().setSource(c[1]).setCredentials(Credentials.sshKey("u", ssh.clientKeyFile, null,
                            new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint)))).call();
                }
                assertThat(names(ours)).as("alias=%s source=%s", c[0], c[1]).isEqualTo(names(theirs));
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    private static List<String> names(Path repo) throws Exception {
        return Files.readString(repo.resolve(".hg/bookmarks")).lines().map(l -> l.substring(l.indexOf(' ') + 1)).sorted().toList();
    }

    private static void commit(Path repo, String name) throws Exception {
        Files.writeString(repo.resolve(name), name + "\n");
        ok(repo, "commit", "-qAm", name, "-u", "t", "-d", "0 0");
    }

    private static void ok(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
    }

    private static Path copy(Path from, Path to, String alias) throws Exception {
        assertThat(new ProcessBuilder("cp", "-a", from.toString(), to.toString()).start().waitFor()).isZero();
        Files.writeString(to.resolve(".hg/hgrc"), "[paths]\nal = " + alias + "\n");
        return to;
    }
}
