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
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.api.MergingCommand;
import io.github.search5.hg4j.api.ParentedWriteCommand;
import io.github.search5.hg4j.api.ParentsMergeCommand;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgCursorException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import io.github.search5.hg4j.spi.ContentFilter;
import io.github.search5.hg4j.spi.CredentialsProvider;
import io.github.search5.hg4j.spi.HgEventListener;
import io.github.search5.hg4j.spi.Signer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Flow 15: self-typed generics, lambdas (SAM), sealed-type branching, record access, cancellation and deadlines, event listening, and cursors. */
public final class JFlow06Idioms {
    private JFlow06Idioms() {}

    // Helper that applies shared settings on top of a self-typed generic; it needs no bounded wildcard at the call site
    static <C extends MergingCommand<C, ?>> C safely(C cmd) {
        return cmd.setDryRun(true).setUnionHgsigs(false);
    }

    static <C extends ParentsMergeCommand<C>> C withMsg(C cmd, String m) {
        return cmd.setMessage(m).setAllowAncestorMerge(true);
    }

    static <C extends ParentedWriteCommand<C>> C noHooks(C cmd) {
        return cmd.setHooks(null);
    }

    static MergeOutcome chained(Hg hg, NodeId l, NodeId r) throws HgException {
        // Each setter returns the concrete command type, so no cast is needed anywhere in the chain
        return hg.merge().setDryRun(true).setMessage("m").setP1(l).setP2(r).setHooks(null).call();
    }

    static MergeOutcome viaHelpers(Hg hg, NodeId l, NodeId r) throws HgException {
        return withMsg(safely(hg.merge()), "m").setP1(l).setP2(r).call();
    }

    // Record components are read through accessor methods only
    static String record(Changeset c) {
        return c.node() + " " + c.user().text() + " " + c.description();
    }

    // Sealed-type branching: pattern matching is exhaustive without a default branch
    static String describe(RevisionSelector s) {
        return switch (s) {
            case RevisionSelector.Any a -> a.text();
            case RevisionSelector.Rev r -> Long.toString(r.value());
            case RevisionSelector.Node n -> n.node().toHex();
            case RevisionSelector.HexPrefix h -> h.hex();
            case RevisionSelector.Name n -> n.name();
            case RevisionSelector.Tip t -> "tip";
            case RevisionSelector.NullRevision n -> "null";
            case RevisionSelector.WorkingParent w -> ".";
        };
    }

    // Cancellation: the interface has a single method (isCancelled), so a lambda is enough
    static final AtomicBoolean CANCELLED = new AtomicBoolean(false);

    static String pullCancellable(Hg hg, String url) throws HgException {
        try {
            hg.pull().setSource(url).setProgressMonitor(CANCELLED::get).call();
            return "ok";
        } catch (HgCancelledException e) {
            return e.kind() == HgErrorKind.TIMEOUT ? "timeout" : "cancelled";
        }
    }

    // Deadline: a time limit for the whole operation
    static void pullWithDeadline(Hg hg, String url) throws HgException {
        hg.pull().setSource(url).setTimeout(java.time.Duration.ofSeconds(30)).call();
    }

    // Lambdas and method references for the SPI interfaces
    static final Signer SIGNER = text -> text.clone();
    static final ContentFilter FILTER = (path, in, out) -> {
        out.write(in.readAllBytes());
        System.out.println(path);
    };
    static final HgEventListener LISTENER = e -> System.out.println(e);
    static final CredentialsProvider CREDS = addr -> null;

    static HgEnvironment env() {
        return HgEnvironment.builder().eventListener(System.out::println).build();
    }

    // Clone bundle publishing: the interface has two methods, so a single lambda does not fit; the static factory combines two lambdas
    static final CloneBundlePublisher PUBLISHER = CloneBundlePublisher.of(
            b -> System.out.println("publish " + b), b -> System.out.println("withdraw " + b));

    // Cursors: the bounded toBoundedList(int), Iterable iteration, and try-with-resources
    static int cursor(HgCursor<Changeset> c) {
        try (c) {
            List<Changeset> a = c.toBoundedList(10);
            List<NodeId> b = new ArrayList<>();
            for (Changeset x : c) b.add(x.node());
            return a.size() + b.size();
        } catch (HgCursorException e) {
            return -1;
        }
    }

    // Registration by hook name (linked to the "java:NAME" entry in the configuration)
    static HgHooks named() {
        return HgHooks.builder().named("audit", ctx -> true).build();
    }

    static final BranchName DEFAULT = new BranchName("default");
}
