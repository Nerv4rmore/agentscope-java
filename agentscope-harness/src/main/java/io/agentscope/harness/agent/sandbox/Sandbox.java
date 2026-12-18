/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.harness.agent.sandbox;

import io.agentscope.core.agent.RuntimeContext;
import java.io.InputStream;
import java.util.Base64;

/**
 * An active sandbox with a fully isolated workspace.
 *
 * <p>Lifecycle:
 * <ol>
 *   <li>Acquire via {@link SandboxClient#create} (new) or {@link SandboxClient#resume} (existing)
 *   <li>Call {@link #start()} — initializes or restores the workspace
 *   <li>Use {@link #exec} for command execution, {@link #persistWorkspace}/{@link #hydrateWorkspace}
 *       for archive operations
 *   <li>Call {@link #stop()} — persists the snapshot (does NOT destroy resources)
 *   <li>Call {@link #shutdown()} — destroys backend resources (tmpdir, container)
 *   <li>Or use {@link #close()} which calls stop + shutdown in sequence
 * </ol>
 *
 * <p>The distinction between {@code stop()} and {@code shutdown()} is critical:
 * <ul>
 *   <li>{@code stop()}: persist snapshot only — safe for both self-managed and user-managed
 *       sandboxes</li>
 *   <li>{@code shutdown()}: destroy backend resources — only called on self-managed sandboxes</li>
 * </ul>
 */
public interface Sandbox extends AutoCloseable {

    void start() throws Exception;

    void stop() throws Exception;

    default void shutdown() throws Exception {
        // no-op by default
    }

    /**
     * Backend maintenance after a successful stop when the harness retains the sandbox.
     * Implementations may reconcile snapshot retention here without destroying the live sandbox.
     * Explicit {@link #shutdown()} and {@link #close()} remain destructive operations.
     */
    default void onRetained() throws Exception {
        // No maintenance by default.
    }

    /**
     * Releases the resources a failed {@link #start()} allocated, without persisting a partial
     * workspace. Called once per failed start for every {@link SandboxReleasePolicy}, before the
     * policy is applied to the sandbox recorded in the state: only this start's own allocations may
     * be destroyed. No-op by default, so override it if {@link #start()} allocates resources,
     * whether or not the backend supports retention.
     */
    default void cleanupAfterStartFailure() throws Exception {}

    @Override
    void close() throws Exception;

    boolean isRunning();

    /**
     * Returns the current serializable state of this sandbox.
     *
     * @return state (may be modified by lifecycle methods)
     */
    SandboxState getState();

    /**
     * Absolute path inside the sandbox that {@link #exec} uses as its working directory, and that
     * workspace-relative file paths resolve against.
     *
     * <p>This is deliberately not {@code getState().getWorkspaceSpec().getRoot()}: the spec root is
     * where a backend projects shared resources (skills, {@code AGENTS.md}) while a backend may run
     * each call in a sub-directory of it (session isolation). Callers that anchor relative paths
     * must use this accessor so file tools and shell commands keep the same view.
     *
     * @return the in-sandbox working directory, or {@code null} when the backend has no such path
     */
    default String workspaceRoot() {
        return null;
    }

    /**
     * Runs a shell command in the sandbox workspace.
     *
     * @param runtimeContext per-call agent context (session, user, attributes); may be {@code null}
     * @param command shell command
     * @param timeoutSeconds max wait in seconds; {@code null} for implementation default.
     *     {@code 0} is implementation-specific: it may mean no deadline (E2B) or an
     *     immediate timeout (Docker)
     */
    ExecResult exec(RuntimeContext runtimeContext, String command, Integer timeoutSeconds)
            throws Exception;

    InputStream persistWorkspace() throws Exception;

    void hydrateWorkspace(InputStream archive) throws Exception;

    /**
     * Uploads a file's raw bytes into the sandbox workspace.
     *
     * <p>Default implementation shells out via {@link #exec}: base64-encodes the content and pipes
     * it through {@code base64 -d} to the destination path. Backends that expose a dedicated
     * upload endpoint (e.g. AgentRun {@code POST /filesystem/upload}) should override this for
     * better efficiency and binary-safety.
     *
     * @param path absolute destination path inside the sandbox
     * @param content raw file bytes
     * @throws Exception if the upload fails
     */
    default void uploadFile(String path, byte[] content) throws Exception {
        String b64 = Base64.getEncoder().encodeToString(content);
        String safePath = path.replace("'", "'\"'\"'");
        String cmd =
                "mkdir -p $(dirname '"
                        + safePath
                        + "') && "
                        + "printf '%s' '"
                        + b64
                        + "' | base64 -d > '"
                        + safePath
                        + "'";
        exec(null, cmd, null);
    }

    /**
     * Downloads a file's raw bytes from the sandbox workspace.
     *
     * <p>Default implementation shells out via {@link #exec}: runs {@code base64 <path>} and
     * MIME-decodes the stdout. Backends that expose a dedicated download endpoint (e.g. AgentRun
     * {@code GET /filesystem/download}) should override this for better efficiency.
     *
     * <p>A truncated stdout means the sandbox capped the command output, so the decoded bytes
     * would be a silently corrupted file — reject it instead (upstream #2923).
     *
     * @param path absolute source path inside the sandbox
     * @return raw file bytes
     * @throws Exception if the download fails or the output was truncated
     */
    default byte[] downloadFile(String path) throws Exception {
        String safePath = path.replace("'", "'\"'\"'");
        ExecResult r = exec(null, "base64 '" + safePath + "'", null);
        if (!r.ok()) {
            throw new java.io.IOException(r.combinedOutput());
        }
        if (r.truncated()) {
            throw new java.io.IOException("File download output was truncated by the sandbox");
        }
        return Base64.getMimeDecoder().decode(r.stdout() != null ? r.stdout() : "");
    }
}
