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
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.ThrowingSupplier;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** S03 C-12 scope: on every public path where reading (or re-reading) the configuration fails with a CONFIG error, the message does not contain the full server path. */
class ConfigErrorPublicPathsTest {
    private static OpenOptions options(Map<String, String> env) {
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(env)
                .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build());
    }

    private static void assertNoPath(ThrowingSupplier<?> call, Path root, String name) {
        try {
            call.get();
            throw new AssertionError(name + ": 오류가 나야 한다");
        } catch (HgException e) {
            assertThat(e.getMessage()).as(name).startsWith("config error at ").doesNotContain(root.toString());
        } catch (Throwable t) {
            throw new AssertionError(name, t);
        }
    }

    @Test
    void noPublicPathCarriesTheFullPathOfAConfigError() throws Exception {
        RepoBundle b = Vectors.bundle("S11", "repos.tar.xz");
        Path root = b.freshCopy("basic", "empty");
        try {
            Path basic = root.resolve("basic");
            Path broken = root.resolve("empty");
            Map<String, String> clean = Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin");
            Files.writeString(broken.resolve(".hg/hgrc"), "[a[b]\n");

            // opening the source of an exchange command (local pull)
            try (Hg hg = Hg.open(basic, options(clean))) {
                assertNoPath(() -> hg.pull().setSource(broken.toString()).call(), root, "pull 의 원본");
                // opening the destination repository of a bundle
                assertNoPath(() -> hg.bundle().setDestinationPath(broken).setOutput(root.resolve("x.hg")).call(), root, "bundle 의 대상");
                // the path that re-reads the configuration after writing it
                Files.writeString(basic.resolve(".hg/hgrc"), "[a[b]\n");
                assertNoPath(() -> hg.configure().setValue("ui", "quiet", "true").call(), root,
                        "configure");
            }
            Files.writeString(basic.resolve(".hg/hgrc"), "");

            // init: an error in the user configuration file (HGRCPATH)
            Path rc = root.resolve("user.rc");
            Files.writeString(rc, "[a[b]\n");
            assertNoPath(() -> Hg.init().setDirectory(root.resolve("fresh")).setOptions(options(Map.of("HGRCPATH", rc.toString(),
                    "PATH", "/usr/bin:/bin"))).call(), root, "init");

            // fork: an error in the configuration read when opening the destination after the source was opened
            Path rc2 = root.resolve("late.rc");
            Files.writeString(rc2, "");
            try (Hg hg = Hg.open(basic, options(Map.of("HGRCPATH", rc2.toString(), "PATH", "/usr/bin:/bin")))) {
                Files.writeString(rc2, "[a[b]\n");
                assertNoPath(() -> hg.fork().setDestination(root.resolve("forked")).call(), root, "fork");
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
