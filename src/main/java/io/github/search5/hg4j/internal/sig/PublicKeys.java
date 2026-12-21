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

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureSubpacketVector;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.bc.BcPGPObjectFactory;
import org.bouncycastle.openpgp.operator.PGPContentVerifierBuilderProvider;
import org.jspecify.annotations.Nullable;

/**
 * The public keys supplied by the application. For each key, the self-signatures, subkey binding signatures and revocation
 * signatures are verified cryptographically, and the signing capability, expiry, revocation and primary user id are decided
 * once at load time.
 *
 * @apiNote Immutable after loading, so one instance may be shared by several threads. A key that cannot be parsed is skipped
 *     with a warning; the other keys are still loaded. Only version 4 and 5 keys are listed (a version 6 key is skipped with a
 *     warning, as GnuPG does not list it either).
 * @implNote A subkey is used only when it has a valid binding signature; a signing subkey also needs a valid embedded
 *     cross-certification (back signature). Revocations by a designated revoker count only when the revoker's own key is in
 *     the list.
 */
public final class PublicKeys {
    static final PGPContentVerifierBuilderProvider VERIFIERS = new Verifiers();
    private static final int SIGN_FLAG = KeyFlags.SIGN_DATA;

    /** Verification facts of one key (primary or subkey), fixed at load time. */
    record Key(PGPPublicKey key, String fingerprint, String userId, boolean canSign, @Nullable Instant expires,
            boolean revoked, Instant created) {}

    private final Map<Long, List<Key>> byId = new HashMap<>();
    /** Designated revokers (revocation-key subpackets of valid self direct-key signatures): primary fingerprint to revoker fingerprints (upper-case hex). */
    private final Map<String, java.util.Set<String>> designated = new HashMap<>();
    /** Revocation signatures issued by someone other than the primary key itself (possibly a designated revoker): target primary key and signature. */
    private final List<ForeignRevocation> foreign = new ArrayList<>();

    private record ForeignRevocation(PGPPublicKey target, String targetFingerprint, PGPSignature sig) {}

    private PublicKeys() {}

    List<Key> find(long keyId) {
        return byId.getOrDefault(keyId, List.of());
    }

    /**
     * Parses the key files.
     *
     * @param keyFiles binary or ASCII-armored key data, one entry per file; an entry may hold several keys
     * @param warn receives a message for every entry or key that is skipped
     * @return the loaded key set
     */
    public static PublicKeys load(List<byte[]> keyFiles, Consumer<String> warn) {
        return loadIndexed(keyFiles, (index, message) -> warn.accept(message));
    }

    /**
     * Same as {@link #load}, but the warning also carries the 1-based number of the skipped entry.
     *
     * @param keyFiles binary or ASCII-armored key data, one entry per file
     * @param warn receives the entry number (1-based) and a message for every entry or key that is skipped
     * @return the loaded key set
     */
    public static PublicKeys loadIndexed(List<byte[]> keyFiles, java.util.function.BiConsumer<Integer, String> warn) {
        PublicKeys out = new PublicKeys();
        int index = 0;
        for (byte[] file : keyFiles) {
            index++;
            try {
                loadOne(out, file, index, warn);
            } catch (Exception | LinkageError | StackOverflowError e) {
                warn.accept(index, "public key #" + index + " could not be read and is skipped");
            }
        }
        out.applyDesignatedRevocations();
        return out;
    }

    private static void loadOne(PublicKeys out, byte[] file, int index, java.util.function.BiConsumer<Integer, String> warn) throws Exception {
        java.io.BufferedInputStream raw = new java.io.BufferedInputStream(new ByteArrayInputStream(file));
        boolean any = false;
        // Read every armor block of an entry (as gpg --import does), at most 4096; binary data is read in one pass.
        for (int block = 0; block < 4096; block++) {
            int c;
            do {
                raw.mark(1);
                c = raw.read();
            } while (c == ' ' || c == '\n' || c == '\r' || c == '\t');
            if (c < 0) {
                break;
            }
            raw.reset();
            InputStream in = PGPUtil.getDecoderStream(raw);
            BcPGPObjectFactory factory = new BcPGPObjectFactory(in);
            Object o;
            while ((o = factory.nextObject()) != null) {
                if (o instanceof PGPPublicKeyRing ring) {
                    any = true;
                    if (ring.getPublicKey().getVersion() != 4 && ring.getPublicKey().getVersion() != 5) {
                        warn.accept(index, "public key #" + index + " has an unsupported version and is skipped"); // GnuPG does not list version 6 keys either
                        continue;
                    }
                    try {
                        addRing(out, ring);
                    } catch (Exception e) {
                        warn.accept(index, "public key #" + index + " is invalid and is skipped");
                    }
                }
            }
            if (!(in instanceof org.bouncycastle.bcpg.ArmoredInputStream)) {
                break;
            }
        }
        if (!any) {
            warn.accept(index, "public key #" + index + " holds no public key");
        }
    }

    // ---- key ring analysis ----

    private record SelfSig(PGPSignature sig, @Nullable String uid) {}

    /**
     * Adds the primary key and the usable subkeys of one ring.
     *
     * @implNote The newest valid self-signature decides expiry and the signing flag; the primary user id is the one marked
     *     primary, then the newest. Revocation of a user id applies per raw user-id bytes, because different byte strings can
     *     decode to the same text. A ring with no valid self-signature and no revocation is rejected.
     */
    private static void addRing(PublicKeys out, PGPPublicKeyRing ring) throws Exception {
        PGPPublicKey primary = ring.getPublicKey();
        String fpr = HexFormat.of().withUpperCase().formatHex(primary.getFingerprint());
        List<SelfSig> selfs = new ArrayList<>();
        List<String> uids = new ArrayList<>();
        // revocation is per user-id bytes: distinct byte strings can decode to equal text with replacement characters
        java.util.Set<SelfSig> ofRevokedUids = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Iterator<byte[]> it = primary.getRawUserIDs(); it.hasNext();) {
            byte[] raw = it.next();
            String uid = new String(raw, StandardCharsets.UTF_8);
            uids.add(uid);
            int first = selfs.size();
            long newestCert = Long.MIN_VALUE;
            long newestRevocation = Long.MIN_VALUE;
            for (Iterator<PGPSignature> s = primary.getSignaturesForID(raw); s.hasNext();) {
                PGPSignature sig = s.next();
                if (sig.getKeyID() != primary.getKeyID()) {
                    continue;
                }
                long when = sig.getCreationTime().getTime();
                if (sig.getSignatureType() >= PGPSignature.DEFAULT_CERTIFICATION
                        && sig.getSignatureType() <= PGPSignature.POSITIVE_CERTIFICATION && certOk(sig, raw, primary)) {
                    selfs.add(new SelfSig(sig, uid));
                    newestCert = Math.max(newestCert, when);
                } else if (sig.getSignatureType() == PGPSignature.CERTIFICATION_REVOCATION && certOk(sig, raw, primary)) {
                    newestRevocation = Math.max(newestRevocation, when);
                }
            }
            if (newestRevocation != Long.MIN_VALUE && newestRevocation >= newestCert) {
                ofRevokedUids.addAll(selfs.subList(first, selfs.size())); // a revoked user id is not a candidate for the primary user id
            }
        }
        List<PGPSignature> direct = new ArrayList<>();
        boolean primaryRevoked = false;
        for (Iterator<PGPSignature> s = primary.getKeySignatures(); s.hasNext();) {
            PGPSignature sig = s.next();
            if (sig.getKeyID() != primary.getKeyID()) {
                if (sig.getSignatureType() == PGPSignature.KEY_REVOCATION) {
                    out.foreign.add(new ForeignRevocation(primary, fpr, sig));
                }
                continue;
            }
            try {
                if (!directOk(sig, primary, primary)) {
                    continue;
                }
            } catch (Exception e) {
                continue;
            }
            if (sig.getSignatureType() == PGPSignature.KEY_REVOCATION) {
                primaryRevoked = true;
            } else if (sig.getSignatureType() == PGPSignature.DIRECT_KEY) {
                direct.add(sig);
                selfs.add(new SelfSig(sig, null));
                if (sig.getHashedSubPackets() != null) {
                    // revocation-key subpacket (type 12): class byte (0x80 must be set), algorithm byte, fingerprint
                    for (var sp : sig.getHashedSubPackets().getSubpackets(12)) {
                        byte[] d = sp.getData();
                        if (d.length > 2 && (d[0] & 0x80) != 0) {
                            out.designated.computeIfAbsent(fpr, x -> new java.util.HashSet<>())
                                    .add(HexFormat.of().withUpperCase().formatHex(d, 2, d.length));
                        }
                    }
                }
            }
        }
        if (selfs.isEmpty() && !primaryRevoked) {
            throw new IllegalArgumentException("no valid self-signature");
        }
        // The newest self-signature decides expiry and usage; the primary user id is the one flagged primary, then the newest.
        SelfSig latest = null;
        SelfSig bestUid = null;
        for (SelfSig s : selfs) {
            if (latest == null || s.sig().getCreationTime().getTime() >= latest.sig().getCreationTime().getTime()) {
                latest = s;
            }
            if (s.uid() != null && !ofRevokedUids.contains(s) && (bestUid == null || better(s.sig(), bestUid.sig()))) {
                bestUid = s;
            }
        }
        String userId = bestUid != null ? bestUid.uid() : uids.isEmpty() ? "" : uids.get(0);
        SelfSig basis = bestUid != null ? bestUid : latest;
        Instant created = primary.getCreationTime().toInstant();
        Instant expires = expiry(created, basis == null ? null : basis.sig());
        boolean canSign = basis == null ? algorithmCanSign(primary.getAlgorithm()) : canSign(basis.sig(), primary.getAlgorithm(), latest.sig());
        out.add(new Key(primary, fpr, userId, canSign, expires, primaryRevoked, created), primary.getKeyID());

        Iterator<PGPPublicKey> subs = ring.getPublicKeys();
        while (subs.hasNext()) {
            PGPPublicKey sub = subs.next();
            if (sub.isMasterKey()) {
                continue;
            }
            PGPSignature binding = null;
            boolean subRevoked = false;
            for (Iterator<PGPSignature> s = sub.getSignatures(); s.hasNext();) {
                PGPSignature sig = s.next();
                if (sig.getKeyID() != primary.getKeyID()) {
                    continue;
                }
                try {
                    if (!bindingOk(sig, primary, primary, sub)) {
                        continue;
                    }
                } catch (Exception e) {
                    continue;
                }
                if (sig.getSignatureType() == PGPSignature.SUBKEY_REVOCATION) {
                    subRevoked = true;
                } else if (sig.getSignatureType() == PGPSignature.SUBKEY_BINDING
                        && (binding == null || sig.getCreationTime().getTime() >= binding.getCreationTime().getTime())) {
                    binding = sig;
                }
            }
            if (binding == null) {
                continue; // a subkey without a binding signature is not used
            }
            boolean subCanSign = canSign(binding, sub.getAlgorithm(), binding);
            if (subCanSign && !backSignatureOk(binding, primary, sub)) {
                subCanSign = false; // a signing subkey needs a valid cross-certification
            }
            Instant subCreated = sub.getCreationTime().toInstant();
            out.add(new Key(sub, fpr, userId, subCanSign, earlier(expiry(subCreated, binding), expires), primaryRevoked || subRevoked,
                    subCreated), sub.getKeyID());
        }
    }

    /** Marks as revoked every primary key (and its subkeys) that has a valid revocation by a designated revoker; only possible when the revoker's public key is in the list. */
    private void applyDesignatedRevocations() {
        java.util.Set<String> revoked = new java.util.HashSet<>();
        for (ForeignRevocation f : foreign) {
            java.util.Set<String> allowed = designated.get(f.targetFingerprint());
            if (allowed == null || revoked.contains(f.targetFingerprint())) {
                continue;
            }
            for (Key candidate : find(f.sig().getKeyID())) {
                if (!candidate.key().isMasterKey() || !allowed.contains(candidate.fingerprint())) {
                    continue;
                }
                try {
                    if (directOk(f.sig(), candidate.key(), f.target())) {
                        revoked.add(f.targetFingerprint());
                        break;
                    }
                } catch (Exception e) {
                    // this candidate cannot confirm it
                }
            }
        }
        if (revoked.isEmpty()) {
            return;
        }
        for (List<Key> list : byId.values()) {
            list.replaceAll(k -> revoked.contains(k.fingerprint())
                    ? new Key(k.key(), k.fingerprint(), k.userId(), k.canSign(), k.expires(), true, k.created()) : k);
        }
    }

    private static boolean better(PGPSignature a, PGPSignature b) {
        boolean pa = a.getHashedSubPackets() != null && a.getHashedSubPackets().isPrimaryUserID();
        boolean pb = b.getHashedSubPackets() != null && b.getHashedSubPackets().isPrimaryUserID();
        if (pa != pb) {
            return pa;
        }
        return a.getCreationTime().getTime() >= b.getCreationTime().getTime();
    }

    private static @Nullable Instant earlier(@Nullable Instant a, @Nullable Instant b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.isBefore(b) ? a : b;
    }

    private static boolean certOk(PGPSignature sig, byte[] rawUid, PGPPublicKey primary) {
        try {
            if (sig.getVersion() == 4 && primary.getVersion() == 4) {
                sig.init(VERIFIERS, primary);
                return sig.verifyCertification(rawUid, primary);
            }
            return KeyCerts.verify(sig, primary, primary, null, rawUid);
        } catch (Exception e) {
            return false;
        }
    }

    /** Checks a key signature (direct-key or key revocation) by {@code signer} over {@code target}. Version 4 signature with version 4 keys is checked by the library, all other combinations by {@link KeyCerts}. */
    private static boolean directOk(PGPSignature sig, PGPPublicKey signer, PGPPublicKey target) throws Exception {
        if (sig.getVersion() == 4 && signer.getVersion() == 4 && target.getVersion() == 4) {
            sig.init(VERIFIERS, signer);
            return sig.verifyCertification(target);
        }
        return KeyCerts.verify(sig, signer, target, null, null);
    }

    /** Checks subkey binding, subkey revocation and cross-certification signatures (same split as {@link #directOk}). */
    private static boolean bindingOk(PGPSignature sig, PGPPublicKey signer, PGPPublicKey master, PGPPublicKey sub) throws Exception {
        if (sig.getVersion() == 4 && signer.getVersion() == 4 && master.getVersion() == 4 && sub.getVersion() == 4) {
            sig.init(VERIFIERS, signer);
            return sig.verifyCertification(master, sub);
        }
        return KeyCerts.verify(sig, signer, master, sub, null);
    }

    private static boolean backSignatureOk(PGPSignature binding, PGPPublicKey primary, PGPPublicKey sub) {
        for (PGPSignatureSubpacketVector area : new PGPSignatureSubpacketVector[] {binding.getHashedSubPackets(),
                binding.getUnhashedSubPackets()}) {
            if (area == null) {
                continue;
            }
            try {
                for (PGPSignature back : area.getEmbeddedSignatures()) {
                    if (back.getSignatureType() != PGPSignature.PRIMARYKEY_BINDING) {
                        continue;
                    }
                    if (bindingOk(back, sub, primary, sub)) {
                        return true;
                    }
                }
            } catch (Exception e) {
                // the cross-certification of this area is unusable
            }
        }
        return false;
    }

    private static @Nullable Instant expiry(Instant created, @Nullable PGPSignature selfSig) {
        if (selfSig == null || selfSig.getHashedSubPackets() == null) {
            return null;
        }
        long secs = selfSig.getHashedSubPackets().getKeyExpirationTime();
        return secs <= 0 ? null : created.plusSeconds(secs);
    }

    private static boolean canSign(PGPSignature flagsFrom, int algorithm, PGPSignature fallback) {
        int flags = flagsFrom.getHashedSubPackets() == null ? 0 : flagsFrom.getHashedSubPackets().getKeyFlags();
        if (flags == 0 && fallback.getHashedSubPackets() != null) {
            flags = fallback.getHashedSubPackets().getKeyFlags();
        }
        if (flags != 0) {
            return (flags & SIGN_FLAG) != 0 && algorithmCanSign(algorithm);
        }
        return algorithmCanSign(algorithm);
    }

    private static boolean algorithmCanSign(int algorithm) {
        return switch (algorithm) {
            case PublicKeyAlgorithmTags.RSA_GENERAL, 3 /* RSA sign-only */, PublicKeyAlgorithmTags.DSA,
                    PublicKeyAlgorithmTags.ECDSA, PublicKeyAlgorithmTags.EDDSA_LEGACY -> true;
            default -> false;
        };
    }

    private void add(Key k, long keyId) {
        byId.computeIfAbsent(keyId, x -> new ArrayList<>()).add(k);
    }
}
