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
package io.github.search5.hg4j.internal.http;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** Test helpers that read the S06 reference vectors (scenes and flows) and unpack scene repositories, plus black-box runs of a real hg (state reading, client flows). */
final class S06Scenes {
    static final String HG = "/usr/bin/hg";
    static final String HG_RUST = System.getProperty("user.home") + "/.cache/hg4j/hg-rust-7.2.4/bin/hg";

    private S06Scenes() {}

    static Map<String, Object> expected() throws IOException {
        return Json.map(Vectors.json("S06", "expected.json.xz"));
    }

    static RepoBundle repos() throws IOException {
        return Vectors.bundle("S05", "repos.tar.xz");
    }

    /** Unpacks the repository of a scene (or flow) into a new directory and applies its hgrc and files. Returns the path of the repository directory. */
    static Path unpack(Map<String, Object> sc, RepoBundle repos) throws IOException {
        Path work = SafeFiles.newTempDir("s06-");
        String name = Json.str(sc.get("repo"));
        Path copy = repos.freshCopy(name);
        Path repo = work.resolve("r");
        Files.move(copy.resolve(name), repo);
        Files.writeString(repo.resolve(".hg/hgrc"), "\n" + Json.str(sc.get("hgrc")) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        if (sc.get("files") != null) {
            for (Map.Entry<String, Object> e : Json.map(sc.get("files")).entrySet()) {
                Path p = repo.resolve(e.getKey());
                Files.createDirectories(p.getParent());
                Files.writeString(p, Json.str(e.getValue()), StandardCharsets.ISO_8859_1);
            }
        }
        return repo;
    }

    /** Hash of all files under {@code .hg} except caches, locks and configuration, used to check that nothing changed after a refusal. */
    static String stateHash(Path repo) throws IOException {
        Path top = repo.resolve(".hg");
        List<Path> files = new ArrayList<>();
        try (Stream<Path> w = Files.walk(top)) {
            w.filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)).forEach(files::add);
        }
        Collections.sort(files);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Path p : files) {
                Path rel = top.relativize(p);
                boolean skip = false;
                for (Path part : rel.getParent() == null ? List.<Path>of() : rel.getParent()) {
                    if (part.toString().equals("cache") || part.toString().equals("wcache")) {
                        skip = true;
                    }
                }
                String n = p.getFileName().toString();
                if (skip || n.equals("hgrc") || n.equals("lock") || n.equals("wlock")) {
                    continue;
                }
                md.update(rel.toString().getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(Files.readAllBytes(p));
                md.update((byte) 0);
            }
            return java.util.HexFormat.of().formatHex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Result of running a real hg. */
    record Run(int code, String out, String err) {}

    /** Runs hg as a black box (ulimit 4GB, empty HGRCPATH, time limit). */
    static Run hg(String hgBinary, Path home, Path cwd, List<String> args, int timeoutSeconds) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "x", hgBinary));
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> env = pb.environment();
        env.clear();
        env.put("PATH", System.getenv("PATH"));
        env.put("HGRCPATH", "");
        env.put("HGPLAIN", "1");
        env.put("TZ", "UTC");
        env.put("LC_ALL", "C");
        env.put("HOME", home.toString());
        env.put("HGUSER", "t");
        if (cwd != null) {
            pb.directory(cwd.toFile());
        }
        Path outFile = Files.createTempFile(home, "o", ".txt");
        Path errFile = Files.createTempFile(home, "e", ".txt");
        pb.redirectOutput(outFile.toFile());
        pb.redirectError(errFile.toFile());
        pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        Process p = pb.start();
        if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            p.waitFor(10, TimeUnit.SECONDS);
            return new Run(-1, Files.readString(outFile, StandardCharsets.UTF_8), "TIMEOUT");
        }
        return new Run(p.exitValue(), new String(Files.readAllBytes(outFile), StandardCharsets.UTF_8),
                new String(Files.readAllBytes(errFile), StandardCharsets.UTF_8));
    }

    /** Reads changesets (node, phase) and bookmarks with the standard hg, in the same text format as the reference {@code final}. */
    static String stateText(Path home, Path repo) throws IOException, InterruptedException {
        List<String> cfg = List.of("--config", "storage.revlog.persistent-nodemap.slow-path=allow", "--config",
                "hooks.prelistkeys=", "-R", repo.toString());
        List<String> a = new ArrayList<>(cfg);
        a.addAll(List.of("log", "-T", "{node} {phase}\\n"));
        List<String> b = new ArrayList<>(cfg);
        b.addAll(List.of("log", "-r", "bookmark()", "-T", "{bookmarks} {node}\\n"));
        return sortedLines(hg(HG, home, null, a, 120).out()) + "--\n" + sortedLines(hg(HG, home, null, b, 120).out());
    }

    private static String sortedLines(String text) {
        String[] lines = text.split("(?<=\n)");
        Arrays.sort(lines);
        return String.join("", lines);
    }

    static Map<String, String> flowsByName() {
        return new HashMap<>();
    }
}
