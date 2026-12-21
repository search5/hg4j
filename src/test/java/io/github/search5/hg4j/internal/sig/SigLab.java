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
 * S12 의 실제 gpg 와 실제 hg 비교 시험 도구(블랙박스). 임시 GNUPGHOME 마다 키를 만들고 내보내고, 저장소에 {@code .hg/localsigs} 줄을 써
 * 놓고 hg 의 {@code sigs} 와 이 라이브러리의 판정을 나란히 얻는다. 끝나면 {@link #close} 가 쓴 GNUPGHOME 의 gpg-agent 만 끈다.
 */
final class SigLab implements AutoCloseable {
    /** hg 의 {@code sigs} 결과: 종료 코드, 유효 줄 수, 전체 출력. */
    record HgSigs(int rc, int valid, String out) {}

    final Path root;
    private final List<Path> homes = new ArrayList<>();
    private int counter;
    final Path hgrc;
    Path repo;
    String node0;
    String node1;

    /** 대조할 hg 실행 파일(기본은 표준판). Rust 판 재확인이 바꾼다. */
    String hgBin = "/usr/bin/hg";

    SigLab() throws Exception {
        root = SafeFiles.newTempDir("sl");
        hgrc = root.resolve("hgrc");
        Files.writeString(hgrc, "[ui]\nusername = t <t@example.test>\n[extensions]\ngpg =\n");
        repo = newRepo("r0");
        node0 = hgOut(repo, null, "log", "-r", "0", "-T", "{node}").strip();
        node1 = hgOut(repo, null, "log", "-r", "1", "-T", "{node}").strip();
    }

    /** 커밋 둘이 있는 새 저장소. */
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
        e.put("XDG_CACHE_HOME", root.resolve("xdg-cache").toString()); // hg 의 lfs 가 사용자 캐시에 쓰지 않게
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
                // 오류 출력은 버려도 된다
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
                // 읽지 않고 끝난 프로세스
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

    /** 키를 만들고 주 키 지문(대문자 16진)을 돌려준다. {@code extra} 는 gpg 앞 옵션(예: {@code --compliance=gnupg}). */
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

    /** {@code .hg/localsigs} 를 쓴다. */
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

    /** 이 라이브러리의 모든 항목(상태 포함). */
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
                // 이미 없음
            }
        }
        try {
            SafeFiles.deleteTree(root);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
