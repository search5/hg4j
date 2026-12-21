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
package apiusage;

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.model.BookmarkInfo;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.PathEntry;
import io.github.search5.hg4j.model.TagInfo;
import io.github.search5.hg4j.model.TreeEntry;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** Flows 2-4: name resolution, tags, bookmarks, branches, changeset queries and paging, directory listing, and file reads. */
public final class JFlow02Read {
    private JFlow02Read() {}

    /** Name resolution: returns {@code null} when nothing matches and throws when the name is ambiguous. */
    static @Nullable NodeId resolve(Hg hg, String spec) throws HgException {
        if (spec.startsWith("refs/heads/")) {
            String n = spec.substring("refs/heads/".length());
            for (BookmarkInfo b : hg.bookmarks().call()) {
                if (b.name().equals(n)) return b.node();
            }
            return null;
        }
        if (spec.startsWith("refs/tags/")) {
            List<TagInfo> t = hg.tags().setName(spec.substring("refs/tags/".length())).call();
            return t.size() == 1 ? t.get(0).node() : null;
        }
        try {
            return hg.resolve().setName(spec).call();
        } catch (HgLookupException e) {
            if (e.kind() == HgErrorKind.UNKNOWN) return null;
            throw e;
        }
    }

    static @Nullable NodeId byHexPrefix(Hg hg, String sha) throws HgException {
        try {
            return hg.resolve().setHexPrefixOnly(sha).call();
        } catch (HgLookupException e) {
            return switch (e.kind()) {
                case UNKNOWN, AMBIGUOUS -> null;
                default -> throw e;
            };
        }
    }

    static Map<String, String> tags(Hg hg) throws HgException {
        Map<String, String> out = new LinkedHashMap<>();
        for (TagInfo t : hg.tags().call()) {
            if (!t.name().equals("tip")) out.put(t.name(), t.node().toHex());
        }
        return out;
    }

    static List<String> bookmarks(Hg hg) throws HgException {
        try (Hg s = hg.includingSecret()) {
            return s.bookmarks().call().stream().map(b -> b.name() + "=" + b.node()).toList();
        }
    }

    static @Nullable NodeId defaultTip(Hg hg) throws HgException {
        var heads = hg.branches().setBranch(new BranchName("default")).call();
        return heads.isEmpty() ? null : heads.get(0).node();
    }

    static void changeset(Hg hg, NodeId n) throws HgException {
        Changeset c = hg.changesets().addNode(n).call().get(n);
        if (c == null) return;
        System.out.println(c.user().text() + " " + c.date().toEpochSecond() + " " + c.files() + " "
                + c.description() + " " + c.branch().value() + " " + c.extra() + " " + c.parent1()
                + " " + c.parent2().isZero() + " " + c.tzSeconds());
    }

    static Map<NodeId, Changeset> many(Hg hg, List<NodeId> ids) throws HgException {
        return hg.changesets().setNodes(ids).call();
    }

    static List<Changeset> page(Hg hg, NodeId start, String path, int page, int size) throws HgException {
        try (HgCursor<Changeset> cur = hg.log().setStart(start).setPath(path)
                .setSkip((long) page * size).setMaxCount(size).call()) {
            return cur.toBoundedList(size);
        }
    }

    static @Nullable Changeset lastChange(Hg hg, NodeId node, String file) throws HgException {
        try (HgCursor<Changeset> cur = hg.log().setStart(node).setPath(file).setMaxCount(1).call()) {
            var it = cur.iterator();
            return it.hasNext() ? it.next() : null;
        }
    }

    static List<Changeset> range(Hg hg, NodeId newer, List<NodeId> old, int max) throws HgException {
        try (var cur = hg.range().setInclude(newer).setExclude(old).call()) {
            return cur.toBoundedList(max);
        }
    }

    static boolean ancestor(Hg hg, NodeId a, NodeId d) throws HgException {
        return hg.ancestry().setAncestor(a).setDescendant(d).call();
    }

    static void folder(Hg hg, NodeId node, String dir) throws HgException {
        try (var cur = hg.tree().setRevision(node).setFolder(dir).setDepth(1).setIncludeLastChange(true).call()) {
            for (TreeEntry e : cur) {
                String kind = switch (e) {
                    case TreeEntry.File f -> "file " + f.size() + " " + f.kind();
                    case TreeEntry.Folder d -> "dir";
                };
                System.out.println(e.name() + " " + e.lastChange() + " " + kind);
            }
        }
    }

    static String pathKind(Hg hg, NodeId node, String p) throws HgException {
        PathEntry e = hg.manifest().setRevision(node).setPath(p).findOne();
        return switch (e) {
            case PathEntry.File f -> "file " + f.entry().kind();
            case PathEntry.Folder d -> "folder " + d.path();
            case null -> "none";
        };
    }

    static byte @Nullable [] readme(Hg hg, NodeId head, Set<String> candidates) throws HgException {
        TreeEntry.File found = null;
        try (var cur = hg.tree().setRevision(head).setDepth(1).call()) {
            for (TreeEntry e : cur) {
                if (e instanceof TreeEntry.File f && candidates.contains(f.name())) {
                    found = f;
                    break;
                }
            }
        }
        return found == null ? null : hg.cat().setRevision(head).setPath(found.path()).call();
    }

    static void file(Hg hg, NodeId node, String p) throws HgException, IOException {
        long size = hg.cat().setRevision(node).setPath(p).size();
        byte[] head = hg.cat().setRevision(node).setPath(p).readHead(65536);
        boolean binary = false;
        for (byte b : head) if (b == 0) { binary = true; break; }
        if (!binary && size < 1_000_000) {
            System.out.println(new String(hg.cat().setRevision(node).setPath(p).call()));
        }
        try (InputStream in = hg.cat().setRevision(new RevisionSelector.Node(node)).setPath(p).openStream()) {
            in.read();
        }
    }

    static List<String> lfsMissing(Hg hg, NodeId node, String p) throws HgException {
        List<String> oids = new ArrayList<>();
        try {
            hg.cat().setRevision(node).setPath(p).call();
        } catch (HgLookupException e) {
            if (e.kind() != HgErrorKind.LFS_MISSING) throw e;
            e.missingObjects().forEach(o -> oids.add(o.oid()));
        }
        return oids;
    }
}
