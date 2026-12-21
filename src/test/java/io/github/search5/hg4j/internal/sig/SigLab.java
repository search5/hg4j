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
package io.github.search5.hg4j.internal.sig;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SignatureEntry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import vectors.SafeFiles;

/**
 * Black-box test harness for the S12 comparison of the real gpg and the real hg. For each temporary GNUPGHOME it
 * creates and exports keys, writes lines into {@code .hg/localsigs} of a repository, and returns the {@code sigs}
 * output of hg next to the verdicts of this library. {@link #close} stops only the gpg-agent of the GNUPGHOME
 * directories it used.
 */
final class SigLab implements AutoCloseable {
    /** Result of {@code sigs} in hg: exit code, number of valid lines, and the whole output. */
    record HgSigs(int rc, int valid, String out) {}

    final Path root;
    private final List<Path> homes = new ArrayList<>();
    private int counter;
    final Path hgrc;
    Path repo;
    String node0;
    String node1;

    /**
     * The hg executable to compare against (the standard build by default); a re-check with the Rust build changes it.
     */
    String hgBin = "/usr/bin/hg";

    SigLab() throws Exception {
        root = SafeFiles.newTempDir("sl");
        hgrc = root.resolve("hgrc");
        Files.writeString(hgrc, "[ui]\nusername = t <t@example.test>\n[extensions]\ngpg =\n");
        repo = newRepo("r0");
        node0 = hgOut(repo, null, "log", "-r", "0", "-T", "{node}").strip();
        node1 = hgOut(repo, null, "log", "-r", "1", "-T", "{node}").strip();
    }

    /** Creates a new repository with two commits. */
    Path newRepo(String name) throws Exception {
        Path r = root.resolve(name);
        Files.createDirectories(r);
        hgOut(r, null, "init");
        Files.writeString(r.resolve("a"), "a\n");
        hgOut(r, null, "add", "a");
        hgOut(r, null, "commit", "-m", "one", "-d", "1700000000 0");
        Files.writeString(r.resolve("a"), "b\n");
        hgOut(r, null, "commit", "-m", "two", "-d", "1700000001 0");
        return r;
    }

    Path newHome() throws IOException {
        Path h = root.resolve("g" + (counter++));
        Files.createDirectories(h);
        Files.setPosixFilePermissions(h, PosixFilePermissions.fromString("rwx------"));
        homes.add(h);
        return h;
    }

    Map<String, String> env(Path home) {
        Map<String, String> e = new HashMap<>();
        e.put("GNUPGHOME", home == null ? root.resolve("nohome").toString() : home.toString());
        e.put("LC_ALL", "C");
        e.put("HGRCPATH", hgrc.toString());
        e.put("HGPLAIN", "1");
        e.put("XDG_CACHE_HOME", root.resolve("xdg-cache").toString()); // keeps the lfs extension of hg from writing to the user cache
        return e;
    }

    record Result(int rc, byte[] out, String err) {}

    Result runFull(Path cwd, Map<String, String> env, byte[] stdin, String... cmd) throws Exception {
        List<String> full = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" \"$@\""));
        full.addAll(List.of(cmd));
        ProcessBuilder pb = new ProcessBuilder(full).directory(cwd.toFile());
        pb.environment().putAll(env);
        Process p = pb.start();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread t = new Thread(() -> {
            try {
                err.writeBytes(p.getErrorStream().readAllBytes());
            } catch (IOException e) {
                // The error output may be discarded.
            }
        });
        t.start();
        Thread w = new Thread(() -> {
            try {
                if (stdin != null) {
                    p.getOutputStream().write(stdin);
                }
                p.getOutputStream().close();
            } catch (IOException e) {
                // The process ended without its output being read.
            }
        });
        w.start();
        byte[] out = p.getInputStream().readAllBytes();
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        t.join();
        w.join();
        return new Result(p.exitValue(), out, err.toString(StandardCharsets.ISO_8859_1));
    }

    String hgOut(Path cwd, Path home, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(hgBin));
        cmd.addAll(List.of(args));
        Result r = runFull(cwd, env(home), null, cmd.toArray(String[]::new));
        return new String(r.out(), StandardCharsets.UTF_8) + r.err();
    }

    byte[] gpg(Path home, byte[] stdin, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("gpg", "--batch", "--pinentry-mode", "loopback", "--passphrase", ""));
        cmd.addAll(List.of(args));
        return runFull(root, env(home), stdin, cmd.toArray(String[]::new)).out();
    }

    Result gpgFull(Path home, byte[] stdin, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("gpg", "--batch", "--pinentry-mode", "loopback", "--passphrase", ""));
        cmd.addAll(List.of(args));
        return runFull(root, env(home), stdin, cmd.toArray(String[]::new));
    }

    /**
     * Generates a key and returns the primary key fingerprint in upper-case hex. {@code extra} holds gpg options placed
     * first (for example {@code --compliance=gnupg}).
     */
    String genKey(Path home, String uid, String algo, String expire, String... extra) throws Exception {
        List<String> a = new ArrayList<>(List.of(extra));
        a.addAll(List.of("--quick-generate-key", uid, algo, "sign", expire));
        Result r = gpgFull(home, null, a.toArray(String[]::new));
        if (r.rc() != 0) {
            throw new IllegalStateException("gpg 키 만들기 실패 " + algo + ": " + r.err());
        }
        String colons = new String(gpg(home, null, "--with-colons", "--list-keys", uid), StandardCharsets.ISO_8859_1);
        return colons.lines().filter(l -> l.startsWith("fpr:")).findFirst().orElseThrow().split(":")[9];
    }

    byte[] exportPub(Path home, String fpr) throws Exception {
        return gpg(home, null, "--export", fpr);
    }

    void importKeys(Path home, byte[]... pubs) throws Exception {
        for (byte[] p : pubs) {
            gpg(home, p, "--import");
        }
    }

    byte[] detachSign(Path home, String fpr, String nodeHex, boolean armor, String... extra) throws Exception {
        List<String> a = new ArrayList<>(List.of(extra));
        a.add("--detach-sign");
        if (armor) {
            a.add("--armor");
        }
        a.addAll(List.of("--local-user", fpr, "-o", "-"));
        return gpg(home, (nodeHex + "\n").getBytes(StandardCharsets.US_ASCII), a.toArray(String[]::new));
    }

    static String b64(byte[] b) {
        return java.util.Base64.getEncoder().encodeToString(b);
    }

    /** Writes {@code .hg/localsigs}. */
    void writeLocal(Path r, String content) throws IOException {
        Files.writeString(r.resolve(".hg").resolve("localsigs"), content, StandardCharsets.ISO_8859_1);
    }

    HgSigs hgSigs(Path r, Path home, Map<String, String> more, String... extraArgs) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(hgBin, "sigs"));
        cmd.addAll(List.of(extraArgs));
        Map<String, String> e = env(home);
        e.putAll(more);
        Result res = runFull(r, e, null, cmd.toArray(String[]::new));
        String out = new String(res.out(), StandardCharsets.UTF_8) + res.err();
        int valid = (int) new String(res.out(), StandardCharsets.UTF_8).lines()
                .filter(l -> l.matches(".* +\\d+:[0-9a-f]{40}")).count();
        return new HgSigs(res.rc(), valid, out);
    }

    HgSigs hgSigs(Path r, Path home) throws Exception {
        return hgSigs(r, home, Map.of());
    }

    /** All entries of this library, including their status. */
    List<SignatureEntry> lib(Path r, Instant now, List<byte[]> keys, boolean secret) throws Exception {
        List<SignatureEntry> got = new ArrayList<>();
        try (Hg base = Hg.open(r)) {
            Hg hg = secret ? base.includingSecret() : base;
            try (var c = hg.signatures().setKeys(keys).setNow(now)
                    .setListing(io.github.search5.hg4j.api.SignaturesCommand.Listing.ALL_ENTRIES).call()) {
                c.forEach(got::add);
            }
        }
        return got;
    }

    List<SignatureEntry> lib(Path r, Instant now, List<byte[]> keys) throws Exception {
        return lib(r, now, keys, false);
    }

    static long valid(List<SignatureEntry> es) {
        return es.stream().filter(e -> e.status().isValid()).count();
    }

    static boolean isLocal(SignatureEntry e) {
        return e.source().kind() == SigFileKind.LOCALSIGS;
    }

    @Override
    public void close() {
        for (Path h : homes) {
            try {
                runFull(root, env(h), null, "gpgconf", "--kill", "gpg-agent");
            } catch (Exception e) {
                // Already gone.
            }
        }
        try {
            SafeFiles.deleteTree(root);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
