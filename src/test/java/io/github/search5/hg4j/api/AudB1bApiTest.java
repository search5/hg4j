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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.hooks.HgHooks;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** Deviations found by the S03 specification audit (AUD-B1b), exercised through library calls. */
class AudB1bApiTest {
    private static OpenOptions options(HgHooks hooks) {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).hooks(hooks)
                .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build()).build());
    }

    private static Path linear(Path work) throws Exception {
        Path repo = work.resolve("src");
        Files.move(Vectors.bundle("S05", "repos.tar.xz").freshCopy("W1-linear").resolve("W1-linear"), repo);
        return repo;
    }

    @Test
    void j4TheTypedChangegroupHooksOfTheEnvironmentWorkForALocalPull() throws Exception {
        Path work = SafeFiles.newTempDir("audb1b-");
        try {
            Path src = linear(work);
            Path dst = work.resolve("dst");
            List<String> seen = new ArrayList<>();
            HgHooks hooks = HgHooks.builder().onPreChangegroup(c -> {
                seen.add("pre " + c.nodes().size());
                return true;
            }).onPostChangegroup(c -> seen.add("post " + c.nodes().size())).build();
            Hg.init().setDirectory(dst).setOptions(options(hooks)).call().close();
            int count;
            try (Hg hg = Hg.open(dst, options(hooks))) {
                count = hg.pull().setSource(src.toString()).call().newNodes().size();
            }
            assertThat(count).isPositive();
            assertThat(seen).containsExactly("pre 0", "post " + count);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void c6ARepositoryConfigFileThatFailsWhileBeingReadFailsTheOpen() throws Exception {
        Path mem = Path.of("/proc/self/mem");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(mem) && Files.isReadable(mem));
        Path work = SafeFiles.newTempDir("audb1b-");
        try {
            Path repo = linear(work);
            Files.deleteIfExists(repo.resolve(".hg/hgrc"));
            Files.createSymbolicLink(repo.resolve(".hg/hgrc"), mem);
            assertThatThrownBy(() -> Hg.open(repo, options(HgHooks.builder().build())).close())
                    .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void c20AnUnreadableServeInlineValueFailsTheCloneBundleRefresh() throws Exception {
        Path work = SafeFiles.newTempDir("audb1b-");
        try {
            Path repo = linear(work);
            Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nclonebundles=\n[clone-bundles]\n"
                    + "auto-generate.formats=gzip-v2\ntrigger.revs=1\nurl-template=https://cdn.example/{basename}\n"
                    + "auto-generate.serve-inline=ture\n");
            var env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", ""))
                    .cloneBundlePublisher(io.github.search5.hg4j.spi.CloneBundlePublisher.of(b -> { }, b -> { })).build();
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                assertThatThrownBy(() -> hg.cloneBundles().call())
                        .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG));
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** C-8: a value given by the application in code takes precedence over every file. This includes the trust list. */
    @Test
    void c8AnOverriddenTrustListAppliesToTheRepositoryFiles() throws Exception {
        Path rootOwned = Path.of("/etc/mercurial/hgrc.d/cacerts.rc");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(rootOwned)
                && Files.getOwner(rootOwned).getName().equals("root") && !System.getProperty("user.name").equals("root"));
        Path work = SafeFiles.newTempDir("audb1b-");
        try {
            Path repo = linear(work);
            Files.deleteIfExists(repo.resolve(".hg/hgrc"));
            Files.createSymbolicLink(repo.resolve(".hg/hgrc"), rootOwned);
            var plain = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "")).build();
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(plain))) {
                assertThat(hg.config().get("web", "cacerts")).isNull();
            }
            var trusting = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", ""))
                    .configOverride("trusted", "users", "root").build();
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(trusting))) {
                assertThat(hg.config().get("web", "cacerts")).isNotNull();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** H-23: the application must be able to capture the hook output of a library call in its log. */
    @Test
    void h23TheHookOutputOfALibraryWriteReachesTheLog() throws Exception {
        Path work = SafeFiles.newTempDir("audb1b-");
        java.util.logging.Logger log = java.util.logging.Logger.getLogger("io.github.search5.hg4j.hooks");
        List<String> lines = new ArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord r) {
                lines.add(r.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        java.util.logging.Level old = log.getLevel();
        log.setLevel(java.util.logging.Level.FINE);
        handler.setLevel(java.util.logging.Level.FINE);
        log.addHandler(handler);
        try {
            Path repo = linear(work);
            Files.writeString(repo.resolve(".hg/hgrc"), "[hooks]\npretxnclose = echo said-by-the-hook\n");
            try (Hg hg = Hg.open(repo, options(HgHooks.builder().build()))) {
                hg.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Root())
                        .setUser(new io.github.search5.hg4j.HgUser("t <t@x>")).setMessage("m")
                        .addChange(new io.github.search5.hg4j.write.FileChange.Put("n",
                                io.github.search5.hg4j.FileContent.of(new byte[] {'n'}), null))
                        .call();
            }
            assertThat(lines).anySatisfy(l -> assertThat(l).contains("said-by-the-hook"));
        } finally {
            log.removeHandler(handler);
            log.setLevel(old);
            SafeFiles.deleteTree(work);
        }
    }
}
