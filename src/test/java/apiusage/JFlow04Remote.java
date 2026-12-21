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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.api.PullCommand;
import io.github.search5.hg4j.errors.HgAuthException;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.errors.HgTransportException;
import io.github.search5.hg4j.hooks.HgHookAbortException;
import io.github.search5.hg4j.lfs.LfsMode;
import io.github.search5.hg4j.model.BundleResult;
import io.github.search5.hg4j.model.SigLine;
import io.github.search5.hg4j.model.UnbundleResult;
import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.repo.ServerFeatures;
import io.github.search5.hg4j.transport.BundleCompression;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.transport.Credentials;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Flows 9-11: pull, import, bundles, fork, archive, status, LFS, and error branching. */
public final class JFlow04Remote {
    private JFlow04Remote() {}

    static List<NodeId> pull(Hg hg, String url, @Nullable String id, @Nullable String pw) throws HgException {
        PullCommand cmd = hg.pull().setSource(url);
        if (id != null && pw != null) cmd.setCredentials(Credentials.password(id, pw.toCharArray()));
        try {
            return cmd.call().newNodes();
        } catch (HgAuthException e) {
            return List.of();
        }
    }

    static void importRepo(Path dir, String url) throws HgException {
        try (Hg hg = Hg.init().setDirectory(dir)
                .setInitialConfiguration(ServerFeatures.builder().lfs(true).build()).call()) {
            hg.pull().setSource(url).call();
        }
    }

    static List<NodeId> prRef(Hg fork, Hg target, Path file, NodeId node, String ref) throws HgException {
        try (Hg f = fork.includingSecret(); Hg t = target.includingSecret()) {
            BundleResult b = f.bundle()
                    .setSpec(BundleSpec.of(BundleCompression.NONE, 3))
                    .setRevisions(List.of(new RevisionSelector.Node(node)))
                    .setDestination(t).setOutput(file).call();
            if (!b.written()) return List.of();
            UnbundleResult r = t.unbundle().setSource(file).setNewAsSecret(true)
                    .setBookmark(ref, node, true).call();
            if (!r.unfetchedObjects().isEmpty()) {
                t.fetchObjects().setSourceRepository(f).setChangesets(r.newNodes()).call();
            }
            return r.newNodes();
        }
    }

    static void forkIt(Hg src, Path dir) throws HgException {
        src.fork().setDestination(dir).setDestinationName("a/b").call();
        try (Hg forked = Hg.open(dir)) {
            forked.configure().setServerFeatures(ServerFeatures.builder().lfs(true).build()).call();
        }
    }

    static void archive(Hg hg, NodeId node, OutputStream out) throws HgException {
        hg.archive().setRevision(node).setFormat(ArchiveFormat.ZIP).setOutput(out).setPrefix(".")
                .setMeta(false).call();
    }

    static List<String> changed(Hg hg, NodeId parent, NodeId node, int max) throws HgException {
        try (var cur = hg.status().setFrom(parent).setTo(node).call()) {
            return cur.toBoundedList(max).stream()
                    .map(s -> s.status() + " " + s.path() + " " + s.copySource()).toList();
        }
    }

    static Map<String, String> sigs(Hg hg, NodeId node) throws HgException {
        Map<String, String> out = new LinkedHashMap<>();
        try (var c = hg.sigLinesAt().setRevision(new RevisionSelector.Node(node)).call()) {
            for (SigLine l : c) {
                if (l.state() == SigLine.State.OK) out.put(l.nodeField(), java.util.HexFormat.of().formatHex(l.signingText()));
            }
        }
        return out;
    }

    static List<String> lfs(Hg hg, NodeId head) throws HgException {
        return hg.lfsFiles().setRevision(new RevisionSelector.Node(head)).setMode(LfsMode.ALL).call()
                .stream().map(f -> f.path() + ":" + f.size()).toList();
    }

    /** Error branching: catch from the most specific class to the most general one. */
    static String classify(Hg hg, String url) {
        try {
            hg.pull().setSource(url).call();
            return "ok";
        } catch (HgAuthException e) {
            return "auth";
        } catch (HgTransportException e) {
            return "transport " + e.kind();
        } catch (HgRepositoryException e) {
            return e.kind() == HgErrorKind.LOCKED ? "locked " + e.lockState() : "repo";
        } catch (HgException e) {
            return switch (e.kind()) {
                case CANCELLED -> "cancelled";
                case HOOK -> "hook";
                default -> "other";
            };
        }
    }

    /** Unchecked exceptions sit outside the exception hierarchy root: a hook abort has to be caught separately. */
    static String hookAbort(Runnable r) {
        try {
            r.run();
            return "ok";
        } catch (HgHookAbortException e) {
            return "abort";
        }
    }

    static boolean isCancel(HgException e) {
        return e instanceof HgCancelledException;
    }
}
