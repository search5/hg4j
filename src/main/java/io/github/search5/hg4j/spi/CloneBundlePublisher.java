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
package io.github.search5.hg4j.spi;

/**
 * Callback that publishes and withdraws clone bundles. The application registers it instead of the library running
 * external programs ({@code upload-command}, {@code delete-command}). It is set on the environment
 * ({@code HgEnvironment.Builder.cloneBundlePublisher}).
 *
 * <p>This is the only exception to the functional interface rule (one abstract method), because the two methods
 * refer to the same external storage. To use two lambdas (Java and Kotlin alike), combine them with
 * {@link #of(Action, Action)}.
 *
 * @apiNote Calls are made on the thread that runs the clone bundle check: a thread of the environment's executor (virtual threads
 *     by default) for the check after a write, or the calling thread for {@code CloneBundlesCommand}; the check waits for each
 *     call to finish. They hold no repository lock and are outside any repository transaction. Calls for the same bundle (same name) never
 *     overlap and are made one after another. An exception (even an {@code Error}) does not damage the repository.
 *     A slow callback never blocks push, pull or reads.
 * @apiNote If {@link #publish} fails, the bundle is not added to the list and the next check tries again. If
 *     {@link #withdraw} fails, the bundle has already left the list, the file and the application's copy stay, and the
 *     next check calls it again.
 * @apiNote Without a callback, bundles are only served inline.
 */
public interface CloneBundlePublisher {

    /**
     * Called after a new bundle is complete; the application uploads it to a file server or object store.
     *
     * @param bundle description of the bundle
     * @throws Exception on failure; the bundle is then not listed
     */
    void publish(PublishedBundle bundle) throws Exception;

    /**
     * Called for every bundle removed from the list; the application deletes what it uploaded.
     *
     * @param bundle description of the bundle
     * @throws Exception on failure; the call is repeated at the next check
     */
    void withdraw(PublishedBundle bundle) throws Exception;

    /** One side of the callback, publish or withdraw, usable as a lambda. */
    @FunctionalInterface
    interface Action {
        /**
         * Performs the action.
         *
         * @param bundle description of the bundle
         * @throws Exception on failure
         */
        void accept(PublishedBundle bundle) throws Exception;
    }

    /**
     * Combines two lambdas into one callback.
     *
     * @param publish the publish action
     * @param withdraw the withdraw action
     * @return the combined callback
     */
    static CloneBundlePublisher of(Action publish, Action withdraw) {
        return new CloneBundlePublisher() {
            @Override
            public void publish(PublishedBundle bundle) throws Exception {
                publish.accept(bundle);
            }

            @Override
            public void withdraw(PublishedBundle bundle) throws Exception {
                withdraw.accept(bundle);
            }
        };
    }
}
