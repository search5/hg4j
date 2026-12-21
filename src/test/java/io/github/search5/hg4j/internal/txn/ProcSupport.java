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
package io.github.search5.hg4j.internal.txn;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Tools for two-process tests (V05): start real hg in the background (4 GB memory limit), run library operations in another JVM,
 * and kill the process with SIGKILL at the N-th file-changing system call using {@code strace} (power-loss simulation).
 */
final class ProcSupport {
    static final String HG = "/usr/bin/hg";
    static final String RUST = System.getProperty("user.home") + "/.cache/hg4j/hg-rust-7.2.4/bin/hg";
    /** System calls that change a repository (write, rename, delete, truncate, link, directory). The process is killed at the N-th strace match. */
    static final String MUTATING = "write,pwrite64,rename,renameat,renameat2,unlink,unlinkat,ftruncate,truncate,symlink,symlinkat,"
            + "link,linkat,mkdir,mkdirat,fsync,fdatasync";
    static final HgUser USER = new HgUser("Tester <t@example.org>");
    static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private ProcSupport() {}

    static boolean hgAvailable() {
        return Files.isExecutable(Path.of(HG));
    }

    static boolean straceAvailable() {
        return Files.isExecutable(Path.of("/usr/bin/strace"));
    }

    static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /** {@link #options()} that allows pulling from a local source. */
    static OpenOptions localPullOptions() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build())
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    // ---- real hg process ----

    /** The hg command line (exec after ulimit; the pid of the started process is hg's pid). */
    static List<String> hgCommand(String... args) {
        return hgCommandWith(HG, args);
    }

    static List<String> hgCommandWith(String bin, String... args) {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" \"$@\"", bin));
        cmd.addAll(List.of(args));
        return cmd;
    }

    static ProcessBuilder env(ProcessBuilder pb, Path cwd) {
        pb.directory(cwd.toFile()).redirectErrorStream(true);
        pb.environment().put("HGRCPATH", "/dev/null");
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("LC_ALL", "C");
        pb.environment().put("HGUSER", "tester <t@example.org>");
        return pb;
    }

    /** One hg run that waits until it ends. The output is standard output and error combined. */
    record Out(int rc, String out) {}

    static Out hg(Path cwd, String... args) throws IOException, InterruptedException {
        return run(env(new ProcessBuilder(hgCommand(args)), cwd), 120);
    }

    static Out hgWith(String bin, Path cwd, String... args) throws IOException, InterruptedException {
        return run(env(new ProcessBuilder(hgCommandWith(bin, args)), cwd), 120);
    }

    static Out run(ProcessBuilder pb, long seconds) throws IOException, InterruptedException {
        Process p = pb.start();
        byte[] o = p.getInputStream().readAllBytes();
        if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            p.waitFor();
        }
        return new Out(p.exitValue(), new String(o, StandardCharsets.UTF_8));
    }

    /** Background hg whose output goes to a file. */
    static Process hgBackground(Path cwd, Path log, String... args) throws IOException {
        return env(new ProcessBuilder(hgCommand(args)), cwd).redirectOutput(log.toFile()).start();
    }

    /** An hg hook command: creates a marker file and waits (up to 60 seconds) until the go file appears. */
    static String holdHook(Path script, Path mark, Path go) throws IOException {
        Files.writeString(script, "#!/bin/bash\ntouch \"$1\"\nfor i in $(seq 1 1200); do [ -e \"$2\" ] && exit 0; sleep 0.05; done\nexit 1\n");
        script.toFile().setExecutable(true);
        return script + " " + mark + " " + go;
    }

    static void await(Path file, long millis) throws InterruptedException {
        long end = System.nanoTime() + millis * 1_000_000L;
        while (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            if (System.nanoTime() > end) {
                throw new AssertionError("기다린 파일이 안 생김: " + file);
            }
            Thread.sleep(20);
        }
    }

    // ---- library JVM ----

    static List<String> javaCommand(Class<?> main, String... args) {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m",
                "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:-UsePerfData", "-Dfile.encoding=UTF-8",
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"),
                main.getName()));
        cmd.addAll(List.of(args));
        return cmd;
    }

    static Process javaBackground(Path log, Class<?> main, String... args) throws IOException {
        return new ProcessBuilder(javaCommand(main, args)).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    static Out java(Class<?> main, String... args) throws IOException, InterruptedException {
        return run(new ProcessBuilder(javaCommand(main, args)).redirectErrorStream(true), 120);
    }

    // ---- strace ----

    static List<String> straceCommand(Path log, int killAt, List<String> cmd) {
        List<String> c = new ArrayList<>(List.of("strace", "-f", "-qq", "-o", log.toString(), "-e", "trace=" + MUTATING));
        if (killAt > 0) {
            c.addAll(List.of("-e", "inject=" + MUTATING + ":signal=KILL:when=" + killAt));
        }
        c.addAll(cmd);
        return c;
    }

    /** Number of file-changing calls the command makes (the number of possible kill points). */
    static int countMutations(Path cwd, Path log, List<String> cmd) throws IOException, InterruptedException {
        Out o = run(env(new ProcessBuilder(straceCommand(log, 0, cmd)), cwd), 300);
        if (o.rc() != 0) {
            throw new AssertionError("세기 실행 실패 rc=" + o.rc() + "\n" + o.out());
        }
        return entries(log);
    }

    static int entries(Path log) throws IOException {
        int n = 0;
        try (Stream<String> s = Files.lines(log, StandardCharsets.ISO_8859_1)) {
            for (String l : (Iterable<String>) s::iterator) {
                int sp = l.indexOf(' ');
                if (sp > 0 && !l.contains("resumed>") && !l.contains("+++") && !l.contains("---") && l.indexOf('(') > sp) {
                    n++;
                }
            }
        }
        return n;
    }

    /** Kills at the N-th call and returns the exit status (137 if killed, otherwise the command's status). */
    static int killedAt(Path cwd, Path log, int n, List<String> cmd) throws IOException, InterruptedException {
        return run(env(new ProcessBuilder(straceCommand(log, n, cmd)), cwd), 300).rc();
    }

    // ---- repository shape ----

    static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path d = to.resolve(from.relativize(p).toString());
                if (Files.isSymbolicLink(p)) {
                    Files.createSymbolicLink(d, Files.readSymbolicLink(p));
                } else if (Files.isDirectory(p)) {
                    Files.createDirectories(d);
                } else {
                    Files.copy(p, d, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
    }

    /** Contents of regular files under {@code .hg} (relative path to bytes). A lock link is recorded separately as {@code @link target}. */
    static Map<String, byte[]> files(Path repoRoot) throws IOException {
        Map<String, byte[]> m = new TreeMap<>();
        Path hg = repoRoot.resolve(".hg");
        try (Stream<Path> s = Files.walk(hg)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = hg.relativize(p).toString();
                if (Files.isSymbolicLink(p)) {
                    m.put("@" + rel, Files.readSymbolicLink(p).toString().getBytes(StandardCharsets.UTF_8));
                } else if (Files.isRegularFile(p)) {
                    m.put(rel, Files.readAllBytes(p));
                }
            }
        }
        return m;
    }

    /** Files excluded from the comparison after a rollback: caches, locks, undo and its description, temporary files, the last message, the working copy dirstate, and backup copies that never reached a journal line (the allowed difference of A-46). */
    static boolean volatileFile(String rel) {
        return rel.startsWith("cache/") || rel.startsWith("wcache/") || rel.startsWith("@") || rel.equals("last-message.txt")
                || rel.startsWith("store/undo") || rel.startsWith("undo") || rel.equals("journal.desc") || rel.endsWith("~")
                || rel.endsWith(".bck") || rel.equals("dirstate");
    }

    /** Compares the {@code .hg} of two repositories (empty files and the order of fncache lines are ignored). Returns a description if they differ, null if equal. */
    static String diff(Map<String, byte[]> a, Map<String, byte[]> b) {
        return diff(a, b, false);
    }

    /** With {@code nodemap}, the nodemap docket and data files are not compared (an unused data file being left over is allowed, A-46, A-79). */
    static String diff(Map<String, byte[]> a, Map<String, byte[]> b, boolean nodemap) {
        StringBuilder sb = new StringBuilder();
        List<String> keys = new ArrayList<>(a.keySet());
        for (String k : b.keySet()) {
            if (!a.containsKey(k)) {
                keys.add(k);
            }
        }
        for (String k : keys) {
            if (volatileFile(k) || nodemap && (k.matches("store/00changelog-[0-9a-f]+\\.nd") || k.equals("store/00changelog.n"))) {
                continue;
            }
            byte[] x = a.get(k);
            byte[] y = b.get(k);
            if (x != null && x.length == 0) {
                x = null;
            }
            if (y != null && y.length == 0) {
                y = null;
            }
            if (x == null && y == null) {
                continue;
            }
            if (x == null || y == null) {
                sb.append(k).append(x == null ? " 없음/있음 " : " 있음/없음 ").append('\n');
                continue;
            }
            if (k.equals("store/fncache")) {
                if (!sortedLines(x).equals(sortedLines(y))) {
                    sb.append(k).append(" 줄이 다름\n");
                }
            } else if (!java.util.Arrays.equals(x, y)) {
                sb.append(k).append(" 내용이 다름 ").append(x.length).append('/').append(y.length).append('\n');
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static List<String> sortedLines(byte[] b) {
        List<String> l = new ArrayList<>(List.of(new String(b, StandardCharsets.ISO_8859_1).split("\n")));
        java.util.Collections.sort(l);
        return l;
    }

    // ---- work done on the library side ----

    static NodeId libCommit(Hg hg, NodeId parent, String path, String text, HgHooks hooks) throws Exception {
        var c = hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER)
                .setMessage(text).setDate(WHEN)
                .addChange(new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null));
        if (hooks != null) {
            c.setHooks(hooks);
        }
        return c.call().node();
    }

    /**
     * A transaction whose list-line rank is the reverse of the written order, like a parallel receive: appends to the existing {@code data/a.i}, creates a new {@code data/n.i} and closes
     * (going through {@code journal.ordered} at close).
     */
    static void reorderedCommit(Path repo) throws IOException {
        try (Transaction tx = Transaction.open(io.github.search5.hg4j.internal.store.RepoLayout.open(repo), "unbundle", List.of(), 0)) {
            long[] next = {10};
            tx.setLineOrder(() -> next[0]--);
            tx.append("data/a.i", new byte[] {1, 2, 3});
            tx.append("data/n.i", new byte[] {4});
            tx.setLineOrder(null);
            tx.commit();
        }
    }

    /**
     * Entry point of the other JVM. Modes:
     * {@code commit <repo> <file>}, {@code bookmark <repo> <name>} (moves it to tip), {@code phase <repo>} (makes tip secret),
     * {@code loop <repo> <prefix> <count>}, {@code lock <repo> <marker> <go>} (holds the store lock, creates the marker, releases and exits once go appears),
     * {@code lockhalt <repo> <marker>} (holds the store lock, creates the marker, then {@code halt}), {@code hold <repo> <marker> <go> <close|reject|halt>}
     * (stops just before closing the transaction), {@code rollback <repo>}, {@code recover <repo>},
     * {@code pull <repo> <source>}, {@code unbundle <repo> <file>}, {@code reorder <repo>}, {@code sshpush <repo> <version 01 bundle>}, {@code merge <repo> <p1> <p2>}, {@code squash <repo> <p1> <p2>}, {@code graft <repo> <dest> <source>}.
     */
    public static final class Child {
        private Child() {}

        public static void main(String[] a) throws Exception {
            Path repo = Path.of(a[1]);
            switch (a[0]) {
                case "commit" -> {
                    try (Hg hg = Hg.open(repo, options())) {
                        libCommit(hg, hg.tip().call(), a[2], a[2] + "\n", null);
                    }
                }
                case "merge" -> {
                    try (Hg hg = Hg.open(repo, options())) {
                        hg.merge().setP1(NodeId.fromHex(a[2])).setP2(NodeId.fromHex(a[3])).setUser(USER).setMessage("m").setDate(WHEN).call();
                    }
                }
                case "squash" -> {
                    try (Hg hg = Hg.open(repo, options())) {
                        hg.squash().setP1(NodeId.fromHex(a[2])).setP2(NodeId.fromHex(a[3])).setUser(USER).setMessage("s").setDate(WHEN).call();
                    }
                }
                case "graft" -> {
                    try (Hg hg = Hg.open(repo, options())) {
                        hg.graft().setDestination(NodeId.fromHex(a[2])).setSources(List.of(NodeId.fromHex(a[3]))).call();
                    }
                }
                case "bookmark" -> {
                    try (Hg hg = Hg.open(repo, options())) {
                        hg.bookmark().setName(a[2]).setTarget(hg.tip().call()).call();
                    }
                }
                case "phase" -> {
                    try (Hg hg = Hg.open(repo, options())) {
                        hg.phase().setRevisions(List.of(hg.tip().call())).setPhase(Phase.SECRET).setForce(true).call();
                    }
                }
                case "loop" -> {
                    int n = Integer.parseInt(a[3]);
                    try (Hg hg = Hg.open(repo, options())) {
                        for (int i = 0; i < n; i++) {
                            String name = a[2] + i;
                            libCommit(hg, hg.tip().call(), name, name + "\n", null);
                        }
                    }
                }
                case "lock" -> {
                    RepoLock l = RepoLock.acquire(repo.resolve(".hg/store/lock"), 0);
                    try {
                        Files.createFile(Path.of(a[2]));
                        long end = System.nanoTime() + 60_000_000_000L;
                        while (!Files.exists(Path.of(a[3])) && System.nanoTime() < end) {
                            Thread.sleep(20);
                        }
                    } finally {
                        l.close();
                    }
                }
                case "lockhalt" -> {
                    RepoLock.acquire(repo.resolve(".hg/store/lock"), 0);
                    Files.createFile(Path.of(a[2]));
                    Runtime.getRuntime().halt(9);
                }
                case "hold" -> {
                    Path mark = Path.of(a[2]);
                    Path go = Path.of(a[3]);
                    String mode = a[4];
                    HgHooks hooks = HgHooks.builder().onPreCommitChangeset(ctx -> {
                        try {
                            Files.createFile(mark);
                            if (mode.equals("halt")) {
                                Runtime.getRuntime().halt(7);
                            }
                            long end = System.nanoTime() + 60_000_000_000L;
                            while (!Files.exists(go) && System.nanoTime() < end) {
                                Thread.sleep(20);
                            }
                        } catch (IOException | InterruptedException e) {
                            return false;
                        }
                        return !mode.equals("reject");
                    }).build();
                    try (Hg hg = Hg.open(repo, options())) {
                        libCommit(hg, hg.tip().call(), "held.txt", "held\n", hooks);
                    } catch (io.github.search5.hg4j.errors.HgRejectedException e) {
                        System.exit(3);
                    }
                }
                case "rollback" -> {
                    try (Hg hg = Hg.open(repo, options())) {
                        hg.rollback().call();
                    }
                }
                case "pull" -> {
                    try (Hg hg = Hg.open(repo, localPullOptions())) {
                        hg.pull().setSource(a[2]).call();
                    }
                }
                case "unbundle" -> {
                    try (Hg hg = Hg.open(repo, options())) {
                        hg.unbundle().setSource(Path.of(a[2])).call();
                    }
                }
                case "sshpush" -> {
                    // the SSH server receiving an unbundle (force); the body is one bundle file as a single chunk
                    Path body = Path.of(a[2]);
                    try (Hg hg = Hg.open(repo, options()); java.io.InputStream file = Files.newInputStream(body)) {
                        java.util.function.Function<String, java.io.InputStream> text =
                                t -> new java.io.ByteArrayInputStream(t.getBytes(StandardCharsets.ISO_8859_1));
                        java.io.InputStream in = new java.io.SequenceInputStream(java.util.Collections.enumeration(List.of(
                                text.apply("unbundle\nheads 10\n666f726365" + Files.size(body) + "\n"), file, text.apply("0\n"))));
                        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                        java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
                        io.github.search5.hg4j.server.HgSshServer
                                .builder(hg, io.github.search5.hg4j.server.HgServerPolicy.defaults()).build().handle(in, out, err, false);
                        if (!out.toString(StandardCharsets.ISO_8859_1).startsWith("0\n0\n") || err.toString(StandardCharsets.UTF_8).contains("abort")) {
                            System.out.println(out + " " + err);
                            System.exit(4);
                        }
                    }
                }
                case "reorder" -> reorderedCommit(repo);
                case "recover" -> {
                    try (Hg hg = Hg.open(repo, options())) {
                        hg.recover().call();
                    }
                }
                default -> throw new IllegalArgumentException(a[0]);
            }
            System.exit(0);
        }
    }
}
