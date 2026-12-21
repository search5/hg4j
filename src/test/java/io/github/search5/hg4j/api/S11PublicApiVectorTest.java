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

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.model.BookmarkInfo;
import io.github.search5.hg4j.model.BranchHead;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.CopySource;
import io.github.search5.hg4j.model.FileStatus;
import io.github.search5.hg4j.model.ManifestEntry;
import io.github.search5.hg4j.model.TagInfo;
import io.github.search5.hg4j.model.TreeEntry;
import io.github.search5.hg4j.query.TagVisibility;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/** Replays the S11 expected answers through the public API ({@code Hg.open} and the read commands), checking the wiring and the mapping of error kinds. */
class S11PublicApiVectorTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final Map<String, Hg> HANDLES = new HashMap<>();

    private interface Handler {
        List<String> answer(Hg hg, List<?> a) throws Exception;
    }

    private static Hg hg(String repo, boolean secret) throws Exception {
        Path master = Vectors.bundle("S11", "repos.tar.xz").master();
        String key = repo + (secret ? "+s" : "");
        Hg h = HANDLES.get(key);
        if (h == null) {
            Hg base = HANDLES.get(repo);
            if (base == null) {
                base = Hg.open(master.resolve(repo));
                HANDLES.put(repo, base);
            }
            h = secret ? base.includingSecret() : base;
            HANDLES.put(key, h);
        }
        return h;
    }

    @AfterAll
    static void closeAll() {
        for (Map.Entry<String, Hg> e : HANDLES.entrySet()) {
            if (!e.getKey().endsWith("+s")) {
                e.getValue().close();
            }
        }
        HANDLES.clear();
    }

    private static String hx(String s) {
        return HEX.formatHex(s.getBytes(StandardCharsets.UTF_8));
    }

    private static NodeId resolved(Hg hg, Object text) throws Exception {
        return hg.resolve().setName((String) text).call();
    }

    private static RevisionSelector any(Object text) {
        return new RevisionSelector.Any((String) text);
    }

    private static List<String> failure(HgException e, String op) {
        String kind = switch (e.kind()) {
            case NOT_A_FOLDER -> "notdir";
            case UNKNOWN -> List.of("entry", "tree", "copysource").contains(op) ? "notfound" : "unknown";
            default -> e.kind().name().toLowerCase(Locale.ROOT);
        };
        return List.of("err", kind);
    }

    private void run(List<String> ops, Handler h) throws Exception {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map<String, Object> row : Vectors.jsonl("S11", "expected.jsonl.xz")) {
            String op = (String) row.get("k");
            if (!ops.contains(op) || "big".equals(row.get("repo"))) {
                continue;
            }
            total++;
            boolean secret = row.get("s") != null && ((Number) row.get("s")).intValue() == 1;
            List<String> got;
            try {
                got = h.answer(hg((String) row.get("repo"), secret), (List<?>) row.get("a"));
            } catch (HgException e) {
                got = failure(e, op);
            } catch (io.github.search5.hg4j.errors.HgCursorException e) {
                got = failure(e.failure(), op);
            }
            List<?> want = (List<?>) row.get("x");
            boolean ok;
            if ("err".equals(want.get(0))) {
                boolean flexible = row.get("d") != null;
                boolean dec = row.get("dec") != null;
                ok = got.size() >= 2 && got.get(0).equals("err") && got.get(1).equals(want.get(1))
                        || (op.equals("cat") || op.equals("manifest")) && got.get(0).equals("err")
                        || flexible && !dec && got.get(0).equals("err")
                                && (got.get(1).equals("hidden") || got.get(1).equals("unknown"));
            } else {
                ok = got.equals(want.stream().map(String::valueOf).toList())
                        || want.size() == 2 && "".equals(want.get(1)) && got.equals(List.of("ok"));
            }
            if (!ok) {
                String g = got.toString();
                String w = row.get("x").toString();
                failures.add(op + " " + row.get("repo") + " " + row.get("a") + (secret ? " +secret" : "") + " got "
                        + g.substring(0, Math.min(200, g.length())) + " want " + w.substring(0, Math.min(200, w.length())));
            }
        }
        assertThat(total).isGreaterThan(0);
        assertThat(failures).as("failed %d of %d, first: %s", failures.size(), total, failures.stream().limit(4).toList())
                .isEmpty();
    }

    private static List<String> ok(String v) {
        return List.of("ok", v);
    }

    @Test
    void tip() throws Exception {
        run(List.of("tip"), (hg, a) -> ok(hg.tip().call().toHex()));
    }

    @Test
    void resolveAndPrefix() throws Exception {
        run(List.of("resolve"), (hg, a) -> ok(hg.resolve().setName((String) a.get(0)).call().toHex()));
        run(List.of("prefix"), (hg, a) -> ok(hg.resolve().setHexPrefixOnly((String) a.get(0)).call().toHex()));
    }

    @Test
    void bookmarks() throws Exception {
        run(List.of("bookmarks"), (hg, a) -> ok(hg.bookmarks().call().stream()
                .map((BookmarkInfo b) -> hx(b.name()) + ":" + b.node().toHex()).collect(Collectors.joining(","))));
    }

    @Test
    void tags() throws Exception {
        run(List.of("tags"), (hg, a) -> ok(hg.tags().call().stream()
                .map((TagInfo t) -> hx(t.name()) + ":" + t.node().toHex() + ":" + (t.local() ? 1 : 0))
                .collect(Collectors.joining(","))));
        run(List.of("tagvis"), (hg, a) -> ok(hg.tags().call().stream()
                .map((TagInfo t) -> hx(t.name()) + ":" + t.node().toHex() + ":" + (t.local() ? 1 : 0) + ":"
                        + (t.visibility() == TagVisibility.PRIVATE ? "priv" : "pub"))
                .collect(Collectors.joining(","))));
        run(List.of("tagof"), (hg, a) -> {
            List<TagInfo> l = hg.tags().setName((String) a.get(0)).call();
            TagInfo t = l.get(0);
            return List.of("ok", t.node().toHex(), t.local() ? "1" : "0",
                    t.visibility() == TagVisibility.PRIVATE ? "priv" : "pub");
        });
    }

    @Test
    void branchesAndHeads() throws Exception {
        run(List.of("branches"), (hg, a) -> ok(hg.branches().setIncludeClosed(((Number) a.get(0)).intValue() == 1).call().stream()
                .map((BranchHead b) -> hx(b.branch().value()) + ":" + b.node().toHex() + ":"
                        + b.state().name().toLowerCase(Locale.ROOT)).collect(Collectors.joining(","))));
        run(List.of("heads"), (hg, a) -> ok(hg.branches().setBranch(new BranchName((String) a.get(0)))
                .setIncludeClosed(((Number) a.get(1)).intValue() == 1).call().stream()
                .map((BranchHead b) -> b.node().toHex()).collect(Collectors.joining(","))));
    }

    @Test
    void cat() throws Exception {
        run(List.of("cat"), (hg, a) -> {
            byte[] c = hg.cat().setRevision(any(a.get(0))).setPath((String) a.get(1)).call();
            return List.of("ok", HEX.formatHex(MessageDigest.getInstance("SHA-1").digest(c)), String.valueOf(c.length));
        });
    }

    @Test
    void manifestAndTree() throws Exception {
        run(List.of("manifest"), (hg, a) -> {
            try (HgCursor<ManifestEntry> c = hg.manifest().setRevision(any(a.get(0))).call()) {
                List<String> out = new ArrayList<>();
                for (ManifestEntry e : c) {
                    String flag = switch (e.kind()) {
                        case EXECUTABLE -> "x";
                        case SYMLINK -> "l";
                        default -> "";
                    };
                    out.add(HEX.formatHex(e.rawPath().bytes()) + ":" + e.fileNode().toHex() + ":" + flag);
                }
                return ok(String.join(",", out));
            }
        });
        run(List.of("tree"), (hg, a) -> {
            TreeCommand cmd = hg.tree().setRevision(any(a.get(0))).setFolder((String) a.get(1)).setIncludeSize(true);
            int depth = ((Number) a.get(2)).intValue();
            if (depth == 0) {
                cmd.setUnlimitedDepth();
            } else {
                cmd.setDepth(depth);
            }
            cmd.setAfterKey((String) a.get(3));
            if (((Number) a.get(4)).intValue() > 0) {
                cmd.setMaxEntries(((Number) a.get(4)).intValue());
            }
            try (HgCursor<TreeEntry> c = cmd.call()) {
                List<String> out = new ArrayList<>();
                for (TreeEntry e : c) {
                    if (e instanceof TreeEntry.Folder f) {
                        out.add(HEX.formatHex(f.rawPath().bytes()) + "2f:d:");
                    } else if (e instanceof TreeEntry.File f) {
                        String k = switch (f.kind()) {
                            case EXECUTABLE -> "x";
                            case SYMLINK -> "l";
                            default -> "f";
                        };
                        out.add(HEX.formatHex(f.rawPath().bytes()) + ":" + k + ":" + f.size());
                    }
                }
                return ok(String.join(",", out));
            }
        });
    }

    @Test
    void history() throws Exception {
        run(List.of("log"), (hg, a) -> {
            LogCommand cmd = hg.log().setStart(resolved(hg, a.get(0))).setFollow(((Number) a.get(2)).intValue() == 1)
                    .setSkip(((Number) a.get(3)).longValue());
            if (!((String) a.get(1)).isEmpty()) {
                cmd.setPath((String) a.get(1));
            }
            if (((Number) a.get(4)).intValue() >= 0) {
                cmd.setMaxCount(((Number) a.get(4)).intValue());
            }
            try (HgCursor<Changeset> c = cmd.call()) {
                List<String> out = new ArrayList<>();
                for (Changeset cs : c) {
                    out.add(cs.node().toHex());
                }
                return ok(String.join(",", out));
            }
        });
        run(List.of("rng"), (hg, a) -> {
            try (HgCursor<Changeset> c = hg.range().setInclude(resolved(hg, a.get(1))).setExclude(resolved(hg, a.get(0))).call()) {
                List<String> out = new ArrayList<>();
                for (Changeset cs : c) {
                    out.add(cs.node().toHex());
                }
                return ok(String.join(",", out));
            }
        });
        run(List.of("status"), (hg, a) -> {
            try (HgCursor<FileStatus> c = hg.status().setFrom(resolved(hg, a.get(0))).setTo(resolved(hg, a.get(1))).call()) {
                List<String> out = new ArrayList<>();
                for (FileStatus s : c) {
                    char k = switch (s.status()) {
                        case ADDED -> 'A';
                        case MODIFIED -> 'M';
                        case REMOVED -> 'R';
                    };
                    out.add(k + ":" + HEX.formatHex(s.rawPath().bytes()) + ":"
                            + (s.rawCopySource() == null ? "" : HEX.formatHex(s.rawCopySource().bytes())));
                }
                return ok(String.join(",", out));
            }
        });
    }

    @Test
    void changesetAndCopySource() throws Exception {
        run(List.of("info"), (hg, a) -> {
            NodeId n = resolved(hg, a.get(0));
            Map<NodeId, Changeset> m = hg.changesets().addNode(n).setIncludeRaw(true).call();
            Changeset c = m.get(n);
            if (c == null) {
                return List.of("err", "unknown");
            }
            return List.of("ok", c.parent1().toHex(), c.parent2().toHex(), HEX.formatHex(c.raw().user()),
                    String.valueOf(c.date().toEpochSecond()), String.valueOf(c.tzSeconds()),
                    c.raw().files().stream().map(p -> HEX.formatHex(p.bytes())).collect(Collectors.joining(",")),
                    HEX.formatHex(c.raw().description()), hx(c.branch().value()), c.phase().name().toLowerCase(Locale.ROOT));
        });
        run(List.of("copysource"), (hg, a) -> {
            CopySource c = hg.copySource().setRevision(any(a.get(0))).setPath((String) a.get(1)).call();
            return List.of("ok", c == null ? "none" : HEX.formatHex(c.rawPath().bytes()) + ":" + c.fileNode().toHex());
        });
    }
}
