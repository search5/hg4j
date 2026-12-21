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
package io.github.search5.hg4j.internal.push;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import vectors.Json;

/**
 * Replay adapter for the S07 reference vectors (test only). It converts a recorded step (wire command, arguments and body)
 * into a push-semantics request for {@link PushReceiver}, then compares the response and the repository state with what a real
 * hg recorded, using the judging rules of spec section 18.
 */
final class S07Replay {
    static final String HG = "/usr/bin/hg";
    static final HexFormat HEX = HexFormat.of();

    private S07Replay() {}

    record Run(int rc, String out) {}

    static Run hg(Path home, List<String> args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "hg", HG, "--config",
                "storage.revlog.persistent-nodemap.slow-path=allow"));
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(home.toFile());
        pb.environment().clear();
        pb.environment().putAll(Map.of("PATH", "/usr/bin:/bin", "HGRCPATH", "", "HGPLAIN", "1", "HGUSER", "t", "TZ", "UTC",
                "LC_ALL", "C.UTF-8", "HOME", home.toString()));
        pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        pb.redirectErrorStream(false);
        Process p = pb.start();
        byte[] out = p.getInputStream().readAllBytes();
        p.getErrorStream().readAllBytes();
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
        }
        return new Run(p.exitValue(), new String(out, StandardCharsets.UTF_8));
    }

    static List<String> hgR(Path repo, String... more) {
        List<String> a = new ArrayList<>(List.of("-R", repo.toString()));
        a.addAll(Arrays.asList(more));
        return a;
    }

    private static String read(Path p) throws IOException {
        return Files.exists(p) ? new String(Files.readAllBytes(p), StandardCharsets.UTF_8) : null;
    }

    private static List<String> walk(Path top) throws IOException {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(top)) {
            return out;
        }
        try (Stream<Path> s = Files.walk(top)) {
            s.filter(f -> Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)).forEach(f -> out.add(top.relativize(f).toString()));
        }
        out.sort(null);
        return out;
    }

    /** Logical state of the server repository; physical file layout and storage choices are deliberately ignored. */
    static Map<String, Object> state(Path repo) throws IOException, InterruptedException {
        Path dot = repo.resolve(".hg");
        Path home = repo.getParent();
        Run log = hg(home, hgR(repo, "log", "--hidden", "-r", "sort(all(), node)", "-T",
                "{node} {phase} {p1node} {p2node} {if(obsolete, \"obsolete\", \"-\")}\n"));
        String marks = read(dot.resolve("store/bookmarks"));
        if (marks == null) {
            marks = read(dot.resolve("bookmarks"));
        }
        TreeSet<String> req = new TreeSet<>();
        for (String f : new String[] {"requires", "store/requires"}) {
            String t = read(dot.resolve(f));
            if (t != null) {
                for (String w : t.trim().split("\\s+")) {
                    if (!w.isEmpty()) {
                        req.add(w);
                    }
                }
            }
        }
        req.remove("persistent-nodemap");
        Run verify = hg(home, hgR(repo, "verify", "-q"));
        Run obs = hg(home, hgR(repo, "debugobsolete"));
        List<String> outside = new ArrayList<>();
        String base = repo.getFileName().toString();
        for (String p : walk(home)) {
            if (!p.startsWith(base + "/.hg/")) {
                outside.add(p);
            }
        }
        List<String> large = new ArrayList<>();
        for (String p : walk(dot.resolve("largefiles"))) {
            if (!p.equals("dirstate")) {
                large.add(p);
            }
        }
        Map<String, Object> st = new TreeMap<>();
        st.put("log", log.rc() == 0 ? lines(log.out()) : List.of("unreadable"));
        List<String> bm = marks == null ? new ArrayList<>() : lines(marks);
        bm.sort(null);
        st.put("bookmarks", bm);
        List<String> om = lines(obs.out());
        om.sort(null);
        st.put("obsmarkers", om);
        st.put("requires", new ArrayList<>(req));
        st.put("verify", verify.rc() == 0);
        st.put("journal", Files.exists(dot.resolve("store/journal")));
        st.put("largefiles", large);
        st.put("outside", outside);
        return st;
    }

    private static List<String> lines(String t) {
        List<String> l = new ArrayList<>();
        for (String s : t.split("\n", -1)) {
            if (!s.isEmpty()) {
                l.add(s);
            }
        }
        return l;
    }

    // ------------------------------------------------------------------ responses

    /** A response reduced to comparable values: its kind, its raw body bytes and whether it was a rejection. */
    record Got(String kind, byte[] data, boolean rejected) {}

    static Got call(PushReceiver r, Map<String, Object> step) throws IOException {
        String cmd = Json.str(step.get("cmd"));
        Map<String, String> args = new LinkedHashMap<>();
        for (Object a : Json.list(step.get("args"))) {
            List<Object> kv = Json.list(a);
            args.put(Json.str(kv.get(0)), Json.str(kv.get(1)));
        }
        PushResponse resp;
        if (cmd.equals("unbundle")) {
            byte[] body = Base64.getDecoder().decode(Json.str(step.get("body")));
            UnbundleRequest rq = new UnbundleRequest(new ByteArrayInputStream(body));
            if (args.containsKey("heads")) {
                rq.headsArg(text(args.get("heads")));
            }
            resp = r.unbundle(rq);
        } else if (cmd.equals("pushkey")) {
            resp = r.pushkey(new PushkeyRequest(text(args.get("namespace")), HEX.parseHex(args.get("key")), text(args.get("old")),
                    text(args.get("new"))));
        } else if (cmd.equals("putlfile")) {
            byte[] body = Base64.getDecoder().decode(Json.str(step.get("body")));
            resp = r.putlfile(text(args.get("sha")), new ByteArrayInputStream(body));
        } else {
            return new Got("unsupported", new byte[0], true);
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        resp.writeTo(o);
        String kind = switch (resp.kind()) {
            case BUNDLE2 -> "rawstream";
            case PUSH -> "push";
            case FAIL -> "fail";
            case ERR -> "err";
            case TEXT -> "text";
        };
        return new Got(kind, o.toByteArray(), resp.rejected());
    }

    private static String text(String hex) {
        return new String(HEX.parseHex(hex), StandardCharsets.UTF_8);
    }

    record Part(String kind, boolean mandatory, TreeMap<String, String> params, byte[] body) {}

    static List<Part> parseBundle2(byte[] data) {
        ByteBuffer b = ByteBuffer.wrap(data);
        b.position(4);
        int n = b.getInt();
        b.position(b.position() + n);
        List<Part> parts = new ArrayList<>();
        while (true) {
            int hl = b.getInt();
            if (hl == 0) {
                return parts;
            }
            byte[] h = new byte[hl];
            b.get(h);
            int tl = h[0] & 0xff;
            String type = new String(h, 1, tl, StandardCharsets.ISO_8859_1);
            int j = 1 + tl + 4;
            int nm = h[j] & 0xff;
            int na = h[j + 1] & 0xff;
            j += 2;
            int[][] sizes = new int[nm + na][2];
            for (int k = 0; k < nm + na; k++) {
                sizes[k][0] = h[j + 2 * k] & 0xff;
                sizes[k][1] = h[j + 2 * k + 1] & 0xff;
            }
            j += 2 * (nm + na);
            TreeMap<String, String> params = new TreeMap<>();
            for (int k = 0; k < nm + na; k++) {
                String key = new String(h, j, sizes[k][0], StandardCharsets.ISO_8859_1);
                String val = new String(h, j + sizes[k][0], sizes[k][1], StandardCharsets.UTF_8);
                params.put(key, val);
                j += sizes[k][0] + sizes[k][1];
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            while (true) {
                int ln = b.getInt();
                if (ln == 0) {
                    break;
                }
                if (ln < 0) {
                    throw new IllegalStateException("interrupt in reply");
                }
                byte[] c = new byte[ln];
                b.get(c);
                body.writeBytes(c);
            }
            parts.add(new Part(type.toLowerCase(java.util.Locale.ROOT), !type.equals(type.toLowerCase(java.util.Locale.ROOT)), params,
                    body.toByteArray()));
        }
    }

    private static final Pattern HELD = Pattern.compile("held by process '\\d+' on host '[^']*'");
    private static final Pattern GOT = Pattern.compile("got lock after \\d+ seconds");

    static String tidy(String text, Path repo) {
        String t = text.replace(repo.toString(), "$REPO");
        t = HELD.matcher(t).replaceAll("held by process 'PID' on host 'HOST'");
        return GOT.matcher(t).replaceAll("got lock after N seconds");
    }

    /** A response normalized for comparison: parts, relayed output, return value, text and whether it is valid. */
    record Canon(List<List<Object>> parts, String output, String ret, String text, boolean valid) {}

    static Canon canon(String kind, byte[] data, Path repo) {
        String s = new String(data, StandardCharsets.UTF_8);
        if (kind.equals("rawstream") && data.length >= 4 && new String(data, 0, 4, StandardCharsets.ISO_8859_1).equals("HG20")) {
            List<List<Object>> parts = new ArrayList<>();
            StringBuilder out = new StringBuilder();
            for (Part p : parseBundle2(data)) {
                if (p.kind().equals("output")) {
                    out.append(new String(p.body(), StandardCharsets.UTF_8));
                    continue;
                }
                List<List<String>> ps = new ArrayList<>();
                p.params().forEach((k, v) -> ps.add(List.of(k, tidy(v, repo))));
                parts.add(List.of(p.kind(), p.mandatory() ? "M" : "A", ps, HEX.formatHex(p.body())));
            }
            return new Canon(parts, tidy(out.toString(), repo), null, null, true);
        }
        if (kind.equals("push")) {
            int i = s.indexOf('\n');
            return new Canon(null, tidy(i < 0 ? "" : s.substring(i + 1), repo), i < 0 ? s : s.substring(0, i), null, true);
        }
        if (kind.equals("fail") || kind.equals("unknown")) {
            return new Canon(null, "", null, null, true);
        }
        return new Canon(null, "", null, tidy(s, repo), true);
    }

    static boolean isRejected(String kind, Canon c, String cmd) {
        if (kind.equals("fail") || kind.equals("err") || kind.equals("unknown")) {
            return true;
        }
        if (kind.equals("push")) {
            return cmd.equals("unbundle") ? c.ret().equals("0") : !c.ret().equals("0");
        }
        if (kind.equals("text")) {
            return c.text().startsWith("0");
        }
        if (c.parts() == null) {
            return false;
        }
        return c.parts().stream().anyMatch(p -> ((String) p.get(0)).startsWith("error:"));
    }

    /** Converts the expectation recorded in a reference step into a {@code Canon}. */
    @SuppressWarnings("unchecked")
    static Canon wanted(Map<String, Object> step, Path repo) {
        String kind = Json.str(step.get("kind"));
        Map<String, Object> reply = Json.map(step.get("reply"));
        switch (kind) {
            case "rawstream" -> {
                List<List<Object>> parts = new ArrayList<>();
                for (Object po : Json.list(reply.get("parts"))) {
                    List<Object> p = Json.list(po);
                    List<List<String>> ps = new ArrayList<>();
                    for (Object kvo : Json.list(p.get(2))) {
                        List<Object> kv = Json.list(kvo);
                        ps.add(List.of(Json.str(kv.get(0)), Json.str(kv.get(1))));
                    }
                    ps.sort((a, b) -> a.get(0).compareTo(b.get(0)));
                    parts.add(List.of(Json.str(p.get(0)), Json.str(p.get(1)), ps, Json.str(p.get(3))));
                }
                return new Canon(parts, Json.str(reply.get("output")), null, null, true);
            }
            case "push" -> {
                return new Canon(null, Json.str(reply.get("output")), Json.str(reply.get("ret")), null, true);
            }
            case "fail", "unknown" -> {
                return new Canon(null, "", null, null, true);
            }
            default -> {
                return new Canon(null, "", null, Json.str(reply.get("text")), true);
            }
        }
    }

    static String stateDiff(Map<String, Object> want, Map<String, Object> got, String... keys) {
        for (String k : keys) {
            Object w = want.get(k);
            Object g = got.get(k);
            if (w == null && g instanceof List<?> l && l.isEmpty() || java.util.Objects.equals(w, g)) {
                continue;
            }
            return "state." + k + ": want " + cut(w) + " got " + cut(g);
        }
        return "";
    }

    static final String[] STATE_KEYS = {"log", "bookmarks", "obsmarkers", "requires", "verify", "journal", "largefiles", "outside"};

    static String cut(Object o) {
        String s = String.valueOf(o).replace("\n", "\\n");
        return s.length() > 500 ? s.substring(0, 500) : s;
    }

    static OpenRepo open(Path repo) throws IOException {
        return OpenRepo.open(repo, HgEnvironment.builder().build());
    }

    /** Opens the repository in an environment that uses the limits chosen by the caller. */
    static OpenRepo open(Path repo, io.github.search5.hg4j.HgLimits limits) throws IOException {
        return OpenRepo.open(repo, HgEnvironment.builder().limits(limits).build());
    }
}
