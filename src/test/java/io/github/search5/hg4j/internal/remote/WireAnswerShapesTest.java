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
package io.github.search5.hg4j.internal.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Malformed shapes of the per-command answers (branchmap, branches, between) from a remote that does not advertise batch (S08 R-40d). hg only sends batch, so there is nothing to compare against;
 * the contract is that the call ends with a format error ({@code PROTOCOL}) and does not die with an internal exception.
 */
class WireAnswerShapesTest {
    private static final String NODE = "a".repeat(40);

    private static WireClient answering(String text) {
        Peer peer = new Peer() {
            @Override
            public Map<String, String> capabilities() {
                return Map.of();
            }

            @Override
            public byte[] call(String cmd, Map<String, byte[]> args, long max) {
                return text.getBytes(StandardCharsets.ISO_8859_1);
            }

            @Override
            public InputStream stream(String cmd, Map<String, byte[]> args) {
                throw new UnsupportedOperationException();
            }

            @Override
            public InputStream rawStream(String cmd, Map<String, byte[]> args) {
                throw new UnsupportedOperationException();
            }

            @Override
            public String describe() {
                return "fake";
            }

            @Override
            public void close() {}
        };
        return new WireClient(peer, 1 << 20);
    }

    private static void isProtocolError(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(RemoteException.class)
                .satisfies(e -> assertThat(((RemoteException) e).kind()).isEqualTo(HgErrorKind.PROTOCOL));
    }

    @Test
    void aBranchmapLineWithoutAName() {
        for (String text : List.of(" ", "   \n", "default " + NODE + "\n \n")) {
            isProtocolError(() -> answering(text).branchmap());
        }
    }

    @Test
    void aBranchmapHeadThatIsNotANode() {
        isProtocolError(() -> answering("default zz\n").branchmap());
        isProtocolError(() -> answering("default " + NODE + "  " + NODE + "\n").branchmap());
    }

    @Test
    void aWellFormedBranchmapIsRead() throws Exception {
        assertThat(answering("a%20b " + NODE + "\n\n").branchmap()).containsOnlyKeys("a b");
    }

    @Test
    void branchesAndBetweenRejectMalformedLines() {
        byte[] node = new byte[20];
        isProtocolError(() -> answering(NODE + " " + NODE + "\n").branches(List.of(node)));
        isProtocolError(() -> answering("").branches(List.of(node)));
        isProtocolError(() -> answering("zz\n").between(List.<byte[][]>of(new byte[][] {node, node})));
    }
}
