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
 * 두 프로세스 시험(V05)의 도구: 실제 hg 를 백그라운드로 띄우고(메모리 4GB 제한), 다른 JVM 에서 라이브러리 작업을 돌리고,
 * {@code strace} 로 N 번째 파일 변경 시스템 호출에서 프로세스를 SIGKILL 로 죽인다(전원 손실 모사).
 */
final class ProcSupport {
    static final String HG = "/usr/bin/hg";
    static final String RUST = System.getProperty("user.home") + "/.cache/hg4j/hg-rust-7.2.4/bin/hg";
    /** 저장소를 바꾸는 시스템 호출들(쓰기, 이름 바꾸기, 지우기, 자르기, 링크, 폴더). strace 의 N 번째 일치에서 죽인다. */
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

    /** 로컬 원본 pull 을 허락한 {@link #options()}. */
    static OpenOptions localPullOptions() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build())
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    // ---- 실제 hg 프로세스 ----

    /** hg 명령 줄(ulimit 후 exec; 시작한 프로세스의 pid 가 곧 hg 의 pid). */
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

    /** 끝날 때까지 기다리는 hg 한 번 실행. 출력은 표준 출력과 오류의 합. */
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

    /** 출력을 파일로 보내는 백그라운드 hg. */
    static Process hgBackground(Path cwd, Path log, String... args) throws IOException {
        return env(new ProcessBuilder(hgCommand(args)), cwd).redirectOutput(log.toFile()).start();
    }

    /** hg 의 훅 명령: 표지 파일을 만들고 go 파일이 생길 때까지(최대 60초) 기다린다. */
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

    // ---- 라이브러리 JVM ----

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

    /** 명령이 일으키는 파일 변경 호출의 수(죽일 수 있는 지점의 수). */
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

    /** N 번째 호출에서 죽이고 종료 상태를 돌려준다(죽었으면 137, 못 죽었으면 명령의 상태). */
    static int killedAt(Path cwd, Path log, int n, List<String> cmd) throws IOException, InterruptedException {
        return run(env(new ProcessBuilder(straceCommand(log, n, cmd)), cwd), 300).rc();
    }

    // ---- 저장소 모양 ----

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

    /** {@code .hg} 아래 일반 파일의 내용(상대 경로 -> 바이트). 잠금 링크는 {@code @링크 대상} 으로 따로 적는다. */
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

    /** 되돌린 뒤 비교에서 빼는 파일: 캐시, 잠금, undo 와 설명, 임시 파일, 마지막 메시지, 작업 사본의 dirstate, journal 줄에 못 오른 백업 사본(A-46 의 허용 차이). */
    static boolean volatileFile(String rel) {
        return rel.startsWith("cache/") || rel.startsWith("wcache/") || rel.startsWith("@") || rel.equals("last-message.txt")
                || rel.startsWith("store/undo") || rel.startsWith("undo") || rel.equals("journal.desc") || rel.endsWith("~")
                || rel.endsWith(".bck") || rel.equals("dirstate");
    }

    /** 두 저장소의 {@code .hg} 를 비교한다(빈 파일과 fncache 줄 순서는 무시). 다르면 설명, 같으면 null. */
    static String diff(Map<String, byte[]> a, Map<String, byte[]> b) {
        return diff(a, b, false);
    }

    /** {@code nodemap} 면 nodemap 도킷과 데이터 파일은 비교하지 않는다(쓰이지 않은 데이터 파일이 남는 것은 허용, A-46, A-79). */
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

    // ---- 라이브러리 쪽 일 ----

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
     * 나란히 받기처럼 목록 줄의 순위가 적은 순서와 반대인 트랜잭션: 있던 {@code data/a.i} 에 덧붙이고 새 {@code data/n.i} 를 만든 뒤 닫는다
     * (닫을 때 {@code journal.ordered} 를 거친다).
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
     * 다른 JVM 의 진입점. 방식:
     * {@code commit <저장소> <파일>}, {@code bookmark <저장소> <이름>}(tip 으로 옮김), {@code phase <저장소>}(tip 을 secret 으로),
     * {@code loop <저장소> <접두> <개수>}, {@code lock <저장소> <표지> <go>}(store 잠금을 쥐고 표지를 만든 뒤 go 가 생기면 놓고 끝),
     * {@code lockhalt <저장소> <표지>}(store 잠금을 쥐고 표지를 만든 뒤 {@code halt}), {@code hold <저장소> <표지> <go> <close|reject|halt>}
     * (트랜잭션을 닫기 직전에 멈춘다), {@code rollback <저장소>}, {@code recover <저장소>},
     * {@code pull <저장소> <원본>}, {@code unbundle <저장소> <파일>}, {@code reorder <저장소>}, {@code sshpush <저장소> <판 01 bundle>}, {@code merge <저장소> <p1> <p2>}, {@code squash <저장소> <p1> <p2>}, {@code graft <저장소> <대상> <원본>}.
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
                    // SSH 서버의 unbundle 받기(force); 몸통은 bundle 파일 하나를 한 조각으로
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
