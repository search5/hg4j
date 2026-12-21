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
package io.github.search5.hg4j.internal.clonebundle;

import io.github.search5.hg4j.internal.common.FileIdentity;
import io.github.search5.hg4j.internal.common.ReplacementFiles;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.exchange.BundleMaker;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.model.CloneBundleSkip;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import io.github.search5.hg4j.spi.PublishedBundle;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Runs the clone bundle check now: for each configured format it keeps one latest bundle that contains only visible
 * changesets in {@code .hg/bundle-cache}, and maintains the listing {@code .hg/clonebundles.manifest}. The publish callback
 * is called without any repository lock and its result is awaited. No external program is run.
 *
 * @apiNote Locking: this class takes no repository lock; it only reads the repository while building. Only one check per
 *     repository runs at a time in this JVM; a concurrent call returns every format as skipped with
 *     {@code ALREADY_RUNNING}. Settings are validated before anything is built, and an unreadable value rejects the whole
 *     check with {@code HgErrorKind.USAGE} and leaves the repository unchanged, as Mercurial 7.2 does (it does not fall
 *     back to the default). Cancellation raises {@code HgErrorKind.CANCELLED}; bundle files created by that check are
 *     removed and the listing is not touched, but publish callbacks that already ran cannot be undone (the withdraw callback
 *     is called for them where possible).
 * @implNote Format of the listing: one line per format, {@code <url> BUNDLESPEC=<format>} plus {@code REQUIRESNI=true} for
 *     {@code http} and {@code https} URLs, ordered by format name. The file is replaced through a scratch file and a move
 *     (atomic where supported). Bundle names are {@code full-<format>-<revs>_revs-<first 12 hex of the first visible
 *     node>_tip-<millis>-<counter>.hg}. A bundle is rebuilt for all formats when no bundle exists, when the bundled ratio is
 *     below {@code trigger.below-bundled-ratio} (default 0.95), or when at least {@code trigger.revs} (default 1000)
 *     revisions are missing; otherwise a format that already has a bundle is skipped as up to date. Bundles that failed to
 *     publish or to be withdrawn are tracked in {@code .hg/clonebundles.pending} so that the next check calls the callback
 *     again. The state files are read only when they are regular files and not symbolic links, and a symbolic link in place
 *     of {@code bundle-cache} is refused, so nothing is read or written outside {@code .hg}.
 */
public final class CloneBundleRefresher {
    /** The bundle format names that are supported. */
    private static final Set<String> FORMATS = Set.of("gzip-v2", "zstd-v2", "none-v2", "bzip2-v2");
    private static final Pattern NAME = Pattern.compile("full-(.+?)-(\\d{1,18})_revs-[0-9a-f]{12}_tip-.*\\.hg");
    private static final ConcurrentHashMap<Object, Boolean> RUNNING = new ConcurrentHashMap<>();
    private static long counter;
    /** A file name inside the listing text, in the shape this check produces. */
    private static final Pattern LISTED = Pattern.compile("full-[A-Za-z0-9-]+?-\\d{1,18}_revs-[0-9a-f]{12}_tip-[0-9A-Za-z_-]+\\.hg");

    private CloneBundleRefresher() {}

    /**
     * Result of a check.
     *
     * @param created bundles built (and published, when a callback is used) by this check
     * @param removed old bundles that were deleted or withdrawn
     * @param skipped formats that were not built, with the reason
     */
    public record Result(List<PublishedBundle> created, List<PublishedBundle> removed, List<CloneBundleSkip> skipped) {}

    private record Existing(Path file, String name, String format, long count) {}

    /**
     * Checks the clone bundles without cancellation or progress wrapping.
     *
     * @param repo the repository
     * @param publisher publish and withdraw callbacks, or {@code null} to serve bundles inline
     * @param displayName repository name stored in the published bundle descriptions
     * @return what was created, removed and skipped
     * @throws IOException on an I/O error or a rejected configuration ({@code TxnException} of kind {@code USAGE})
     */
    public static Result refresh(OpenRepo repo, @Nullable CloneBundlePublisher publisher,
            String displayName) throws IOException {
        return refresh(repo, publisher, displayName, () -> false, o -> o);
    }

    /**
     * Checks the clone bundles with cancellation and output wrapping.
     *
     * @param repo the repository
     * @param publisher publish and withdraw callbacks, or {@code null} to serve bundles inline
     * @param displayName repository name stored in the published bundle descriptions
     * @param cancelled checked before each format is built and before the listing is changed
     * @param wrap wraps the output stream that the bundle is written to, so that each write can check for cancellation
     * @return what was created, removed and skipped
     * @throws IOException on an I/O error; a {@code TxnException} of kind {@code USAGE} for a rejected configuration or
     *     {@code CANCELLED} when cancelled
     */
    public static Result refresh(OpenRepo repo, @Nullable CloneBundlePublisher publisher,
            String displayName, java.util.function.BooleanSupplier cancelled,
            java.util.function.UnaryOperator<java.io.OutputStream> wrap) throws IOException {
        List<String> formats = new ArrayList<>();
        for (String f : repo.config().getList("clone-bundles", "auto-generate.formats")) {
            // Empty items from repeated separators are already dropped by list parsing; a remaining empty item (two quotes) is a wrong name.
            if (!formats.contains(f)) {
                formats.add(f);
            }
        }
        if (formats.isEmpty()) {
            return new Result(List.of(), List.of(), List.of());
        }
        for (String f : formats) {
            if (!FORMATS.contains(f)) {
                throw new TxnException(HgErrorKind.USAGE, "unsupported clone bundle format");
            }
        }
        // Mercurial 7.2 rejects the whole check for an unreadable trigger value (repository unchanged) and does not fall back to the default.
        number(repo, "trigger.below-bundled-ratio", 0.95);
        revsSetting(repo, 1000);
        String inline = repo.config().get("clone-bundles", "auto-generate.serve-inline");
        boolean serveInline = publisher == null || inline != null
                && io.github.search5.hg4j.internal.config.ConfigValues.parseBool("clone-bundles", "auto-generate.serve-inline", inline);
        String template = repo.config().get("clone-bundles", "url-template");
        if (!serveInline) {
            if (template == null) {
                throw new TxnException(HgErrorKind.USAGE, "clone-bundles.url-template is required to publish through a callback");
            }
            if (template.isEmpty()) {
                // Mercurial 7.2 writes a manifest line without a URL for an empty template and then dies reading it back, leaving no manifest.
                throw new TxnException(HgErrorKind.USAGE, "clone-bundles.url-template must not be empty");
            }
            expandTemplate(template, "x"); // a malformed template is rejected before any bundle is built
        }
        Object key = FileIdentity.of(repo.layout().hgDir());
        if (RUNNING.putIfAbsent(key, Boolean.TRUE) != null) {
            List<CloneBundleSkip> sk = new ArrayList<>();
            formats.forEach(f -> sk.add(new CloneBundleSkip(f, CloneBundleSkip.Reason.ALREADY_RUNNING)));
            return new Result(List.of(), List.of(), sk);
        }
        try {
            return run(repo, publisher, displayName, formats, serveInline, template, cancelled, wrap);
        } finally {
            RUNNING.remove(key);
        }
    }

    /** Runs the check and, on any failure, cleans up what this run left behind (see the comments below). */
    private static Result run(OpenRepo repo, @Nullable CloneBundlePublisher publisher, String display,
            List<String> formats, boolean serveInline, @Nullable String template, java.util.function.BooleanSupplier cancelled,
            java.util.function.UnaryOperator<java.io.OutputStream> wrap) throws IOException {
        List<Path> madeNow = new ArrayList<>();
        List<PublishedBundle> published = new ArrayList<>();
        try {
            return run2(repo, publisher, display, formats, serveInline, template, cancelled, wrap, madeNow, published);
        } catch (IOException | RuntimeException e) {
            // A bundle that this run already published but that never reached the listing is withdrawn, so it does not stay in
            // the external store. If withdrawing fails (the callback fails or is interrupted), the file is kept and recorded in
            // the pending file so that the next check calls withdraw again.
            Set<String> withdrawFailed = new java.util.TreeSet<>();
            for (PublishedBundle pb : published) {
                if (publisher == null || listedIn(repo, Path.of(pb.fileName()))) {
                    continue;
                }
                if (!callback(() -> publisher.withdraw(pb))) {
                    withdrawFailed.add(pb.fileName());
                }
            }
            for (Path p : madeNow) {
                if (!listedIn(repo, p) && !withdrawFailed.contains(p.getFileName().toString())) {
                    Files.deleteIfExists(p);
                }
            }
            if (!withdrawFailed.isEmpty()) {
                Path pendingFile = repo.layout().hgDir().resolve("clonebundles.pending");
                Set<String> pending = new java.util.TreeSet<>();
                if (plainFile(pendingFile)) {
                    pending.addAll(java.util.Arrays.asList(Files.readString(pendingFile, StandardCharsets.ISO_8859_1).split("\n")));
                }
                pending.addAll(withdrawFailed);
                pending.removeIf(String::isBlank);
                Files.writeString(pendingFile, String.join("\n", pending) + "\n", StandardCharsets.ISO_8859_1);
            }
            throw e;
        }
    }

    /** Whether the listing mentions the bundle's file name. */
    private static boolean listedIn(OpenRepo repo, Path bundle) throws IOException {
        Path m = repo.layout().hgDir().resolve("clonebundles.manifest");
        return plainFile(m) && Files.readString(m, StandardCharsets.ISO_8859_1).contains(bundle.getFileName().toString());
    }

    /** Whether the listing has a line for this exact URL and format (optionally followed by more attributes). */
    private static boolean listsUrl(String listing, String url, String format) {
        String line = url + " BUNDLESPEC=" + format;
        return listing.lines().anyMatch(l -> l.equals(line) || l.startsWith(line + " "));
    }

    /** Whether the path is a regular file and not a symbolic link. A link counts as absent and is not read, so content from outside the repository is never pulled in. */
    private static boolean plainFile(Path p) {
        return Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * The body of the check, in order: validate state, collect existing bundles that may still be advertised, decide whether
     * to rebuild, build and publish each format, write the new listing, delete or withdraw stale bundles, then reconcile the
     * pending file with names that are listed or pending but have no file.
     */
    private static Result run2(OpenRepo repo, @Nullable CloneBundlePublisher publisher, String display,
            List<String> formats, boolean serveInline, @Nullable String template, java.util.function.BooleanSupplier cancelled,
            java.util.function.UnaryOperator<java.io.OutputStream> wrap, List<Path> madeNow, List<PublishedBundle> published)
            throws IOException {
        Path hg = repo.layout().hgDir();
        Path cache = hg.resolve("bundle-cache");
        Path manifest = hg.resolve("clonebundles.manifest");
        if (Files.isSymbolicLink(cache)) {
            // never follow a link and write bundles outside .hg
            throw new TxnException(HgErrorKind.SYMLINK, "the bundle-cache folder is a symbolic link");
        }
        repo.invalidateState();
        RepoState st = RepoState.of(repo);
        Revlog cl = st.revlog();
        int[] served = st.servedRevs();
        List<CloneBundleSkip> skipped = new ArrayList<>();
        List<PublishedBundle> created = new ArrayList<>();
        List<PublishedBundle> removed = new ArrayList<>();
        if (served.length == 0) {
            formats.forEach(f -> skipped.add(new CloneBundleSkip(f, CloneBundleSkip.Reason.EMPTY_REPOSITORY)));
            return new Result(created, removed, skipped);
        }
        final String listing = plainFile(manifest) ? new String(Files.readAllBytes(manifest), StandardCharsets.ISO_8859_1) : "";
        Path pendingFile = hg.resolve("clonebundles.pending");
        Set<String> pending = new java.util.TreeSet<>();
        if (plainFile(pendingFile)) {
            pending.addAll(java.util.Arrays.asList(Files.readString(pendingFile, StandardCharsets.ISO_8859_1).split("\n")));
        }
        List<Existing> files = existing(cache);
        final boolean callbackPath = !serveInline && publisher != null;
        TreeMap<String, Existing> latest = new TreeMap<>();
        for (Existing e : files) {
            if (pending.contains(e.name())) {
                continue; // a file waiting to be withdrawn (for example after a cancellation) is not a latest bundle to advertise
            }
            if (callbackPath && !listsUrl(listing, expandTemplate(template, e.name()), e.format())) {
                continue; // a file that was never successfully published and listed is not advertised
            }
            Existing cur = latest.get(e.format());
            if (cur == null || e.count() > cur.count() || e.count() == cur.count() && e.name().compareTo(cur.name()) > 0) {
                latest.put(e.format(), e);
            }
        }
        long total = served.length;
        long bundled = 0;
        for (String f : formats) {
            Existing e = latest.get(f);
            if (e != null) {
                bundled = Math.max(bundled, e.count());
            }
        }
        double ratio = number(repo, "trigger.below-bundled-ratio", 0.95);
        long revs = revsSetting(repo, 1000);
        boolean anyBundle = latest.keySet().stream().anyMatch(formats::contains);
        // The ratio test is written as "not at least": Mercurial 7.2 also rebuilds when the ratio is nan.
        boolean all = !anyBundle || !((double) bundled / total >= ratio) || total - bundled >= revs;
        List<byte[]> nodes = new ArrayList<>();
        for (int r : served) {
            nodes.add(cl.node(r));
        }
        byte[] phases = st.phases();
        List<Existing> keep = new ArrayList<>();
        for (String f : formats) {
            Existing have = latest.get(f);
            boolean make = all || have == null;
            if (!make) {
                keep.add(have);
                skipped.add(new CloneBundleSkip(f, CloneBundleSkip.Reason.UP_TO_DATE));
                continue;
            }
            if (cancelled.getAsBoolean()) {
                throw new TxnException(HgErrorKind.CANCELLED, "cancelled");
            }
            Files.createDirectories(cache);
            String name = "full-" + f + "-" + total + "_revs-" + hex12(cl.node(served[0])) + "_tip-" + System.currentTimeMillis()
                    + "-" + counterLocked() + ".hg";
            Path target = cache.resolve(name);
            madeNow.add(target);
            BundleMaker.make(repo.layout(), f, nodes, node -> phases[cl.find(node)], target, wrap,
                    io.github.search5.hg4j.internal.txn.LockWait.of(repo,
                            io.github.search5.hg4j.internal.write.WriteSupport.lockWait(repo, repo.environment().limits()), cancelled),
                    repo.environment().strictNodemap());
            PublishedBundle pb = new PublishedBundle(display, target, name, f, Files.size(target), total,
                    NodeId.fromBytes(cl.node(served[0])), NodeId.fromBytes(cl.node(served[served.length - 1])), null);
            Existing made = new Existing(target, name, f, total);
            boolean listed = true;
            String url = "peer-bundle-cache://" + name;
            if (!serveInline && publisher != null) {
                url = expandTemplate(template, name);
                final PublishedBundle toPublish = pb;
                listed = callback(() -> publisher.publish(toPublish));
                pb = new PublishedBundle(display, target, name, f, pb.sizeBytes(), total, pb.firstVisible(), pb.lastVisible(), url);
            }
            if (listed) {
                if (!serveInline && publisher != null) {
                    published.add(pb);
                }
                keep.add(made);
                created.add(pb);
            } else {
                skipped.add(new CloneBundleSkip(f, CloneBundleSkip.Reason.PUBLISH_FAILED));
                if (have != null) {
                    keep.add(have); // the previously advertised bundle stays
                }
            }
        }
        if (cancelled.getAsBoolean()) {
            throw new TxnException(HgErrorKind.CANCELLED, "cancelled");
        }
        // Listing: ordered by format name, one line (the latest bundle) per format.
        StringBuilder sb = new StringBuilder();
        keep.sort(Comparator.comparing(Existing::format));
        for (Existing e : keep) {
            PublishedBundle made = created.stream().filter(c -> c.fileName().equals(e.name())).findFirst().orElse(null);
            String url = made != null && made.listedUrl() != null ? made.listedUrl() : null;
            if (url == null) {
                url = serveInline || publisher == null || template == null ? "peer-bundle-cache://" + e.name()
                        : expandTemplate(template, e.name());
            }
            sb.append(url).append(" BUNDLESPEC=").append(e.format());
            if (url.startsWith("http:") || url.startsWith("https:")) {
                sb.append(" REQUIRESNI=true");
            }
            sb.append('\n');
        }
        String newListing = sb.toString();
        if (!newListing.equals(listing)) {
            // a scratch name: if the process dies, the next cleanup removes it
            Path tmp = io.github.search5.hg4j.internal.txn.Recovery.newScratch(hg, "clonebundles");
            try {
                ReplacementFiles.create(manifest, tmp);
                Files.write(tmp, newListing.getBytes(StandardCharsets.ISO_8859_1));
                move(tmp, manifest);
            } finally {
                io.github.search5.hg4j.internal.txn.Recovery.discardScratch(tmp);
            }
        }
        // Clean up stale bundles: those no longer listed are deleted after the withdraw callback (if any) succeeded.
        Set<String> kept = new java.util.HashSet<>();
        keep.forEach(e -> kept.add(e.name()));
        for (Existing e : existing(cache)) {
            if (kept.contains(e.name())) {
                continue;
            }
            PublishedBundle pb = new PublishedBundle(display, e.file(), e.name(), e.format(), Files.size(e.file()), e.count(),
                    NodeId.zero(), NodeId.zero(), null);
            boolean gone = true;
            if (callbackPath) {
                gone = callback(() -> publisher.withdraw(pb)); // advertised before, or left over from an interrupted publish
            }
            if (gone) {
                Files.deleteIfExists(e.file());
                pending.remove(e.name());
                removed.add(pb);
            } else {
                pending.add(e.name()); // the next check calls the withdraw callback again
            }
        }
        // Names that are listed or pending but have no file: with a callback, ask to withdraw them; otherwise forget them.
        Set<String> present = new java.util.HashSet<>();
        existing(cache).forEach(e -> present.add(e.name()));
        Set<String> missing = new java.util.TreeSet<>(pending);
        Matcher listed = LISTED.matcher(listing);
        while (listed.find()) {
            missing.add(listed.group());
        }
        missing.removeAll(present);
        missing.removeAll(files.stream().map(Existing::name).toList()); // already handled above
        for (String name : missing) {
            Matcher m = NAME.matcher(name);
            if (!callbackPath || !m.matches() || name.indexOf('/') >= 0) {
                pending.remove(name);
                continue;
            }
            PublishedBundle pb = new PublishedBundle(display, cache.resolve(name), name, m.group(1), 0,
                    Long.parseLong(m.group(2)), NodeId.zero(), NodeId.zero(), null);
            if (callback(() -> publisher.withdraw(pb))) {
                pending.remove(name);
                removed.add(pb);
            } else {
                pending.add(name);
            }
        }
        pending.removeIf(String::isBlank);
        if (pending.isEmpty()) {
            Files.deleteIfExists(pendingFile);
        } else {
            Files.writeString(pendingFile, String.join("\n", pending) + "\n", StandardCharsets.ISO_8859_1);
        }
        return new Result(created, removed, skipped);
    }

    /** Next number of a per-JVM counter; makes bundle names unique when two are created within the same millisecond. */
    private static synchronized long counterLocked() {
        return ++counter;
    }

    /**
     * Expands {@code url-template}. As observed in Mercurial 7.2, it behaves like Python string formatting: a doubled opening
     * or closing brace is a literal brace, only the name {@code basename} is accepted, and the format spec {@code :s} is
     * accepted.
     *
     * @param template the template text
     * @param basename the bundle file name to insert
     * @return the expanded URL
     * @throws TxnException of kind {@code USAGE} for an unknown name, an empty brace pair, an unsupported format spec or an
     *     unbalanced brace
     */
    static String expandTemplate(String template, String basename) throws TxnException {
        StringBuilder out = new StringBuilder();
        int n = template.length();
        for (int i = 0; i < n; i++) {
            char c = template.charAt(i);
            if (c == '{') {
                if (i + 1 < n && template.charAt(i + 1) == '{') {
                    out.append('{');
                    i++;
                    continue;
                }
                int end = template.indexOf('}', i + 1);
                if (end < 0) {
                    throw new TxnException(HgErrorKind.USAGE, "unbalanced brace in clone-bundles.url-template");
                }
                String field = template.substring(i + 1, end);
                int colon = field.indexOf(':');
                String name = colon < 0 ? field : field.substring(0, colon);
                String spec = colon < 0 ? "" : field.substring(colon + 1);
                if (!name.equals("basename")) {
                    throw new TxnException(HgErrorKind.USAGE, "unknown placeholder in clone-bundles.url-template");
                }
                if (!spec.isEmpty() && !spec.equals("s")) {
                    throw new TxnException(HgErrorKind.USAGE, "unsupported format spec in clone-bundles.url-template");
                }
                out.append(basename);
                i = end;
            } else if (c == '}') {
                if (i + 1 < n && template.charAt(i + 1) == '}') {
                    out.append('}');
                    i++;
                    continue;
                }
                throw new TxnException(HgErrorKind.USAGE, "unbalanced brace in clone-bundles.url-template");
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Accepted shape of a number setting: unsigned decimal. Underscores, exponents, {@code nan} and {@code inf} are not accepted. */
    private static final Pattern DECIMAL = Pattern.compile("[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+");
    private static final Pattern INTEGER = Pattern.compile("[0-9]+");

    /** Reads a decimal number setting of {@code [clone-bundles]}; a malformed value is a {@code USAGE} error. */
    private static double number(OpenRepo repo, String name, double dflt) throws TxnException {
        String v = repo.config().get("clone-bundles", name);
        if (v == null) {
            return dflt;
        }
        if (!DECIMAL.matcher(v.strip()).matches()) {
            throw new TxnException(HgErrorKind.USAGE, "clone-bundles." + name + " is not a number");
        }
        return Double.parseDouble(v.strip());
    }

    /** Reads {@code trigger.revs}: a decimal integer of 0 or more (clamped to the {@code long} range); anything else is a {@code USAGE} error. */
    private static long revsSetting(OpenRepo repo, long dflt) throws TxnException {
        String v = repo.config().get("clone-bundles", "trigger.revs");
        if (v == null) {
            return dflt;
        }
        if (!INTEGER.matcher(v.strip()).matches()) {
            throw new TxnException(HgErrorKind.USAGE, "clone-bundles.trigger.revs is not an integer");
        }
        java.math.BigInteger n = new java.math.BigInteger(v.strip());
        return n.bitLength() > 63 ? Long.MAX_VALUE : n.longValue();
    }

    private static String hex12(byte[] node) {
        return java.util.HexFormat.of().formatHex(node).substring(0, 12);
    }

    private interface Action {
        void run() throws Exception;
    }

    /**
     * Calls a publish or withdraw callback directly on the checking thread. The check needs the result before it can go on, so
     * it does not hand the call to another executor and wait: that would deadlock when every thread of that executor is busy
     * running checks.
     *
     * @return {@code true} on success, {@code false} when the callback failed, threw, or the thread was interrupted (the
     *     interrupt flag is restored)
     */
    private static boolean callback(Action action) {
        FutureTask<Boolean> task = new FutureTask<>(() -> {
            action.run();
            return Boolean.TRUE;
        });
        task.run();
        try {
            return task.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (java.util.concurrent.ExecutionException | RuntimeException e) {
            return false;
        }
    }

    /** Lists the regular files in the cache folder whose names have the shape this check produces. */
    private static List<Existing> existing(Path cache) throws IOException {
        List<Existing> out = new ArrayList<>();
        if (!Files.isDirectory(cache)) {
            return out;
        }
        try (Stream<Path> s = Files.list(cache)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Matcher m = NAME.matcher(p.getFileName().toString());
                if (m.matches() && Files.isRegularFile(p)) {
                    out.add(new Existing(p, p.getFileName().toString(), m.group(1), Long.parseLong(m.group(2))));
                }
            }
        }
        return out;
    }

    /** Moves a file over its target, atomically where the file system supports it. */
    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
