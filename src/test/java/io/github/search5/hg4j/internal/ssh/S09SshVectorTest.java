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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Feeds the 7 {@code ssh} sessions of the S09 recorded {@code local.json.xz} (the largefiles command frames: getlfile,
 * statlfile, putlfile, lheads) to {@code HgSshServer} as input bytes and compares the standard output bytes and the
 * resulting {@code .hg/largefiles} objects (names and SHA-256). To run a single session, set the environment variable
 * {@code S09_ONLY=<part of a session name>}.
 */
class S09SshVectorTest {
    @Test
    void sshSessions() throws Exception {
        Map<String, Object> root = Json.map(Vectors.json("S09", "local.json.xz"));
        RepoBundle repos = Vectors.bundle("S09", "repos.tar.xz");
        String only = System.getenv("S09_ONLY");
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : Json.list(root.get("ssh"))) {
            Map<String, Object> sc = Json.map(o);
            String name = Json.str(sc.get("name"));
            if (only != null && !name.contains(only)) {
                continue;
            }
            Path work = SafeFiles.newTempDir("s09ssh-");
            try {
                String repoName = Json.str(sc.get("repo"));
                Path repo = work.resolve("r");
                Files.move(repos.freshCopy(repoName).resolve(repoName), repo);
                Files.writeString(repo.resolve(".hg/hgrc"), Json.str(sc.get("hgrc")).replace("{usercache}", work.resolve("usercache").toString()),
                        StandardCharsets.UTF_8);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (Hg hg = Hg.open(repo)) {
                    HgSshServer.builder(hg, HgServerPolicy.builder().hooks(HgHooks.builder().build()).build()).build().handle(
                            new ByteArrayInputStream(Base64.getDecoder().decode(Json.str(sc.get("stdin")))), out,
                            new ByteArrayOutputStream(), false);
                }
                total += 2;
                byte[] want = Base64.getDecoder().decode(Json.str(sc.get("out")));
                if (!java.util.Arrays.equals(want, out.toByteArray())) {
                    failures.add(name + " : out want " + clip(want) + " got " + clip(out.toByteArray()));
                }
                Map<String, String> now = flat(repo.resolve(".hg/largefiles"));
                if (!now.toString().equals(new TreeMap<>(Json.map(sc.get("largefiles"))).toString())) {
                    failures.add(name + " (객체) : want " + new TreeMap<>(Json.map(sc.get("largefiles"))) + " got " + now);
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        System.out.println("S09 SSH 정답: " + total + "건, 실패 " + failures.size());
        assertThat(failures).as("실패 %d/%d\n%s", failures.size(), total, String.join("\n", failures)).isEmpty();
    }

    private static String clip(byte[] b) {
        return new String(b, 0, Math.min(b.length, 200), StandardCharsets.ISO_8859_1).replace("\n", "\\n");
    }

    private static Map<String, String> flat(Path top) throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> w = Files.list(top)) {
            for (Path p : (Iterable<Path>) w.filter(Files::isRegularFile)::iterator) {
                if (!p.getFileName().toString().equals("dirstate")) {
                    out.put(p.getFileName().toString(), HexFormat.of().formatHex(
                            MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))));
                }
            }
        }
        return out;
    }
}
