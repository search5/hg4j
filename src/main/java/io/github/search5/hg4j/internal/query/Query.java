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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.changelog.Changelog;
import io.github.search5.hg4j.internal.common.TextDecoding;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.internal.revlog.Filelog;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.query.BranchState;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import org.jspecify.annotations.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Read-only queries over one scope (the default scope, or the scope that includes secret changesets).
 *
 * <p>Results are computed from the derived data of a {@link RepoState}; nothing is written to the repository. One instance is
 * created per scope and computed results are never shared between scopes. An instance is used from one thread only.
 *
 * @implNote Long loops call {@link StopCheck#poll()} every {@code POLL_EVERY} (1024) steps, so a deadline or cancellation shows
 *     up as {@code TIMEOUT} or {@code CANCELLED}. Results that are expensive to build (tags, branch table, children of visible
 *     revisions) are cached in the instance. Revision names resolve in this order: {@code tip}, {@code null}, {@code .}, a
 *     revision number (also negative, counted from the end; no leading zeros), a full 40-digit node, a name (bookmark, then
 *     tag, then branch), and finally a hex prefix (an {@code x} prefix forces the prefix reading). A hidden revision named
 *     explicitly gives {@code HIDDEN} with the message from {@link HiddenText}; a secret changeset is unknown in the default
 *     scope.
 */
public final class Query {
    static final byte[] ZERO = new byte[20];
    private static final byte[] HGTAGS = ".hgtags".getBytes(StandardCharsets.US_ASCII);

    private final RepoState st;
    private final io.github.search5.hg4j.HgScope scope;
    /** The secret axis of the scope. */
    private final boolean secret;
    /** The hidden axis of the scope. */
    private final boolean showHidden;
    private final Revlog cl;
    private final Charset fallback;
    private Map<String, Branch> branchCache;
    private List<TagEntry> tagCache;
    /** Names of global tags that were left out of the list because they point to a changeset that is not visible in this scope (filled by {@link #tags()}). */
    private final Set<String> unseenGlobalTags = new HashSet<>();
    private BitSet visibleChildCache;
    private java.util.function.Predicate<String> bookmarkHidden = n -> false;

    private Query(RepoState st, io.github.search5.hg4j.HgScope scope) {
        this.st = st;
        this.scope = scope;
        this.secret = scope.includesSecret();
        this.showHidden = scope.includesHidden();
        this.cl = st.revlog();
        this.fallback = TextDecoding.fallbackCharset(st.repo().config().get("ui", "fallbackencoding"), w -> { });
    }

    /**
     * Creates the queries for one scope.
     *
     * @param state derived data of the repository
     * @param scope the read scope: which of the secret and hidden changesets are visible
     * @return a new instance
     */
    public static Query of(RepoState state, io.github.search5.hg4j.HgScope scope) {
        return new Query(state, java.util.Objects.requireNonNull(scope));
    }

    /** Returns the derived data this query works on. */
    public RepoState state() {
        return st;
    }

    /**
     * Sets a filter for bookmark names that name resolution must treat as absent (names that the server excluded from the
     * exchange); resolution then falls through to a tag or branch of the same name.
     *
     * @param hidden returns {@code true} for a bookmark name to ignore
     * @return this query
     */
    public Query withBookmarkFilter(java.util.function.Predicate<String> hidden) {
        this.bookmarkHidden = hidden;
        return this;
    }

    /** Charset for text that is not valid UTF-8: {@code ui.fallbackencoding}, or ISO-8859-1 if that is unset or unknown. */
    public Charset fallbackCharset() {
        return fallback;
    }

    /** Tells whether this query includes secret changesets. */
    public boolean includesSecret() {
        return secret;
    }

    /** Returns the read scope of this query. */
    public io.github.search5.hg4j.HgScope scope() {
        return scope;
    }

    /** Tells whether the revision is hidden and the scope does not show hidden revisions (so naming it is a {@code HIDDEN} error). */
    private boolean hiddenHere(int rev) {
        return !showHidden && st.isHidden(rev);
    }

    /**
     * Result of name resolution.
     *
     * @param rev revision number; -1 for the null node
     * @param node node bytes
     */
    public record Resolved(int rev, byte[] node) {}

    /**
     * One tag.
     *
     * @param name tag name
     * @param node node it points to
     * @param rev revision number
     * @param local {@code true} for a local tag ({@code .hg/localtags})
     * @param priv {@code true} if the tag is not visible in the default scope; only meaningful in the list of the scope that
     *     includes secret changesets
     */
    public record TagEntry(String name, byte[] node, int rev, boolean local, boolean priv) {}

    /**
     * One branch in a branch listing.
     *
     * @param name branch name
     * @param node node of the branch tip
     * @param state open, inactive or closed
     */
    public record BranchEntry(String name, byte[] node, BranchState state) {}

    /**
     * One bookmark.
     *
     * @param name bookmark name
     * @param node node it points to
     */
    public record BookmarkEntry(String name, byte[] node) {}

    // ---- scope ----

    /** Tells whether the revision is visible in this scope. */
    public boolean visible(int rev) {
        return st.isVisible(rev, scope);
    }

    /** Tells whether the revision counts as absent in the default scope: a secret revision, including a hidden one. A hidden archived or internal revision is "hidden" instead. */
    private boolean unseenSecret(int rev) {
        int phase = st.phases()[rev];
        return !secret && phase >= 2 && (phase == 2 || !st.isHidden(rev));
    }

    /** Largest visible revision number, or -1 for an empty scope. */
    public int tipRev() {
        return st.tipRev(scope);
    }

    /** Node of the tip; the null node for an empty scope. */
    public byte[] tip() {
        int r = tipRev();
        return r < 0 ? ZERO.clone() : cl.node(r);
    }

    /** Returns a copy of the null node (20 zero bytes). */
    public static byte[] zeroNode() {
        return ZERO.clone();
    }

    private static byte[] nodeOf(Revlog cl, int rev) {
        return rev < 0 ? ZERO.clone() : cl.node(rev);
    }

    // ---- name resolution ----

    /**
     * Resolves a revision name.
     *
     * @param spec {@code tip}, {@code null}, {@code .}, a revision number, a full node, a bookmark, tag or branch name, or a
     *     hex prefix
     * @return the revision; {@code rev == -1} for the null node
     * @throws IOException on read failure
     * @throws QueryException {@code UNKNOWN} if nothing matches or the match is not visible, {@code AMBIGUOUS} if a hex
     *     prefix matches several changesets, {@code HIDDEN} if the revision is hidden
     * @implNote A prefix that starts with {@code x} is also read as a hex prefix without the {@code x}, as in Mercurial; a
     *     name of the same text wins over the prefix reading.
     */
    public Resolved resolve(String spec) throws IOException {
        if (spec.equals("tip")) {
            int r = tipRev();
            return new Resolved(r, nodeOf(cl, r));
        }
        if (spec.equals("null")) {
            return new Resolved(-1, ZERO.clone());
        }
        if (spec.equals(".")) {
            return dot();
        }
        Resolved byNumber = byNumber(spec);
        if (byNumber != null) {
            return byNumber;
        }
        Resolved byNode = byFullNode(spec);
        if (byNode != null) {
            return byNode;
        }
        Resolved byName = byName(spec);
        if (byName != null) {
            return byName;
        }
        // An "x" prefix means the rest is a hex prefix (as in Mercurial); a name of the same text is tried first.
        return spec.startsWith("x") ? byPrefix(spec, spec.substring(1)) : byPrefix(spec, spec);
    }

    /** Resolves only as a full node or a hex prefix; names and numbers are not tried. Errors as in {@link #resolve}. */
    public Resolved resolvePrefix(String spec) throws IOException {
        Resolved byNode = byFullNode(spec);
        if (byNode != null) {
            return byNode;
        }
        if (spec.isEmpty()) {
            throw unknown(spec);
        }
        return byPrefix(spec, spec);
    }

    private Resolved dot() throws IOException {
        byte[] p1 = io.github.search5.hg4j.internal.dirstate.Dirstate.readParents(st.repo().layout())[0];
        int r = cl.find(p1);
        if (r < 0) {
            return new Resolved(-1, ZERO.clone());
        }
        if (!visible(r)) {
            throw unknown(".");
        }
        return new Resolved(r, cl.node(r));
    }

    private Resolved byNumber(String spec) throws IOException {
        int len = spec.length();
        if (len == 0) {
            return null;
        }
        int i = spec.charAt(0) == '-' ? 1 : 0;
        if (i == len || len - i > 18) {
            return null;
        }
        for (int k = i; k < len; k++) {
            char c = spec.charAt(k);
            if (c < '0' || c > '9') {
                return null;
            }
        }
        if (spec.charAt(i) == '0' && (len - i > 1 || i == 1)) {
            return null; // 007, 00, -0
        }
        long n = Long.parseLong(spec);
        int count = cl.count();
        long rev;
        if (n >= 0) {
            rev = n < count ? n : -1;
        } else {
            rev = count + n >= 0 ? count + n : -1;
        }
        if (rev < 0) {
            return null;
        }
        int r = (int) rev;
        if (hiddenHere(r) || unseenSecret(r)) {
            throw hidden(spec, r);
        }
        return new Resolved(r, cl.node(r));
    }

    private Resolved byFullNode(String spec) throws IOException {
        if (spec.length() != 40 || !isHex(spec)) {
            return null;
        }
        byte[] node = HexFormat.of().parseHex(spec);
        if (Arrays.equals(node, ZERO)) {
            return new Resolved(-1, ZERO.clone());
        }
        int r = cl.find(node);
        if (r < 0 || unseenSecret(r)) {
            return null;
        }
        if (hiddenHere(r)) {
            throw hidden(spec, r);
        }
        return new Resolved(r, node);
    }

    private Resolved byName(String spec) throws IOException {
        if (spec.isEmpty()) {
            return null; // a tag with an empty name cannot be found by name
        }
        for (Bookmarks.Entry b : st.bookmarks()) {
            if (TextDecoding.decode(b.name(), fallback).equals(spec) && !bookmarkHidden.test(spec)) {
                int r = cl.find(b.node());
                if (r < 0 && !Arrays.equals(b.node(), ZERO)) {
                    continue;
                }
                if (r >= 0 && !visible(r)) {
                    return null; // a bookmark to an invisible revision shadows a tag or branch of the same name; prefix resolution still continues
                }
                return new Resolved(r, nodeOf(cl, r));
            }
        }
        for (TagEntry t : tags()) {
            if (t.name().equals(spec) && !spec.equals("tip")) {
                return new Resolved(t.rev(), t.node());
            }
        }
        if (unseenGlobalTags.contains(spec)) {
            return null; // a global tag to an invisible revision also shadows a branch of the same name (a local tag does not; observed Mercurial)
        }
        Branch b = branchTable().get(spec);
        if (b != null) {
            int r = b.tip();
            return new Resolved(r, cl.node(r));
        }
        return null;
    }

    /** {@code spec} is the text given, used in error messages; {@code hex} is the prefix to match. An empty prefix only occurs for a lone {@code x}. */
    private Resolved byPrefix(String spec, String hex) throws IOException {
        if (spec.isEmpty() || hex.length() > 40 || !isHex(hex)) {
            throw unknown(spec);
        }
        String lower = hex.toLowerCase(Locale.ROOT);
        int[] revs = cl.findByPrefix(lower);
        List<Integer> hit = new ArrayList<>(revs.length);
        for (int r : revs) {
            if (!unseenSecret(r)) {
                hit.add(r);
            }
        }
        boolean nullMatches = lower.chars().allMatch(c -> c == '0');
        int total = hit.size() + (nullMatches ? 1 : 0);
        if (total == 0) {
            throw unknown(spec);
        }
        if (total > 1) {
            throw new QueryException(HgErrorKind.AMBIGUOUS, "ambiguous revision identifier: " + spec);
        }
        if (hit.isEmpty()) {
            return new Resolved(-1, ZERO.clone());
        }
        int r = hit.get(0);
        if (hiddenHere(r)) {
            throw hidden(spec, r);
        }
        return new Resolved(r, cl.node(r));
    }

    /** Decodes stored bytes: UTF-8, else {@code ui.fallbackencoding}, else ISO-8859-1. */
    public String text(byte[] bytes) {
        return TextDecoding.decode(bytes, fallback);
    }

    /** Resolves by revision number only; out of range gives {@code UNKNOWN}, a hidden revision gives {@code HIDDEN}. */
    public Resolved resolveNumber(long n) throws IOException {
        Resolved r = byNumber(Long.toString(n));
        if (r == null) {
            throw unknown(Long.toString(n));
        }
        return r;
    }

    /** Resolves by name only (bookmark, tag, branch); {@code UNKNOWN} if there is none. */
    public Resolved resolveName(String name) throws IOException {
        Resolved r = byName(name);
        if (r == null) {
            throw unknown(name);
        }
        return r;
    }

    /** Resolves one node in this scope. The null node gives {@code rev == -1}; a missing node or a secret one in the default scope gives {@code UNKNOWN}; a hidden one gives {@code HIDDEN}. */
    public Resolved resolveNode(byte[] node) throws IOException {
        if (Arrays.equals(node, ZERO)) {
            return new Resolved(-1, ZERO.clone());
        }
        int r = cl.find(node);
        String shown = HexFormat.of().formatHex(node);
        if (r < 0 || unseenSecret(r)) {
            throw unknown(shown);
        }
        if (hiddenHere(r)) {
            throw hidden(shown, r);
        }
        return new Resolved(r, node.clone());
    }

    /**
     * Lazily iterates {@code ::B} minus several {@code ::A} in descending revision order.
     *
     * @param b revision whose ancestors (inclusive) are listed
     * @param excludes revisions whose ancestors (inclusive) are removed; negative entries are ignored
     * @return iterator over revision numbers
     */
    public java.util.PrimitiveIterator.OfInt range(int b, int[] excludes) {
        BitSet excl = new BitSet();
        for (int a : excludes) {
            if (a >= 0) {
                excl.or(ancestors(cl, a));
            }
        }
        return new AncestorIter(b, excl);
    }

    /**
     * Resolves a name using only the index, without any scope: {@code tip}, {@code null}, a revision number, a full node or a
     * hex prefix. Hidden and secret changesets are not filtered.
     *
     * @return the node, or {@code null} if nothing matches
     * @throws QueryException {@code AMBIGUOUS} if a prefix matches several changesets
     */
    public static byte[] revlogResolve(RepoState state, String spec) throws IOException {
        Revlog cl = state.revlog();
        if (spec.equals("tip")) {
            return cl.count() == 0 ? ZERO.clone() : cl.node(cl.count() - 1);
        }
        if (spec.equals("null")) {
            return ZERO.clone();
        }
        int len = spec.length();
        int i = len > 0 && spec.charAt(0) == '-' ? 1 : 0;
        boolean number = i < len && len - i <= 18;
        for (int k = i; number && k < len; k++) {
            number = spec.charAt(k) >= '0' && spec.charAt(k) <= '9';
        }
        if (number && !(spec.charAt(i) == '0' && (len - i > 1 || i == 1))) {
            long n = Long.parseLong(spec);
            long rev = n >= 0 ? (n < cl.count() ? n : -1) : (cl.count() + n >= 0 ? cl.count() + n : -1);
            if (rev >= 0) {
                return cl.node((int) rev);
            }
        }
        if (len == 40 && isHex(spec)) {
            byte[] node = HexFormat.of().parseHex(spec);
            if (Arrays.equals(node, ZERO)) {
                return ZERO.clone();
            }
            int r = cl.find(node);
            if (r >= 0) {
                return node;
            }
        }
        if (len == 0 || len > 40 || !isHex(spec)) {
            return null;
        }
        String lower = spec.toLowerCase(Locale.ROOT);
        int[] revs = cl.findByPrefix(lower);
        boolean nullMatches = lower.chars().allMatch(c -> c == '0');
        int total = revs.length + (nullMatches ? 1 : 0);
        if (total > 1) {
            throw new QueryException(HgErrorKind.AMBIGUOUS, "ambiguous revision identifier: " + spec);
        }
        if (total == 0) {
            return null;
        }
        return revs.length == 0 ? ZERO.clone() : cl.node(revs[0]);
    }

    private static boolean isHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!HexFormat.isHexDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static QueryException unknown(String spec) {
        return new QueryException(HgErrorKind.UNKNOWN, "unknown revision '" + spec + "'");
    }

    /** Error for a hidden revision named exactly as given (a message of two lines: the text and the hint). */
    private QueryException hidden(String spec, int rev) throws IOException {
        return HiddenText.error(st, rev, spec, secret);
    }

    // ---- files and manifest ----

    /**
     * One manifest entry.
     *
     * @param path path bytes
     * @param nodeHex filelog node as hex
     * @param flag {@code x}, {@code l}, or 0 if there is none
     */
    public record FileEntry(byte[] path, String nodeHex, char flag) {}

    /**
     * Entry of one path.
     *
     * @param folder {@code true} if the path is a folder
     * @param kind {@code f} regular file, {@code x} executable, {@code l} symlink, {@code d} folder
     * @param nodeHex filelog node as hex; empty for a folder
     */
    public record PathEntryInfo(boolean folder, char kind, String nodeHex) {}

    /**
     * Item of a folder tree.
     *
     * @param key full path bytes; a folder key ends with {@code /}
     * @param kind {@code d} folder, otherwise the file kind
     * @param size size in bytes; -1 for a folder or if sizes were not requested
     * @param nodeHex filelog node as hex; empty for a folder
     */
    public record TreeItem(byte[] key, char kind, long size, String nodeHex) {}

    /**
     * Information about one changeset.
     *
     * @param node node bytes
     * @param p1 first parent node (null node if none)
     * @param p2 second parent node (null node if none)
     * @param user author bytes
     * @param time commit time in seconds since the epoch
     * @param tz time zone offset in seconds
     * @param files changed files
     * @param description description bytes
     * @param branch branch name decoded as text
     * @param branchBytes branch name bytes; {@code default} if no branch is recorded
     * @param phase {@code public}, {@code draft} or {@code secret}
     * @param obsolete {@code true} if the changeset is obsolete
     * @param extra extra fields of the changeset
     */
    public record Info(byte[] node, byte[] p1, byte[] p2, byte[] user, long time, int tz, List<byte[]> files,
            byte[] description, String branch, byte[] branchBytes, String phase, boolean obsolete,
            List<ExtraEntry> extra) {}

    /**
     * Copy source of a file revision.
     *
     * @param path source path bytes
     * @param nodeHex source filelog node as hex
     */
    public record CopyInfo(byte[] path, String nodeHex) {}

    ManifestText mf(int rev) throws IOException {
        if (rev < 0) {
            return new ManifestText(new byte[0]);
        }
        return st.manifest(rev);
    }

    /**
     * Lists the files of a revision, sorted by unsigned path bytes.
     *
     * @param rev revision number
     * @return an iterable; every iteration starts again from the beginning. An I/O error while iterating is thrown as
     *     {@link java.io.UncheckedIOException}
     * @throws IOException if the manifest cannot be read
     * @implNote Entries are created one by one as they are read and the whole list is never held on the heap; processing memory
     *     stays within a small multiple of the manifest text size.
     */
    public Iterable<FileEntry> manifest(int rev) throws IOException {
        ManifestText m = mf(rev);
        return () -> new Iterator<FileEntry>() {
            private int line;
            private int n;

            @Override
            public boolean hasNext() {
                return line < m.length();
            }

            @Override
            public FileEntry next() {
                if (line >= m.length()) {
                    throw new NoSuchElementException();
                }
                if ((++n & (POLL_EVERY - 1)) == 0) {
                    StopCheck.poll();
                }
                FileEntry e = new FileEntry(m.path(line), m.nodeHex(line), m.flag(line));
                line = m.next(line);
                return e;
            }
        };
    }

    /** Converts a text path to bytes: UTF-8 if that form is in the manifest (as a file or a folder); otherwise ISO-8859-1 if the text has only characters up to U+00FF and that form is present; otherwise UTF-8. */
    public byte[] pathBytes(int rev, String path) throws IOException {
        byte[] utf8 = path.getBytes(StandardCharsets.UTF_8);
        if (rev < 0 || exists(mf(rev), utf8)) {
            return utf8;
        }
        boolean latin = path.chars().allMatch(c -> c <= 0xff);
        if (latin) {
            byte[] iso = path.getBytes(StandardCharsets.ISO_8859_1);
            if (exists(mf(rev), iso)) {
                return iso;
            }
        }
        return utf8;
    }

    private static boolean exists(ManifestText m, byte[] path) {
        if (m.find(path) >= 0) {
            return true;
        }
        byte[] prefix = Arrays.copyOf(path, path.length + 1);
        prefix[path.length] = '/';
        int line = m.lowerBound(prefix);
        return line < m.length() && m.startsWith(line, prefix);
    }

    /**
     * Returns the entry of a file or folder.
     *
     * @throws QueryException {@code UNKNOWN} if the path does not exist in the revision (also for an empty path or a trailing
     *     {@code /})
     */
    public PathEntryInfo entry(int rev, byte[] path) throws IOException {
        if (rev < 0 || path.length == 0 || path[path.length - 1] == '/') {
            throw notFound(path);
        }
        ManifestText m = mf(rev);
        int line = m.find(path);
        if (line >= 0) {
            char f = m.flag(line);
            return new PathEntryInfo(false, f == 0 ? 'f' : f, m.nodeHex(line));
        }
        byte[] prefix = Arrays.copyOf(path, path.length + 1);
        prefix[path.length] = '/';
        int first = m.lowerBound(prefix);
        if (first < m.length() && m.startsWith(first, prefix)) {
            return new PathEntryInfo(true, 'd', "");
        }
        throw notFound(path);
    }

    private static QueryException notFound(byte[] path) {
        return new QueryException(HgErrorKind.UNKNOWN, "no such file in the revision");
    }

    /**
     * Streams the content of a file (plain, LFS or largefile) to {@code out}.
     *
     * @param rev revision number
     * @param path path bytes (for a largefile, the large file's own path)
     * @param out destination; not closed
     * @return number of bytes written
     * @throws IOException on failure
     * @throws QueryException {@code UNKNOWN} for a missing path, {@code NOT_A_FILE} for a folder, {@code LFS_MISSING} for a
     *     missing object
     * @implNote Length and hash are verified while reading; a mismatch is {@code CORRUPT} at the end of the stream. The
     *     deadline and interruption are checked on every write.
     */
    public long cat(int rev, byte[] path, java.io.OutputStream out) throws IOException {
        HeapInjection.point("cat.copy");
        StopCheck.poll();
        Located f = locate(rev, path);
        java.io.OutputStream sink = out instanceof PollingOut ? out : new PollingOut(out);
        if (f.largefile) {
            return FileContents.copyLargefile(st, f.storedPath, f.nodeHex, path, sink);
        }
        return FileContents.copy(st, f.storedPath, f.nodeHex, path, sink);
    }

    /** Output that checks the deadline and interruption on every write (a plain pass-through outside deadline-aware commands). */
    private static final class PollingOut extends java.io.FilterOutputStream {
        PollingOut(java.io.OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            StopCheck.poll();
            out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            StopCheck.poll();
            out.write(b, off, len);
        }
    }

    /** Interval, in steps, at which long loops check the deadline (a power of two). */
    private static final int POLL_EVERY = 1024;

    /** Content length; for LFS the size from the pointer, so the body is not read. */
    public long size(int rev, byte[] path) throws IOException {
        Located f = locate(rev, path);
        if (f.largefile) {
            return FileContents.largefileSize(st, f.storedPath, f.nodeHex, path);
        }
        return sizeOf(f.storedPath, f.nodeHex, path);
    }

    /**
     * Upper bound of the content length, for callers that only compare against a limit: for a plain revision the stored length
     * from the index (before the metadata header is removed, so the delta chain is not followed to detect the header); for LFS
     * and largefiles the same as {@link #size}.
     */
    public long sizeBound(int rev, byte[] path) throws IOException {
        Located f = locate(rev, path);
        if (f.largefile) {
            return FileContents.largefileSize(st, f.storedPath, f.nodeHex, path);
        }
        Filelog fl = st.filelog(f.storedPath);
        int frev = fl.revlog().find(HexFormat.of().parseHex(f.nodeHex));
        if (frev < 0 || fl.revlog().fullLength(frev) < 0 || FileContents.isLfs(st, fl.revlog(), frev)) {
            return sizeOf(f.storedPath, f.nodeHex, path);
        }
        return fl.revlog().fullLength(frev);
    }

    private long sizeOf(byte[] storedPath, String nodeHex, byte[] shown) throws IOException {
        Filelog fl = st.filelog(storedPath);
        int frev = fl.revlog().find(HexFormat.of().parseHex(nodeHex));
        if (frev < 0) {
            throw new io.github.search5.hg4j.internal.error.RepoFormatException(HgErrorKind.CORRUPT,
                    "a file revision named by a manifest is missing");
        }
        if (FileContents.isLfs(st, fl.revlog(), frev)) {
            return FileContents.pointer(fl.revlog(), frev, shown).size();
        }
        return FileContents.plainSize(fl, frev);
    }

    private record Located(byte[] storedPath, String nodeHex, boolean largefile) {}

    private Located locate(int rev, byte[] path) throws IOException {
        if (rev < 0) {
            throw notFound(path);
        }
        ManifestText m = mf(rev);
        int line = m.find(path);
        if (line >= 0) {
            return new Located(path, m.nodeHex(line), false);
        }
        if (st.repo().requirements().contains("largefiles")) {
            byte[] standin = io.github.search5.hg4j.internal.lfs.Standin.standinPath(path);
            int sl = m.find(standin);
            if (sl >= 0) {
                return new Located(standin, m.nodeHex(sl), true);
            }
        }
        if (exists(m, path)) {
            throw new QueryException(HgErrorKind.NOT_A_FILE, "not a file: a folder cannot be read as a file");
        }
        throw notFound(path);
    }

    /** Returns the missing LFS object or large file needed to read this file, or {@code null} if it is present or the file is a plain one. */
    public QueryException.MissingObject missingObject(int rev, byte[] path) throws IOException {
        Located f = locate(rev, path);
        io.github.search5.hg4j.internal.revlog.Filelog fl = st.filelog(f.storedPath());
        int frev = fl.revlog().find(HexFormat.of().parseHex(f.nodeHex()));
        if (frev < 0) {
            return null;
        }
        String shown = io.github.search5.hg4j.internal.common.TextDecoding.decode(path, java.nio.charset.StandardCharsets.ISO_8859_1);
        if (f.largefile()) {
            if (FileContents.isLfs(st, fl.revlog(), frev)) {
                FileContents.Pointer p = FileContents.pointer(fl.revlog(), frev, path);
                if (!Files.exists(io.github.search5.hg4j.internal.lfs.LfsObjectDir.of(st.repo().layout()).path(p.oid()))) {
                    return new QueryException.MissingObject(shown, p.oid(), p.size(), false);
                }
            }
            String hash = FileContents.standinHash(st, fl, frev, path);
            return Files.exists(io.github.search5.hg4j.internal.lfs.LargefileDir.of(st.repo().layout()).path(hash)) ? null
                    : new QueryException.MissingObject(shown, hash, -1, true);
        }
        if (FileContents.isLfs(st, fl.revlog(), frev)) {
            FileContents.Pointer p = FileContents.pointer(fl.revlog(), frev, path);
            return Files.exists(io.github.search5.hg4j.internal.lfs.LfsObjectDir.of(st.repo().layout()).path(p.oid())) ? null
                    : new QueryException.MissingObject(shown, p.oid(), p.size(), false);
        }
        return null;
    }

    /**
     * Lists a folder tree and returns all items at once (see {@link #treeIterator}).
     *
     * @param rev revision number
     * @param folderIn folder path; empty for the root
     * @param depth levels to list; 0 for no limit
     * @param afterKey only items with a key greater than this are listed (for paging); empty for none
     * @param max largest number of items; negative for all
     * @param sizes whether to fill file sizes
     */
    public List<TreeItem> tree(int rev, byte[] folderIn, int depth, byte[] afterKey, int max, boolean sizes)
            throws IOException {
        List<TreeItem> out = new ArrayList<>();
        try {
            treeIterator(rev, folderIn, depth, afterKey, max, sizes).forEachRemaining(out::add);
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
        return out;
    }

    /**
     * Lists a folder tree lazily: the input is checked in this call and items are built when taken.
     *
     * @param rev revision number
     * @param folderIn folder path; empty for the root
     * @param depth levels to list; 0 for no limit
     * @param afterKey only items with a key greater than this are listed (for paging); empty for none
     * @param max largest number of items; negative for all
     * @param sizes whether to fill file sizes
     * @return iterator; a read error while building an item is thrown as {@link java.io.UncheckedIOException}
     * @throws IOException on read failure
     * @throws QueryException {@code UNKNOWN} for a missing folder or an invalid path, {@code NOT_A_FOLDER} for a file
     * @implNote Heap does not grow with the number of items: only one manifest text and a few folder levels are held. An
     *     {@code afterKey} inside the prefix resumes right after that key, because earlier folder items are not greater than the
     *     key and cannot repeat.
     */
    public java.util.Iterator<TreeItem> treeIterator(int rev, byte[] folderIn, int depth, byte[] afterKey, int max, boolean sizes)
            throws IOException {
        byte[] folder = folderIn;
        if (folder.length > 0 && folder[folder.length - 1] == '/') {
            folder = Arrays.copyOf(folder, folder.length - 1);
        }
        if (folder.length > 0 && (folder[0] == '/' || hasBadComponent(folder))) {
            throw notFound(folder);
        }
        if (rev < 0 && folder.length > 0) {
            throw notFound(folder);
        }
        ManifestText m = mf(rev);
        byte[] prefix = folder;
        if (folder.length > 0) {
            prefix = Arrays.copyOf(folder, folder.length + 1);
            prefix[folder.length] = '/';
        }
        int start = m.lowerBound(prefix);
        boolean any = start < m.length() && m.startsWith(start, prefix);
        if (folder.length > 0 && !any) {
            if (m.find(folder) >= 0) {
                throw new QueryException(HgErrorKind.NOT_A_FOLDER, "not a folder");
            }
            throw notFound(folder);
        }
        int line = start;
        // Resume: if the key is inside the prefix, start at that key (earlier folder items are not greater than the key and do not repeat).
        if (afterKey.length > 0 && Arrays.compareUnsigned(afterKey, prefix) > 0) {
            line = Math.max(line, m.lowerBound(afterKey));
            // Resuming at a folder key: everything below that folder is greater than the key, so it is scanned as usual.
        }
        return new TreeIter(m, prefix, afterKey, depth, max, sizes, line);
    }

    private final class TreeIter implements java.util.Iterator<TreeItem> {
        private final ManifestText m;
        private final byte[] prefix;
        private final byte[] afterKey;
        private final int depth;
        private final int max;
        private final boolean sizes;
        private int line;
        private final List<byte[]> prevFolders = new ArrayList<>();
        private final java.util.ArrayDeque<TreeItem> pending = new java.util.ArrayDeque<>();
        private int produced;
        private long steps;
        private boolean done;

        TreeIter(ManifestText m, byte[] prefix, byte[] afterKey, int depth, int max, boolean sizes, int line) {
            this.m = m;
            this.prefix = prefix;
            this.afterKey = afterKey;
            this.depth = depth;
            this.max = max;
            this.sizes = sizes;
            this.line = line;
            this.done = max == 0;
        }

        @Override
        public boolean hasNext() {
            fill();
            return !pending.isEmpty();
        }

        @Override
        public TreeItem next() {
            fill();
            TreeItem item = pending.poll();
            if (item == null) {
                throw new java.util.NoSuchElementException();
            }
            produced++;
            if (max >= 0 && produced >= max) {
                done = true;
                pending.clear();
            }
            return item;
        }

        private void fill() {
            try {
                while (pending.isEmpty() && !done) {
                    if ((++steps & (POLL_EVERY - 1)) == 0) {
                        StopCheck.poll();
                    }
                    if (line >= m.length() || !m.startsWith(line, prefix)) {
                        done = true;
                        return;
                    }
                    step();
                }
            } catch (IOException e) {
                done = true;
                throw new java.io.UncheckedIOException(e);
            }
        }

        /** Processes one manifest line and puts its folder items and file item into {@code pending}. */
        private void step() throws IOException {
            byte[] path = m.path(line);
            int relStart = prefix.length;
            // folder levels of the relative path
            List<Integer> slashes = new ArrayList<>();
            for (int i = relStart; i < path.length; i++) {
                if (path[i] == '/') {
                    slashes.add(i);
                }
            }
            int level = slashes.size() + 1;
            // folder items: level k (1..slashes.size()), and k <= depth if depth is not 0
            for (int k = 1; k <= slashes.size(); k++) {
                if (depth != 0 && k > depth) {
                    break;
                }
                int end = slashes.get(k - 1) + 1;
                byte[] key = Arrays.copyOfRange(path, 0, end);
                if (k <= prevFolders.size() && Arrays.equals(prevFolders.get(k - 1), key)) {
                    continue;
                }
                while (prevFolders.size() >= k) {
                    prevFolders.remove(prevFolders.size() - 1);
                }
                prevFolders.add(key);
                if (Arrays.compareUnsigned(key, afterKey) > 0) {
                    pending.add(new TreeItem(key, 'd', -1, ""));
                }
            }
            if (depth == 0 || level <= depth) {
                if (Arrays.compareUnsigned(path, afterKey) > 0) {
                    char f = m.flag(line);
                    long size = sizes ? sizeOf(path, m.nodeHex(line), path) : -1;
                    pending.add(new TreeItem(path, f == 0 ? 'f' : f, size, m.nodeHex(line)));
                }
                line = m.next(line);
            } else {
                // Skip items below the depth limit: jump past the last line of this folder (level depth).
                byte[] folderKey = prevFolders.size() >= depth ? prevFolders.get(depth - 1) : null;
                if (folderKey == null) {
                    line = m.next(line);
                } else {
                    byte[] after = folderKey.clone();
                    after[after.length - 1] = '0'; // the character after '/'
                    line = Math.max(m.next(line), m.lowerBound(after));
                }
            }
        }
    }

    private static boolean hasBadComponent(byte[] folder) {
        int start = 0;
        for (int i = 0; i <= folder.length; i++) {
            if (i == folder.length || folder[i] == '/') {
                int len = i - start;
                if (len == 0 || len == 1 && folder[start] == '.' || len == 2 && folder[start] == '.' && folder[start + 1] == '.') {
                    return true;
                }
                start = i + 1;
            }
        }
        return false;
    }

    /**
     * Returns information about a changeset.
     *
     * @throws QueryException {@code UNKNOWN} if the revision does not exist or is not visible in this scope
     */
    public Info info(int rev) throws IOException {
        if (rev < 0 || rev >= cl.count() || !visible(rev)) {
            throw new QueryException(HgErrorKind.UNKNOWN, "unknown revision");
        }
        ChangesetData d = st.changelog().read(rev);
        byte[] branchBytes = "default".getBytes(StandardCharsets.US_ASCII);
        for (ExtraEntry e : d.extra()) {
            if (Arrays.equals(e.key(), "branch".getBytes(StandardCharsets.US_ASCII))) {
                branchBytes = e.value();
            }
        }
        int ph = st.phases()[rev];
        String phase = ph == 0 ? "public" : ph == 1 ? "draft" : "secret";
        return new Info(cl.node(rev), nodeOf(cl, cl.p1(rev)), nodeOf(cl, cl.p2(rev)), d.user(), d.time(), d.tz(), d.files(),
                d.description(), TextDecoding.decode(branchBytes, fallback), branchBytes, phase, st.isObsolete(rev),
                d.extra());
    }

    /**
     * Returns the copy source recorded for a file at a revision.
     *
     * @return the source, or {@code null} if the file revision records no copy
     * @throws QueryException {@code UNKNOWN} if the file is not in the revision
     */
    public CopyInfo copySource(int rev, byte[] path) throws IOException {
        if (rev < 0) {
            throw notFound(path);
        }
        ManifestText m = mf(rev);
        int line = m.find(path);
        if (line < 0) {
            throw notFound(path);
        }
        Filelog fl = st.filelog(path);
        int frev = fl.revlog().find(HexFormat.of().parseHex(m.nodeHex(line)));
        if (frev < 0) {
            throw new io.github.search5.hg4j.internal.error.RepoFormatException(HgErrorKind.CORRUPT,
                    "a file revision named by a manifest is missing");
        }
        Map<String, String> md = fl.metadata(frev);
        String copy = md.get("copy");
        String copyrev = md.get("copyrev");
        if (copy == null || copyrev == null) {
            return null;
        }
        return new CopyInfo(copy.getBytes(StandardCharsets.UTF_8), copyrev);
    }

    /**
     * Returns the set of all ancestors of {@code rev}, including itself, as a bit set; an empty set for {@code rev == -1}.
     *
     * @throws IndexOutOfBoundsException if {@code rev} is not in the changelog
     */
    public static BitSet ancestors(Revlog cl, int rev) {
        if (rev >= cl.count()) {
            throw new IndexOutOfBoundsException("revision " + rev + " is out of range");
        }
        BitSet reach = new BitSet(Math.max(rev + 1, 0));
        if (rev < 0) {
            return reach;
        }
        reach.set(rev);
        for (int r = rev; r >= 0; r--) {
            if ((r & (POLL_EVERY - 1)) == 0) {
                StopCheck.poll();
            }
            if (reach.get(r)) {
                int p1 = cl.p1(r);
                int p2 = cl.p2(r);
                if (p1 >= 0) {
                    reach.set(p1);
                }
                if (p2 >= 0) {
                    reach.set(p2);
                }
            }
        }
        return reach;
    }

    // ---- history queries ----

    /** Iterator that lazily yields the ancestors, including the start, in descending revision order; changeset bodies are not read. */
    private final class AncestorIter implements java.util.PrimitiveIterator.OfInt {
        private final BitSet reach;
        private final BitSet exclude;
        private int r;
        private int pending = -2;

        AncestorIter(int start, BitSet exclude) {
            this.reach = new BitSet(Math.max(start + 1, 1));
            this.exclude = exclude;
            if (start >= 0) {
                reach.set(start);
            }
            this.r = start;
        }

        private void advance() {
            while (pending == -2) {
                if (r < 0) {
                    pending = -1;
                    return;
                }
                int cur = r--;
                if ((cur & (POLL_EVERY - 1)) == 0) {
                    StopCheck.poll();
                }
                if (reach.get(cur)) {
                    int p1 = cl.p1(cur);
                    int p2 = cl.p2(cur);
                    if (p1 >= 0) {
                        reach.set(p1);
                    }
                    if (p2 >= 0) {
                        reach.set(p2);
                    }
                    if (exclude == null || !exclude.get(cur)) {
                        pending = cur;
                    }
                }
            }
        }

        @Override
        public boolean hasNext() {
            advance();
            return pending >= 0;
        }

        @Override
        public int nextInt() {
            advance();
            if (pending < 0) {
                throw new java.util.NoSuchElementException();
            }
            int v = pending;
            pending = -2;
            return v;
        }
    }

    /**
     * Lists {@code reverse(::R)} in descending order, optionally limited to changesets that touch a path and optionally
     * following renames.
     *
     * @param rev starting revision
     * @param path file or folder path; {@code null} or empty for no path condition
     * @param follow follow the file history across recorded copies and renames
     * @return iterator over revision numbers; a read error while iterating is thrown as {@link java.io.UncheckedIOException}
     * @throws IOException if the manifest cannot be read
     */
    public java.util.PrimitiveIterator.OfInt log(int rev, byte[] path, boolean follow) throws IOException {
        if (rev < 0) {
            return new AncestorIter(-1, null);
        }
        if (path == null || path.length == 0) {
            return new AncestorIter(rev, null);
        }
        if (follow) {
            BitSet set = followRevs(rev, path);
            BitSet anc = ancestors(cl, rev);
            set.and(anc);
            return descending(set);
        }
        byte[] prefix = Arrays.copyOf(path, path.length + 1);
        prefix[path.length] = '/';
        AncestorIter all = new AncestorIter(rev, null);
        return new java.util.PrimitiveIterator.OfInt() {
            private int pending = -1;

            private void fill() {
                while (pending < 0 && all.hasNext()) {
                    int r = all.nextInt();
                    StopCheck.poll();
                    try {
                        for (byte[] f : st.changelog().read(r).files()) {
                            if (Arrays.equals(f, path) || startsWith(f, prefix)) {
                                pending = r;
                                break;
                            }
                        }
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
            }

            @Override
            public boolean hasNext() {
                fill();
                return pending >= 0;
            }

            @Override
            public int nextInt() {
                fill();
                if (pending < 0) {
                    throw new java.util.NoSuchElementException();
                }
                int v = pending;
                pending = -1;
                return v;
            }
        };
    }

    private static boolean startsWith(byte[] b, byte[] prefix) {
        return b.length >= prefix.length && Arrays.equals(b, 0, prefix.length, prefix, 0, prefix.length);
    }

    private static java.util.PrimitiveIterator.OfInt descending(BitSet set) {
        return new java.util.PrimitiveIterator.OfInt() {
            private int next = set.length() - 1;

            @Override
            public boolean hasNext() {
                return next >= 0;
            }

            @Override
            public int nextInt() {
                if (next < 0) {
                    throw new java.util.NoSuchElementException();
                }
                int v = next;
                next = set.previousSetBit(next - 1);
                return v;
            }
        };
    }

    /** Changeset numbers in the filelog history of a file (or of the files below a folder), followed through copy sources. */
    private BitSet followRevs(int rev, byte[] path) throws IOException {
        ManifestText m = mf(rev);
        BitSet out = new BitSet();
        int line = m.find(path);
        if (line >= 0) {
            traceHistory(path, m.nodeHex(line), out);
            return out;
        }
        byte[] prefix = Arrays.copyOf(path, path.length + 1);
        prefix[path.length] = '/';
        for (int l = m.lowerBound(prefix); l < m.length() && m.startsWith(l, prefix); l = m.next(l)) {
            traceHistory(m.path(l), m.nodeHex(l), out);
        }
        return out;
    }

    private void traceHistory(byte[] startPath, String startNodeHex, BitSet out) throws IOException {
        java.util.ArrayDeque<Object[]> work = new java.util.ArrayDeque<>();
        work.add(new Object[] {startPath, HexFormat.of().parseHex(startNodeHex)});
        Set<String> seen = new HashSet<>();
        long traced = 0;
        while (!work.isEmpty()) {
            StopCheck.poll();
            Object[] w = work.pop();
            byte[] name = (byte[]) w[0];
            byte[] node = (byte[]) w[1];
            Filelog fl = st.filelog(name);
            Revlog rl = fl.revlog();
            int fr = rl.find(node);
            while (fr >= 0 && seen.add(new String(name, StandardCharsets.ISO_8859_1) + "@" + fr)) {
                if ((++traced & (POLL_EVERY - 1)) == 0) {
                    StopCheck.poll();
                }
                int link = rl.linkRev(fr);
                if (link >= 0 && link < cl.count()) { // a linkrev out of range counts as no revision
                    out.set(link);
                }
                // A copy record exists only on revisions without a first parent, so the metadata is read only then.
                Map<String, String> md = rl.p1(fr) < 0 ? fl.metadata(fr) : Map.of();
                String copy = md.get("copy");
                String copyrev = md.get("copyrev");
                if (copy != null && copyrev != null) {
                    work.add(new Object[] {copy.getBytes(StandardCharsets.UTF_8), HexFormat.of().parseHex(copyrev)});
                }
                int p1 = rl.p1(fr);
                int p2 = rl.p2(fr);
                if (p2 >= 0) {
                    work.add(new Object[] {name, rl.node(p2)});
                }
                fr = p1;
            }
        }
    }

    /** Lists {@code reverse(::B - ::A)} in descending order; for {@code a == -1} all ancestors of B. */
    public java.util.PrimitiveIterator.OfInt range(int a, int b) {
        BitSet excl = a >= 0 ? ancestors(cl, a) : new BitSet();
        return new AncestorIter(b, excl);
    }

    /**
     * Last change of one direct entry of a folder.
     *
     * @param name entry name (no path)
     * @param node node of the last changeset that changed the entry
     */
    public record LastChange(byte[] name, byte[] node) {}

    /** For every direct entry of a folder, the last changeset that changed it, found in one walk back through history; sorted by unsigned name bytes. */
    public List<LastChange> lastChange(int rev, byte[] folderIn) throws IOException {
        byte[] folder = folderIn;
        if (folder.length > 0 && folder[folder.length - 1] == '/') {
            folder = Arrays.copyOf(folder, folder.length - 1);
        }
        byte[] prefix = folder.length == 0 ? new byte[0] : Arrays.copyOf(folder, folder.length + 1);
        if (folder.length > 0) {
            prefix[folder.length] = '/';
        }
        ManifestText m = mf(rev);
        java.util.TreeMap<byte[], Integer> found = new java.util.TreeMap<>(Arrays::compareUnsigned);
        for (int l = m.lowerBound(prefix); l < m.length() && m.startsWith(l, prefix); l = m.next(l)) {
            byte[] p = m.path(l);
            found.put(child(p, prefix.length), -1);
        }
        int left = found.size();
        if (left > 0) {
            AncestorIter it = new AncestorIter(rev, null);
            while (left > 0 && it.hasNext()) {
                int r = it.nextInt();
                StopCheck.poll();
                for (byte[] f : st.changelog().read(r).files()) {
                    if (startsWith(f, prefix) && f.length > prefix.length) {
                        byte[] c = child(f, prefix.length);
                        Integer cur = found.get(c);
                        if (cur != null && cur == -1) {
                            found.put(c, r);
                            left--;
                        }
                    }
                }
            }
        }
        List<LastChange> out = new ArrayList<>();
        for (Map.Entry<byte[], Integer> e : found.entrySet()) {
            if (e.getValue() >= 0) {
                out.add(new LastChange(e.getKey(), cl.node(e.getValue())));
            }
        }
        return out;
    }

    private static byte[] child(byte[] path, int from) {
        int end = from;
        while (end < path.length && path[end] != '/') {
            end++;
        }
        return Arrays.copyOfRange(path, from, end);
    }

    // ---- status ----

    /**
     * One changed file.
     *
     * @param status {@code A} added, {@code M} modified, {@code R} removed
     * @param path path bytes
     * @param copySource copy source path, or {@code null}
     * @param oldKind file kind on the old side; 0 if absent
     * @param newKind file kind on the new side; 0 if absent
     */
    public record StatusItem(char status, byte[] path, byte[] copySource, char oldKind, char newKind) {}

    /** Lists the files changed from A to B (sorted by unsigned path bytes) with their copy sources. */
    public List<StatusItem> status(int a, int b) throws IOException {
        return statusAcross(this, a, this, b);
    }

    /**
     * Lists the changes between two revisions that may belong to different repositories: A is a changeset of {@code qa}, B one
     * of {@code qb}, and the result is what {@link #status} gives after the two repositories are merged into one history
     * (copy sources come from {@link #copiesAcross}). For the same repository it equals {@link #status}.
     *
     * @throws QueryException {@code TIMEOUT} or {@code CANCELLED} if the deadline passed or the call was cancelled
     */
    public static List<StatusItem> statusAcross(Query qa, int a, Query qb, int b) throws IOException {
        StopCheck.check();
        ManifestText ma = qa.mf(a);
        ManifestText mb = qb.mf(b);
        // copy sources: the path on the A side reached by following the copy records between A and B
        Map<GlobalTags.Key, byte[]> copies = copiesAcross(qa, a, qb, b);
        List<StatusItem> out = new ArrayList<>();
        int la = 0;
        int lb = 0;
        long walked = 0;
        while (la < ma.length() || lb < mb.length()) {
            if ((++walked & (POLL_EVERY - 1)) == 0) {
                StopCheck.poll();
            }
            int cmp;
            if (la >= ma.length()) {
                cmp = 1;
            } else if (lb >= mb.length()) {
                cmp = -1;
            } else {
                cmp = Arrays.compareUnsigned(ma.path(la), mb.path(lb));
            }
            if (cmp < 0) {
                out.add(new StatusItem('R', ma.path(la), null, kindOf(ma, la), (char) 0));
                la = ma.next(la);
            } else if (cmp > 0) {
                byte[] p = mb.path(lb);
                out.add(new StatusItem('A', p, copies.get(new GlobalTags.Key(p)), (char) 0, kindOf(mb, lb)));
                lb = mb.next(lb);
            } else {
                if (!ma.nodeHex(la).equals(mb.nodeHex(lb)) || ma.flag(la) != mb.flag(lb)) {
                    byte[] p = mb.path(lb);
                    out.add(new StatusItem('M', p, copies.get(new GlobalTags.Key(p)), kindOf(ma, la), kindOf(mb, lb)));
                }
                la = ma.next(la);
                lb = mb.next(lb);
            }
        }
        return out;
    }

    private static char kindOf(ManifestText m, int line) {
        char f = m.flag(line);
        return f == 0 ? 'f' : f;
    }

    /** Maps a B-side file name to its A-side source name. If A is an ancestor of B, copies are followed forward; in the opposite case backward; if the revisions diverged, through their common ancestor. */
    Map<GlobalTags.Key, byte[]> copies(int a, int b, ManifestText ma, ManifestText mb) throws IOException {
        if (a < 0 || b < 0 || a == b) {
            return Map.of();
        }
        BitSet ancA = ancestors(cl, a);
        BitSet ancB = ancestors(cl, b);
        if (ancB.get(a)) {
            return forwardCopies(ancA, ma, mb, true);
        }
        if (ancA.get(b)) {
            return backwardCopies(ancB, mb, ma, true);
        }
        BitSet both = (BitSet) ancA.clone();
        both.and(ancB);
        int base = commonAncestor(both);
        if (base < 0) {
            return forwardCopies(new BitSet(), ma, mb);
        }
        ManifestText mg = mf(base);
        BitSet ancG = ancestors(cl, base);
        Map<GlobalTags.Key, byte[]> direct = new LinkedHashMap<>();
        Map<GlobalTags.Key, byte[]> gb = forwardCopies(ancG, mg, mb, true, ma, direct);
        return withDirect(combine(mg, ma, mb, gb, forwardCopies(ancG, mg, ma), backwardCopies(ancG, mg, ma, false)), direct);
    }

    /**
     * Copy map for two revisions of different repositories: a changeset with the same node on both sides counts as the same one,
     * and ancestry and the common ancestor are decided as if the histories were merged. If the histories are not connected,
     * copies are followed forward in B's history only.
     */
    static Map<GlobalTags.Key, byte[]> copiesAcross(Query qa, int a, Query qb, int b) throws IOException {
        ManifestText ma = qa.mf(a);
        ManifestText mb = qb.mf(b);
        if (qa.st == qb.st) {
            return qb.copies(a, b, ma, mb);
        }
        if (a < 0 || b < 0) {
            return Map.of();
        }
        BitSet ancAinA = ancestors(qa.cl, a);
        BitSet ancBinB = ancestors(qb.cl, b);
        int aInB = qb.cl.find(qa.cl.node(a));
        if (aInB >= 0 && ancBinB.get(aInB)) {
            return qb.forwardCopies(ancestors(qb.cl, aInB), ma, mb, true);
        }
        int bInA = qa.cl.find(qb.cl.node(b));
        if (bInA >= 0 && ancAinA.get(bInA)) {
            return qa.backwardCopies(ancestors(qa.cl, bInA), mb, ma, true);
        }
        BitSet both = new BitSet();
        for (int r = ancBinB.nextSetBit(0); r >= 0; r = ancBinB.nextSetBit(r + 1)) {
            int ra = qa.cl.find(qb.cl.node(r));
            if (ra >= 0 && ancAinA.get(ra)) {
                both.set(r);
            }
        }
        int baseB = qb.commonAncestor(both);
        if (baseB < 0) {
            return qb.forwardCopies(new BitSet(), ma, mb);
        }
        int baseA = qa.cl.find(qb.cl.node(baseB));
        ManifestText mg = qa.mf(baseA);
        Map<GlobalTags.Key, byte[]> direct = new LinkedHashMap<>();
        Map<GlobalTags.Key, byte[]> gb = qb.forwardCopies(ancestors(qb.cl, baseB), mg, mb, true, ma, direct);
        return withDirect(combine(mg, ma, mb, gb, qa.forwardCopies(ancestors(qa.cl, baseA), mg, ma),
                qa.backwardCopies(ancestors(qa.cl, baseA), mg, ma, false)), direct);
    }

    /** Combination through the common ancestor G: B-side name to A-side source (no source is set if both sides came from the same one). */
    private static Map<GlobalTags.Key, byte[]> combine(ManifestText mg, ManifestText ma, ManifestText mb,
            Map<GlobalTags.Key, byte[]> gb, Map<GlobalTags.Key, byte[]> ga, Map<GlobalTags.Key, byte[]> back) {
        Map<GlobalTags.Key, byte[]> out = new LinkedHashMap<>();
        for (int l = 0; l < mb.length(); l = mb.next(l)) {
            byte[] p = mb.path(l);
            byte[] g = gb.get(new GlobalTags.Key(p));
            if (g == null) {
                g = mg.find(p) >= 0 ? p : null;
            }
            if (g == null) {
                continue;
            }
            byte[] inA = back.get(new GlobalTags.Key(g));
            if (inA != null && mb.find(inA) >= 0
                    && (Arrays.equals(gb.get(new GlobalTags.Key(inA)), g) || g == p && mg.find(inA) >= 0)) {
                continue; // if B made the target of A's rename from the same source (crossed copies), do not attach that source to the entry
            }
            if (inA == null) {
                inA = ma.find(g) >= 0 ? g : null;
            }
            if (inA != null && !Arrays.equals(inA, p)) {
                // the name exists on both sides and A was made from the same source: no source is set
                if (ma.find(p) >= 0 && Arrays.equals(ga.get(new GlobalTags.Key(p)), g)) {
                    continue;
                }
                out.put(new GlobalTags.Key(p), inA);
            }
        }
        return out;
    }

    /**
     * Picks the common ancestor to use: {@code both} is the set of all common ancestors (including the revisions themselves).
     * Of those that are not ancestors of another common ancestor, the one with the smallest node (unsigned bytes) is chosen
     * when there are several. Returns -1 if there is none.
     */
    private int commonAncestor(BitSet both) {
        BitSet heads = (BitSet) both.clone();
        for (int r = both.nextSetBit(0); r >= 0; r = both.nextSetBit(r + 1)) {
            for (int p : new int[] {cl.p1(r), cl.p2(r)}) {
                if (p >= 0) {
                    heads.clear(p); // the parent of a common ancestor is not the nearest one
                }
            }
        }
        int best = -1;
        for (int r = heads.nextSetBit(0); r >= 0; r = heads.nextSetBit(r + 1)) {
            if (best < 0 || Arrays.compareUnsigned(cl.node(r), cl.node(best)) < 0) {
                best = r;
            }
        }
        return best;
    }

    /** Adds the sources that were met in A's manifest before (or instead of) the common ancestor. */
    private static Map<GlobalTags.Key, byte[]> withDirect(Map<GlobalTags.Key, byte[]> out,
            Map<GlobalTags.Key, byte[]> direct) {
        for (Map.Entry<GlobalTags.Key, byte[]> e : direct.entrySet()) {
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    /** Forward: for each changed file of B, searches its filelog history (including copy sources) for a (name, node) that is unchanged in A's manifest. */
    Map<GlobalTags.Key, byte[]> forwardCopies(BitSet ancA, ManifestText ma, ManifestText mb) throws IOException {
        return forwardCopies(ancA, ma, mb, false);
    }

    /**
     * Forward copy search with the option to skip names that A already has.
     *
     * @param ancA ancestors of A
     * @param ma manifest of A
     * @param mb manifest of B
     * @param newOnly if {@code true}, names that A already has are not examined (when one side is an ancestor of the other: a
     *     file that existed and was overwritten with a copy record does not count as a copy in Mercurial 7.2)
     * @return B-side name to A-side source name
     * @throws IOException on read failure
     */
    Map<GlobalTags.Key, byte[]> forwardCopies(BitSet ancA, ManifestText ma, ManifestText mb, boolean newOnly) throws IOException {
        return forwardCopies(ancA, ma, mb, newOnly, null, null);
    }

    /** If {@code other} is given, names not met in {@code ma} but met in {@code other} are put into {@code inOther}. */
    private Map<GlobalTags.Key, byte[]> forwardCopies(BitSet ancA, ManifestText ma, ManifestText mb, boolean newOnly,
            @Nullable ManifestText other, @Nullable Map<GlobalTags.Key, byte[]> inOther) throws IOException {
        Map<GlobalTags.Key, byte[]> out = new LinkedHashMap<>();
        for (int l = 0; l < mb.length(); l = mb.next(l)) {
            byte[] p = mb.path(l);
            int la = ma.find(p);
            if (la >= 0 && (newOnly || ma.nodeHex(la).equals(mb.nodeHex(l)))) {
                continue; // the same file revision cannot have gained a copy record
            }
            Trace trace = traceSource(p, mb.nodeHex(l), ancA, ma, other);
            if (trace.found() != null) {
                if (!Arrays.equals(trace.found(), p)) {
                    out.put(new GlobalTags.Key(p), trace.found());
                }
            } else if (inOther != null && trace.inOther() != null && !Arrays.equals(trace.inOther(), p)) {
                inOther.put(new GlobalTags.Key(p), trace.inOther());
            }
        }
        return out;
    }

    /**
     * Searches the filelog ancestors of a file (a copy source stands in for the first parent), highest linkrev first, for one
     * that is in A's manifest with the same name and node. Once the search has entered the ancestor history of A without a
     * match, it does not go below that point.
     *
     * @implNote There is no limit on the number of steps: a visited-set keeps one file revision from being decoded twice, so
     *     the work is bounded by the number of file revisions in the repository. Resources are protected by thread interruption
     *     (cancellation) and the heap ({@code OutOfMemoryError} is reported by the caller as {@code RESOURCE}); a copy source
     *     is never dropped silently. The deadline and interruption are checked every {@code TRACE_CHECK_EVERY} (1024) steps.
     */
    private Trace traceSource(byte[] startPath, String startNodeHex, BitSet ancA, ManifestText ma, @Nullable ManifestText other)
            throws IOException {
        record Item(byte[] name, int frev, Filelog fl) {}
        java.util.PriorityQueue<Item> queue = new java.util.PriorityQueue<>(
                Comparator.comparingInt((Item i) -> i.fl().revlog().linkRev(i.frev())).reversed());
        // Visited file revisions: one bit per revision of a name (remembering a string each would make heap grow linearly with long chains).
        Map<String, BitSet> seen = new HashMap<>();
        Filelog first = st.filelog(startPath);
        int fr0 = first.revlog().find(HexFormat.of().parseHex(startNodeHex));
        if (fr0 < 0) {
            throw new io.github.search5.hg4j.internal.error.RepoFormatException(HgErrorKind.CORRUPT,
                    "a file revision named by a manifest is missing");
        }
        queue.add(new Item(startPath, fr0, first));
        StopCheck.check();
        byte[] inOther = null;
        long steps = 0;
        // No step limit; see the method comment.
        while (!queue.isEmpty()) {
            if ((++steps & (TRACE_CHECK_EVERY - 1)) == 0) {
                HeapInjection.point("query.trace");
                StopCheck.check(); // deadline (TIMEOUT) and interruption (CANCELLED)
            }
            Item it = queue.poll();
            Revlog rl = it.fl().revlog();
            int line = ma.find(it.name());
            if (line >= 0 && ma.nodeHex(line).equals(HexFormat.of().formatHex(rl.node(it.frev())))) {
                return new Trace(it.name(), null);
            }
            if (other != null && inOther == null) {
                int o = other.find(it.name());
                if (o >= 0 && other.nodeHex(o).equals(HexFormat.of().formatHex(rl.node(it.frev())))) {
                    inOther = it.name();
                    if (!Arrays.equals(inOther, startPath)) {
                        // A match under another name met first is the source (it precedes matches further down at the common ancestor).
                        return new Trace(null, inOther);
                    }
                }
            }
            int itLink = rl.linkRev(it.frev());
            if (itLink >= 0 && ancA.get(itLink)) {
                continue;
            }
            int p1 = rl.p1(it.frev());
            int p2 = rl.p2(it.frev());
            // A copy record exists only on revisions without a first parent, so the header is read only then (other revisions are not rebuilt).
            Map<String, String> md = p1 < 0 ? it.fl().metadata(it.frev()) : Map.of();
            String copy = md.get("copy");
            String copyrev = md.get("copyrev");
            if (copy != null && copyrev != null && p1 < 0) {
                byte[] cname = copy.getBytes(StandardCharsets.UTF_8);
                Filelog cfl = st.filelog(cname);
                int cr = cfl.revlog().find(HexFormat.of().parseHex(copyrev));
                if (cr >= 0 && firstVisit(seen, cname, cr)) {
                    queue.add(new Item(cname, cr, cfl));
                }
            }
            for (int p : new int[] {p1, p2}) {
                if (p >= 0 && firstVisit(seen, it.name(), p)) {
                    queue.add(new Item(it.name(), p, it.fl()));
                }
            }
        }
        return new Trace(null, inOther);
    }

    /** Interval, in steps, at which cancellation (thread interruption) is checked; a power of two. */
    private static final int TRACE_CHECK_EVERY = 1024;

    private static boolean firstVisit(Map<String, BitSet> seen, byte[] name, int frev) {
        BitSet bits = seen.computeIfAbsent(new String(name, StandardCharsets.ISO_8859_1), k -> new BitSet());
        if (bits.get(frev)) {
            return false;
        }
        bits.set(frev);
        return true;
    }

    /** Result of following the history: the name met in the target manifest, and the name met in another manifest before (or instead of) the target. */
    private record Trace(byte @Nullable [] found, byte @Nullable [] inOther) {}

    /** Backward: when {@code newer} is the newer side, maps an old-side file name to its new-side name (only for renames, where the old name is gone on the new side). */
    private Map<GlobalTags.Key, byte[]> backwardCopies(BitSet ancOlder, ManifestText older, ManifestText newer, boolean newOnly)
            throws IOException {
        Map<GlobalTags.Key, byte[]> fwd = forwardCopies(ancOlder, older, newer, newOnly); // new-side name to old-side name
        Map<GlobalTags.Key, byte[]> out = new LinkedHashMap<>();
        for (Map.Entry<GlobalTags.Key, byte[]> e : fwd.entrySet()) {
            byte[] newName = e.getKey().bytes();
            byte[] oldName = e.getValue();
            if (newer.find(oldName) < 0) { // only renames (the source does not remain on the new side) are reversed
                out.put(new GlobalTags.Key(oldName), newName);
            }
        }
        return out;
    }

    // ---- bookmarks ----

    /** Bookmarks whose node is visible in this scope, sorted by unsigned name bytes; the null node is left out because it is not a revision. */
    public List<BookmarkEntry> bookmarks() {
        List<BookmarkEntry> out = new ArrayList<>();
        for (Bookmarks.Entry b : st.bookmarks()) {
            int r = cl.find(b.node());
            if (r >= 0 && visible(r)) {
                out.add(new BookmarkEntry(TextDecoding.decode(b.name(), fallback), b.node()));
            }
        }
        return out;
    }

    // ---- tags ----

    /**
     * Lists the tags, newest revision first (ties by name bytes in descending order); {@code tip} is always included. In the
     * scope that includes secret changesets, the public/private flag is filled in.
     *
     * @throws IOException on read failure
     * @implNote The result is cached in the instance.
     */
    public List<TagEntry> tags() throws IOException {
        if (tagCache == null) {
            tagCache = scope != io.github.search5.hg4j.HgScope.VISIBLE ? withVisibility(computeTags(true)) : computeTags(false);
        }
        return tagCache;
    }

    /**
     * Returns the tag of the given name.
     *
     * @throws QueryException {@code UNKNOWN} if there is no such tag
     */
    public TagEntry tagOf(String name) throws IOException {
        for (TagEntry t : tags()) {
            if (t.name().equals(name)) {
                return t;
            }
        }
        throw unknown(name);
    }

    private List<TagEntry> withVisibility(List<TagEntry> all) throws IOException {
        List<TagEntry> open = of(st, io.github.search5.hg4j.HgScope.VISIBLE).tags();
        List<TagEntry> out = new ArrayList<>(all.size());
        for (TagEntry t : all) {
            boolean pub = false;
            for (TagEntry p : open) {
                if (p.name().equals(t.name()) && Arrays.equals(p.node(), t.node()) && p.local() == t.local()) {
                    pub = true;
                    break;
                }
            }
            out.add(new TagEntry(t.name(), t.node(), t.rev(), t.local(), !pub));
        }
        return out;
    }

    private BitSet visibleChildren() {
        if (visibleChildCache == null) {
            BitSet has = new BitSet(cl.count());
            for (int r : st.visibleRevs(scope)) {
                int p1 = cl.p1(r);
                int p2 = cl.p2(r);
                if (p1 >= 0) {
                    has.set(p1);
                }
                if (p2 >= 0) {
                    has.set(p2);
                }
            }
            visibleChildCache = has;
        }
        return visibleChildCache;
    }

    private List<TagEntry> computeTags(boolean forSecretScope) throws IOException {
        // Read .hgtags of the visible topological heads in ascending revision order; a filelog node that was already read is skipped.
        BitSet hasChild = visibleChildren();
        Map<GlobalTags.Key, GlobalTags.Entry> acc = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        Filelog hgtags = null;
        for (int h : st.visibleRevs(scope)) {
            StopCheck.poll();
            if (hasChild.get(h)) {
                continue;
            }
            ManifestText mf = st.manifest(h);
            int line = mf.find(HGTAGS);
            if (line < 0) {
                continue;
            }
            String nodeHex = mf.nodeHex(line);
            if (!seen.add(nodeHex)) {
                continue;
            }
            if (hgtags == null) {
                hgtags = st.filelog(HGTAGS);
            }
            int frev = hgtags.revlog().find(HexFormat.of().parseHex(nodeHex));
            if (frev < 0) {
                throw new io.github.search5.hg4j.internal.error.RepoFormatException(HgErrorKind.CORRUPT,
                        ".hgtags revision is missing from its history");
            }
            Filelog file = hgtags;
            int fileRev = frev;
            acc = GlobalTags.combine(acc, GlobalTags.readFile(out -> FilelogReads.copy(st, file, fileRev, HGTAGS, out),
                    st.repo().environment().limits().hgtagsLineMaxBytes(), fallback, () -> false, () -> new IOException("cancelled")));
        }
        // Local tags are layered on like one more file (observed Mercurial; see GlobalTags.overlayLocal).
        boolean localTip = false;
        byte[] localText = null;
        try {
            localText = Files.readAllBytes(st.repo().layout().hgDir().resolve("localtags"));
        } catch (NoSuchFileException e) {
            // no local tags
        }
        Map<GlobalTags.Key, GlobalTags.Entry> localFile = new LinkedHashMap<>();
        if (localText != null) {
            byte[] finalLocal = localText;
            localFile = GlobalTags.readFile(o -> o.write(finalLocal), Long.MAX_VALUE, fallback, () -> false, () -> new IOException("cancelled"));
            localTip = localFile.containsKey(new GlobalTags.Key("tip".getBytes(StandardCharsets.US_ASCII)));
        }
        GlobalTags.Overlay overlay = GlobalTags.overlayLocal(acc, localFile, n -> cl.find(n) >= 0);
        Set<GlobalTags.Key> local = overlay.local();
        Map<GlobalTags.Key, byte[]> values = new LinkedHashMap<>();
        for (Map.Entry<GlobalTags.Key, GlobalTags.Entry> e : overlay.table().entrySet()) {
            values.put(e.getKey(), e.getValue().value());
        }
        // Tags to the null node, to a node that is not in the repository, or to a revision that is not visible in this scope are left out.
        List<TagEntry> out = new ArrayList<>();
        for (Map.Entry<GlobalTags.Key, byte[]> e : values.entrySet()) {
            byte[] node = e.getValue();
            if (node.length != 20 || Arrays.equals(node, ZERO)) {
                continue;
            }
            int r = cl.find(node);
            if (r < 0 || !visible(r)) {
                if (r >= 0 && !local.contains(e.getKey())) {
                    unseenGlobalTags.add(TextDecoding.decode(e.getKey().bytes(), fallback));
                }
                continue;
            }
            out.add(new TagEntry(TextDecoding.decode(e.getKey().bytes(), fallback), node, r, local.contains(e.getKey()), false));
        }
        // The virtual tag "tip" always points at the tip; a "tip" name in the files has no effect on its value.
        out.removeIf(t -> t.name().equals("tip"));
        int tr = tipRev();
        out.add(new TagEntry("tip", nodeOf(cl, tr), tr, localTip, false));
        out.sort(Comparator.comparingInt(TagEntry::rev).thenComparing(TagEntry::name, Comparator.comparing(
                (String s) -> s.getBytes(StandardCharsets.UTF_8), Arrays::compareUnsigned)).reversed());
        return out;
    }

    // ---- branches ----

    /** The heads of one branch (ascending revision numbers) and which of them are closed. */
    private record Branch(String name, List<Integer> heads, Set<Integer> closed, boolean active) {
        /** Largest head that is not closed; if all are closed, the largest head. */
        int tip() {
            int best = -1;
            for (int h : heads) {
                if (!closed.contains(h)) {
                    best = Math.max(best, h);
                }
            }
            return best >= 0 ? best : heads.get(heads.size() - 1);
        }

        boolean isClosed() {
            return closed.size() == heads.size();
        }
    }

    private Map<String, Branch> branchTable() throws IOException {
        if (branchCache != null) {
            return branchCache;
        }
        Map<String, java.util.TreeSet<Integer>> cand = new TreeMap<>();
        Set<Integer> closedRevs = new HashSet<>();
        int[] revs = nonObsoleteRevs();
        BranchScan scan = scanBranches(revs);
        for (int k = 0; k < revs.length; k++) {
            if ((k & (POLL_EVERY - 1)) == 0) {
                StopCheck.poll();
            }
            int r = revs[k];
            java.util.TreeSet<Integer> set = cand.computeIfAbsent(scan.names[k], x -> new java.util.TreeSet<>());
            set.remove(cl.p1(r));
            set.remove(cl.p2(r));
            set.add(r);
            if (scan.closes.get(k)) {
                closedRevs.add(r);
            }
        }
        BitSet hasChild = visibleChildren();
        Map<String, Branch> out = new LinkedHashMap<>();
        for (Map.Entry<String, java.util.TreeSet<Integer>> e : cand.entrySet()) {
            java.util.TreeSet<Integer> set = e.getValue();
            if (set.size() > 1) {
                removeAncestors(set);
            }
            List<Integer> heads = new ArrayList<>(set);
            Set<Integer> closed = new HashSet<>();
            boolean active = false;
            for (int h : heads) {
                if (closedRevs.contains(h)) {
                    closed.add(h);
                } else if (!hasChild.get(h)) {
                    active = true;
                }
            }
            out.put(e.getKey(), new Branch(e.getKey(), heads, closed, active));
        }
        branchCache = out;
        return out;
    }

    /** Visible revisions that are not obsolete, in revision order. */
    private int[] nonObsoleteRevs() {
        return java.util.Arrays.stream(st.visibleRevs(scope)).filter(r -> !st.isObsolete(r)).toArray();
    }

    /** Per revision, its branch name and whether it closes the branch (same slot number). */
    private record BranchScan(String[] names, BitSet closes) {}

    /** From this number of revisions on, the changelog scan is split over several threads (for small repositories the thread cost is larger). */
    static volatile int parallelScanMin = 50_000;
    private static final int SCAN_THREADS_MAX = 4;

    /**
     * Reads only the header (extra fields) of the changelog entries and collects the branch name and the close flag per
     * revision.
     *
     * @implNote Changelog entries are independent (each is stored as a full text), so a large repository ({@code parallelScanMin}
     *     = 50,000 revisions or more) is scanned in ranges by up to {@code SCAN_THREADS_MAX} (4) daemon threads, each with its own
     *     data channel. Results are stored per slot, so the merge order does not matter. The calling thread waits in 50 ms steps
     *     and checks the deadline and interruption; workers stop through {@code shutdownNow}.
     */
    private BranchScan scanBranches(int[] revs) throws IOException {
        String[] names = new String[revs.length];
        BitSet closes = new BitSet(revs.length);
        int threads = revs.length < parallelScanMin ? 1
                : Math.max(1, Math.min(SCAN_THREADS_MAX, Runtime.getRuntime().availableProcessors()));
        if (threads == 1) {
            scanRange(revs, 0, revs.length, names, closes, false);
            return new BranchScan(names, closes);
        }
        // Merge the close flags collected per range (BitSet is not thread-safe).
        BitSet[] part = new BitSet[threads];
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads, t -> {
            Thread th = new Thread(t, "hg4j-branch-scan");
            th.setDaemon(true);
            return th;
        });
        try {
            List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
            int per = (revs.length + threads - 1) / threads;
            for (int t = 0; t < threads; t++) {
                int from = t * per;
                int to = Math.min(revs.length, from + per);
                int idx = t;
                part[idx] = new BitSet(Math.max(0, to - from));
                fs.add(pool.submit(() -> {
                    scanRange(revs, from, to, names, part[idx], true);
                    return null;
                }));
            }
            for (var f : fs) {
                try {
                    // The calling thread waits while watching the deadline and interruption; workers stop on the interrupt from shutdownNow.
                    while (true) {
                        StopCheck.poll();
                        try {
                            f.get(50, java.util.concurrent.TimeUnit.MILLISECONDS);
                            break;
                        } catch (java.util.concurrent.TimeoutException wait) {
                            // keep waiting
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted while scanning the changelog", e);
                } catch (java.util.concurrent.ExecutionException e) {
                    Throwable c = e.getCause();
                    if (c instanceof IOException io) {
                        throw io;
                    }
                    if (c instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IOException(c);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        for (int t = 0; t < threads; t++) {
            int from = t * ((revs.length + threads - 1) / threads);
            for (int b = part[t].nextSetBit(0); b >= 0; b = part[t].nextSetBit(b + 1)) {
                closes.set(from + b);
            }
        }
        return new BranchScan(names, closes);
    }

    private void scanRange(int[] revs, int from, int to, String[] names, BitSet closes, boolean worker) throws IOException {
        Map<String, String> pool = new HashMap<>();
        try (Revlog.TextCache scan = new Revlog.TextCache(1, 0)) {
            for (int k = from; k < to; k++) {
                if ((k & (POLL_EVERY - 1)) == 0) {
                    StopCheck.poll();
                    if (worker && Thread.currentThread().isInterrupted()) {
                        throw new QueryException(HgErrorKind.CANCELLED, "the scan was stopped");
                    }
                }
                ChangesetData d = st.changelog().readHead(revs[k], scan);
                String name = branchName(d);
                names[k] = pool.computeIfAbsent(name, x -> x);
                if (Changelog.closes(d)) {
                    closes.set(k - from);
                }
            }
        }
    }

    private String branchName(ChangesetData d) {
        for (ExtraEntry e : d.extra()) {
            if (Arrays.equals(e.key(), "branch".getBytes(StandardCharsets.US_ASCII))) {
                return TextDecoding.decode(e.value(), fallback);
            }
        }
        return "default";
    }

    /** Removes candidates that are ancestors of another candidate (branch heads); used by {@link BranchCache} for incremental updates. */
    void removeAncestors(java.util.TreeSet<Integer> cand) {
        int min = cand.first();
        BitSet reach = new BitSet();
        for (int r = cand.last(); r >= min; r--) {
            if ((r & (POLL_EVERY - 1)) == 0) {
                StopCheck.poll();
            }
            boolean isCand = cand.contains(r);
            boolean anc = reach.get(r);
            if (isCand && anc) {
                cand.remove(r);
            }
            if (isCand || anc) {
                int p1 = cl.p1(r);
                int p2 = cl.p2(r);
                if (p1 >= min) {
                    reach.set(p1);
                }
                if (p2 >= min) {
                    reach.set(p2);
                }
            }
        }
    }

    /**
     * Lists the branches: active ones first, and within each group by tip revision in descending order.
     *
     * @param includeClosed whether closed branches are listed
     */
    public List<BranchEntry> branches(boolean includeClosed) throws IOException {
        List<Branch> all = new ArrayList<>(branchTable().values());
        all.sort(Comparator.<Branch>comparingInt(b -> b.active() ? 0 : 1).thenComparing(Comparator.comparingInt(Branch::tip).reversed()));
        List<BranchEntry> out = new ArrayList<>();
        for (Branch b : all) {
            if (b.isClosed() && !includeClosed) {
                continue;
            }
            BranchState state = b.isClosed() ? BranchState.CLOSED : b.active() ? BranchState.OPEN : BranchState.INACTIVE;
            out.add(new BranchEntry(b.name(), cl.node(b.tip()), state));
        }
        return out;
    }

    /** Heads of one branch (ascending revision numbers) and which are closed; the value that {@link BranchCache} stores. */
    record BranchHeads(String name, int[] revs, boolean[] closed) {}

    /** Head table of all branches, in no particular name order; the same computation as {@link #branches}. */
    List<BranchHeads> branchHeads() throws IOException {
        List<BranchHeads> out = new ArrayList<>();
        for (Branch b : branchTable().values()) {
            int[] revs = new int[b.heads().size()];
            boolean[] closed = new boolean[revs.length];
            for (int i = 0; i < revs.length; i++) {
                revs[i] = b.heads().get(i);
                closed[i] = b.closed().contains(revs[i]);
            }
            out.add(new BranchHeads(b.name(), revs, closed));
        }
        return out;
    }

    /** Per revision, its branch name and whether it closes the branch (same slot); used when an incremental update reads only the new revisions. */
    record RevBranches(String[] names, boolean[] closes) {}

    RevBranches revBranches(int[] revs) throws IOException {
        BranchScan scan = scanBranches(revs);
        boolean[] closes = new boolean[revs.length];
        for (int k = 0; k < revs.length; k++) {
            closes[k] = scan.closes.get(k);
        }
        return new RevBranches(scan.names, closes);
    }

    /**
     * One head.
     *
     * @param node node bytes
     * @param closed {@code true} if the head closes its branch
     */
    public record HeadInfo(byte[] node, boolean closed) {}

    /**
     * Lists the heads of a branch in descending revision order.
     *
     * @param includeClosed if {@code false}, closed heads are left out
     * @throws QueryException {@code UNKNOWN} if the branch does not exist
     */
    public List<HeadInfo> headInfos(String branch, boolean includeClosed) throws IOException {
        Branch b = branchTable().get(branch);
        if (b == null) {
            throw unknown(branch);
        }
        List<HeadInfo> out = new ArrayList<>();
        for (int i = b.heads().size() - 1; i >= 0; i--) {
            int h = b.heads().get(i);
            boolean c = b.closed().contains(h);
            if (includeClosed || !c) {
                out.add(new HeadInfo(cl.node(h), c));
            }
        }
        return out;
    }

    /** Like {@link #headInfos} but returns only the nodes; {@code closed} tells whether closed heads are included. */
    public List<byte[]> heads(String branch, boolean closed) throws IOException {
        List<byte[]> out = new ArrayList<>();
        for (HeadInfo h : headInfos(branch, closed)) {
            out.add(h.node());
        }
        return out;
    }
}
