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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.commit.CommitEngine;
import io.github.search5.hg4j.internal.commit.CommitRequests;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.LockWait;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.internal.txn.TxnException;
import io.github.search5.hg4j.internal.write.PhaseWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Signing commits and local signatures. The commit itself (parent resolution, concurrency checks, bookmark, phase, hooks,
 * storage) is done by {@link CommitEngine#sign}; this class holds only what is specific to signing: building {@code .hgsigs}
 * lines, validating the targets, the default commit message, and writing {@code .hg/localsigs}.
 */
public final class SignCommit {
    private static final HexFormat HEX = HexFormat.of();

    private SignCommit() {}

    /**
     * Input of a signing commit.
     *
     * @param common settings shared by all commits (parent, expected parent, bookmark, user, date, phase, hooks, lock wait,
     *     cancellation)
     * @param targets nodes to sign, one per signature; must not be empty
     * @param signatures raw signature bytes, parallel to {@code targets}
     * @param message commit message, or {@code null} or empty to use the default ("Added signature for changeset ..." per target)
     */
    public record Request(CommitRequests.Common common, List<byte[]> targets, List<byte[]> signatures, @Nullable String message) {}

    private static TxnException reject(HgErrorKind kind, String message) {
        return new TxnException(kind, message);
    }

    // ---- signature lines ----

    /**
     * Builds one {@code .hgsigs} line: {@code <node hex> 0 <base64 signature>} plus a newline.
     *
     * @implNote Fails with {@link HgErrorKind#SIGNATURE} when the bytes do not start with a signature packet or the line would
     *     exceed {@link SigLineParser#MAX_LINE}.
     */
    static byte[] line(byte[] node, byte[] signature) throws TxnException {
        if (signature == null || signature.length == 0 || OpenPgpPackets.leadingSignaturePackets(signature).isEmpty()) {
            throw reject(HgErrorKind.SIGNATURE, "error while signing");
        }
        byte[] b64 = Base64.getEncoder().encode(signature);
        byte[] head = (HEX.formatHex(node) + " 0 ").getBytes(StandardCharsets.US_ASCII);
        if (head.length + b64.length > SigLineParser.MAX_LINE) {
            throw reject(HgErrorKind.SIGNATURE, "signature line is too long");
        }
        byte[] out = Arrays.copyOf(head, head.length + b64.length + 1);
        System.arraycopy(b64, 0, out, head.length, b64.length);
        out[out.length - 1] = '\n';
        return out;
    }

    /**
     * Requires at least one target.
     *
     * @param targets nodes to sign
     * @throws TxnException with {@link HgErrorKind#EMPTY} if the list is empty
     */
    public static void requireTargets(List<byte[]> targets) throws TxnException {
        if (targets.isEmpty()) {
            throw reject(HgErrorKind.EMPTY, "no target to sign");
        }
    }

    /**
     * Rejects the null revision as a target.
     *
     * @param target node to sign
     * @throws TxnException with {@link HgErrorKind#NULL} if the node is all zeros
     */
    public static void requireNotNull(byte[] target) throws TxnException {
        if (PhaseWriter.isZero(target)) {
            throw reject(HgErrorKind.NULL, "cannot sign the null revision");
        }
    }

    /** Re-checks under the lock that every target is visible in the current scope. */
    private static void resolveAll(RepoState st, List<byte[]> targets, boolean includeSecret) throws IOException {
        for (byte[] t : targets) {
            PhaseWriter.resolve(st, t, includeSecret);
        }
    }

    private static List<byte[]> lines(List<byte[]> targets, List<byte[]> signatures) throws TxnException {
        requireTargets(targets);
        List<byte[]> out = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            requireNotNull(targets.get(i));
            out.add(line(targets.get(i), signatures.get(i)));
        }
        return out;
    }

    // ---- signing commit ----

    /**
     * Builds the signature lines, attaches the target check, and hands the commit to the commit engine.
     *
     * @param repo open repository
     * @param req signing request
     * @return the outcome reported by the commit engine
     * @throws IOException if a line cannot be built or the commit fails
     * @apiNote A rejection leaves the repository unchanged. The target check runs under the repository lock inside the engine,
     *     and fails with {@link HgErrorKind#SECRET} when a target is more hidden (secret) than the new commit's phase; a draft
     *     target may be signed by a public commit.
     */
    public static CommitRequests.Outcome commit(OpenRepo repo, Request req) throws IOException {
        CommitRequests.Sign sign = new CommitRequests.Sign();
        CommitRequests.Common c = req.common();
        sign.parent = c.parent;
        sign.expectedParentHex = c.expectedParentHex;
        sign.bookmark = c.bookmark;
        sign.expectedBookmark = c.expectedBookmark;
        sign.user = c.user;
        sign.time = c.time;
        sign.tz = c.tz;
        sign.phase = c.phase;
        sign.includeSecret = c.includeSecret;
        sign.hooks = c.hooks;
        sign.lockWaitMillis = c.lockWaitMillis;
        sign.cancelled = c.cancelled;
        sign.lines = lines(req.targets(), req.signatures());
        String message = req.message();
        sign.message = message == null || message.isEmpty() ? defaultMessage(req.targets()) : message.getBytes(StandardCharsets.UTF_8);
        List<byte[]> targets = req.targets();
        sign.check = (st, secret, newPhase) -> {
            resolveAll(st, targets, secret);
            for (byte[] t : targets) {
                int tp = st.phases()[st.revlog().find(t)];
                if (tp >= 2 && tp > newPhase) { // only hidden phases count; a draft target may be signed by a public commit
                    throw reject(HgErrorKind.SECRET, "the target is more hidden than the new commit");
                }
            }
        };
        return CommitEngine.sign(repo, sign);
    }

    private static byte[] defaultMessage(List<byte[]> targets) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < targets.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append("Added signature for changeset ").append(HEX.formatHex(targets.get(i)), 0, 12);
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ---- local signature ----

    /**
     * Appends signature lines to {@code .hg/localsigs} without making a commit.
     *
     * @param repo open repository
     * @param lockWaitMillis how long to wait for the working-directory lock, in milliseconds
     * @param includeSecret whether secret changesets may be signed
     * @param targets nodes to sign; must not be empty
     * @param signatures raw signature bytes, parallel to {@code targets}
     * @throws IOException if a target is unknown, the file cannot be written, or {@code .hg/localsigs} is a symbolic link
     *     ({@link HgErrorKind#SYMLINK})
     * @apiNote Only the {@code wlock} is taken. The store is not touched, so a leftover transaction or an interrupted rollback
     *     marker does not block the call. A missing final newline in an existing file is added before the new lines.
     * @implNote Mercurial follows a symbolic link and appends to a file outside the repository; this library refuses, as it does
     *     for {@code .hgsigs}.
     */
    @SuppressWarnings("try") // the lock is held only to be released on close
    public static void local(OpenRepo repo, long lockWaitMillis, boolean includeSecret, List<byte[]> targets,
            List<byte[]> signatures) throws IOException {
        List<byte[]> lines = lines(targets, signatures);
        RepoLayout layout = repo.layout();
        try (RepoLock ignored = LockWait.of(repo, lockWaitMillis, null).acquire(layout.hgDir().resolve("wlock"), "wlock")) {
            RepoState st = RepoState.of(repo);
            resolveAll(st, targets, includeSecret);
            Path file = layout.hgDir().resolve("localsigs");
            if (Files.isSymbolicLink(file)) {
                // Mercurial would follow the link; refuse it, as for .hgsigs
                throw reject(HgErrorKind.SYMLINK, ".hg/localsigs is a symbolic link");
            }
            boolean needNewline = false;
            try {
                long size = Files.size(file);
                if (size > 0) {
                    try (var ch = Files.newByteChannel(file)) {
                        ch.position(size - 1);
                        java.nio.ByteBuffer one = java.nio.ByteBuffer.allocate(1);
                        ch.read(one);
                        needNewline = one.get(0) != '\n';
                    }
                }
            } catch (NoSuchFileException e) {
                needNewline = false;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (needNewline) {
                out.write('\n');
            }
            for (byte[] l : lines) {
                out.writeBytes(l);
            }
            Files.write(file, out.toByteArray(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }
}
