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

import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.query.ObsMarker;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.write.ObsMarkerCodec;
import io.github.search5.hg4j.HgEnvironment;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Helper for S17 RT-9: receives a large batch of new obsolescence markers (200,000 in the test) into a repository that may
 * already hold many, running under a small heap. The test launches it in a fresh JVM with {@code -Xmx256m}.
 *
 * <p>Arguments: repository directory, number of existing markers, number of new markers. On success it prints
 * {@code OK N size=... maxMemory=...}; a rejected push prints {@code REJECTED} and exits with status 2.
 */
public final class ObsHeapMain {
    private ObsHeapMain() {}

    static ObsMarker marker(long n, double time) {
        byte[] pre = new byte[20];
        for (int i = 0; i < 8; i++) {
            pre[19 - i] = (byte) (n >>> (8 * i));
        }
        pre[0] = 0x55;
        List<byte[][]> meta = new ArrayList<>();
        meta.add(new byte[][] {"user".getBytes(StandardCharsets.ISO_8859_1), "u".getBytes(StandardCharsets.ISO_8859_1)});
        return new ObsMarker(pre, List.of(), 0, time, 0, null, meta);
    }

    public static void main(String[] args) throws Exception {
        Path repo = Path.of(args[0]);
        long existing = Long.parseLong(args[1]);
        long fresh = Long.parseLong(args[2]);
        Path store = repo.resolve(".hg/store/obsstore");
        if (existing > 0) {
            try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(store))) {
                o.write(1);
                for (long i = 0; i < existing; i++) {
                    o.write(ObsMarkerCodec.encodeV1(marker(i, 1.0)));
                }
            }
        }
        ByteArrayOutputStream part = new ByteArrayOutputStream();
        part.write(1);
        for (long i = 0; i < fresh; i++) {
            part.write(ObsMarkerCodec.encodeV1(marker(existing + i, 2.0)));
        }
        byte[] payload = part.toByteArray();
        part = null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03\nobsmarkers=V0,V1".getBytes(StandardCharsets.ISO_8859_1));
            w.writePart("obsmarkers", List.of(), payload);
            w.finish();
        }
        payload = null;
        PushPolicy p = new PushPolicy();
        p.evolutionExchange = true;
        OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().limits(io.github.search5.hg4j.HgLimits.builder()
                .maxObsMarkerBytes(null).maxObsMarkerRecords(null).build()).build());
        PushResponse r = new PushReceiver(open, p).unbundle(new UnbundleRequest(new ByteArrayInputStream(out.toByteArray())));
        if (r.rejected()) {
            System.out.println("REJECTED");
            System.exit(2);
        }
        long size = Files.size(store);
        System.out.println("OK " + fresh + " size=" + size + " maxMemory=" + Runtime.getRuntime().maxMemory());
    }
}
