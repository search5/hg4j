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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * An application's configuration override ({@code HgEnvironment.configOverride}; S03 C-8) affects shell hooks the same way as {@code --config} of a real hg.
 * The same override is applied to the same repository configuration, and the order of the {@code pretxnclose} hooks that run while a bookmark is created is compared.
 */
class ConfigOverrideHooksDifferentialTest {
    private static String run(Path work, String name, List<String[]> overrides, boolean real) throws Exception {
        Path repo = work.resolve(name);
        assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
        Files.writeString(repo.resolve("f"), "x\n");
        assertThat(TestHg.run(repo, "ci", "-qAm", "c", "-u", "t", "-d", "0 0").rc()).isZero();
        Path log = work.resolve(name + ".log");
        Files.writeString(repo.resolve(".hg/hgrc"), "[hooks]\npretxnclose.b = echo file-b >> " + log
                + "\npretxnclose.a = echo file-a >> " + log + "\n");
        List<String[]> given = new ArrayList<>();
        for (String[] o : overrides) {
            given.add(new String[] {o[0], o[1], o[2].replace("LOG", log.toString())});
        }
        if (real) {
            List<String> args = new ArrayList<>();
            for (String[] o : given) {
                args.add("--config");
                args.add(o[0] + "." + o[1] + "=" + o[2]);
            }
            args.addAll(List.of("bookmark", "-r", "0", "m"));
            assertThat(TestHg.run(repo, args.toArray(String[]::new)).rc()).isZero();
        } else {
            HgEnvironment.Builder env = HgEnvironment.builder();
            for (String[] o : given) {
                env.configOverride(o[0], o[1], o[2]);
            }
            try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env.build()))) {
                h.bookmark().setName("m").setTarget(h.resolve().setName("0").call()).call();
            }
        }
        return Files.exists(log) ? Files.readString(log).replace("\n", " ").strip() : "";
    }

    @Test
    void overridesActOnShellHooksLikeHgConfigOption() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("cfgover");
        try {
            List<List<String[]>> scenes = List.of(
                    List.of(),
                    List.<String[]>of(new String[] {"hooks", "pretxnclose.c", "echo cli-c >> LOG"}),
                    List.<String[]>of(new String[] {"hooks", "pretxnclose.b", "echo cli-b >> LOG"}),
                    List.<String[]>of(new String[] {"hooks", "pretxnclose.a", ""}),
                    List.<String[]>of(new String[] {"hooks", "priority.pretxnclose.a", "5"}),
                    List.of(new String[] {"hooks", "pretxnclose", "echo cli-plain >> LOG"},
                            new String[] {"hooks", "pretxnclose.0", "echo cli-0 >> LOG"}));
            List<String> diffs = new ArrayList<>();
            for (int i = 0; i < scenes.size(); i++) {
                String hg = run(work, "hg" + i, scenes.get(i), true);
                String ours = run(work, "us" + i, scenes.get(i), false);
                if (!hg.equals(ours)) {
                    diffs.add("scene " + i + ": hg=[" + hg + "] ours=[" + ours + "]");
                }
            }
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
