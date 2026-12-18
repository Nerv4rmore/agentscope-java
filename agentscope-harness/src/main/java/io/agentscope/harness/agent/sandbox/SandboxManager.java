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
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import io.agentscope.harness.agent.skill.runtime.MarketplaceStager;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages the lifecycle of {@link Sandbox} instances for the current call.
 *
 * <p>Acquire priority: {@link SandboxContext#getExternalSandbox()} &gt; {@link
 * SandboxContext#getExternalSandboxState()} &gt; persisted {@link SandboxState} &gt; {@link
 * SandboxClient#create}. Under DELETE, a failed resume falls back to fresh creation while keeping
 * the persisted snapshot id so the workspace restores from the previous archive. RETAIN propagates
 * state-load and resume failures rather than replacing a potentially live instance. A backend
 * may explicitly report that an owned state has no allocation via {@link
 * SandboxException.SandboxNotAllocatedException}; fresh creation then keeps the saved snapshot id.
 *
 * <p>When a {@link SandboxExecutionGuard} is configured, the manager acquires an execution
 * {@link SandboxLease} before sandbox resume/create for isolation keys that are present. The
 * lease is carried by the {@link SandboxAcquireResult} and closed by the caller
 * ({@link io.agentscope.harness.agent.middleware.SandboxLifecycleMiddleware}) after {@link #release},
 * ensuring the full call window is covered.
 *
 * <p>Priority 1 (external sandbox) and Priority 2 (external sandbox state) bypass the guard,
 * since the caller is managing that sandbox externally.
 */
public class SandboxManager {

    private static final Logger log = LoggerFactory.getLogger(SandboxManager.class);

    /**
     * {@link RuntimeContext} string-attribute key carrying the per-call workspace root inside
     * the sandbox (e.g. a per-chat-session working directory). When present, {@link #acquire}
     * injects it into the per-call {@link SandboxClientOptions} via
     * {@link SandboxClientOptions#withCallWorkspaceRoot} on both the resume (Priority 2/3) and
     * create (Priority 4) paths, so backends can isolate each call's file operations into its
     * own directory while sharing the sandbox instance. Applications derive the value from the
     * root chat session id (not {@link RuntimeContext#getSessionId()}, which subagents override
     * with their own {@code sub-*} ids).
     */
    public static final String CALL_WORKSPACE_ROOT_KEY = "sandbox.call.workspace.root";

    private final SandboxClient<?> client;
    private final SessionSandboxStateStore stateStore;
    private final String agentId;
    private final SandboxExecutionGuard executionGuard;

    public SandboxManager(
            SandboxClient<?> client, SessionSandboxStateStore stateStore, String agentId) {
        this(client, stateStore, agentId, SandboxExecutionGuard.noop());
    }

    public SandboxManager(
            SandboxClient<?> client,
            SessionSandboxStateStore stateStore,
            String agentId,
            SandboxExecutionGuard executionGuard) {
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.stateStore = Objects.requireNonNull(stateStore, "stateStore must not be null");
        this.agentId = requireConsistentAgentId(stateStore, agentId);
        this.executionGuard =
                executionGuard != null ? executionGuard : SandboxExecutionGuard.noop();
    }

    /**
     * The execution guard and the persisted slot must be scoped by the <b>same</b> agent id:
     * {@link SandboxManager} uses it for the guard key (see
     * {@link SandboxIsolationKey#forExecutionGuard}), while {@link SessionSandboxStateStore}
     * uses it to compose the slot ({@code sandbox/user/{agentId}/{userId}},
     * {@code sandbox/agent/{agentId}}). If the two ever diverge, equal slots no longer imply
     * equal locks and the guard silently stops serialising the right executions — so fail at
     * build time rather than at first acquire.
     *
     * <p>Also rejects a null/blank agentId here: a blank id would make the guard-key derivation
     * throw on the first call — including on the default {@code noop()} guard path, where a
     * configuration that previously worked would suddenly fail. Failing in the constructor
     * instead moves that to build time.
     *
     * @param stateStore the store whose agent id must match
     * @param agentId the agent id supplied for guard-key derivation
     * @return the validated agent id
     */
    private static String requireConsistentAgentId(
            SessionSandboxStateStore stateStore, String agentId) {
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException(
                    "agentId must not be null or blank: guard-key derivation for the USER scope"
                            + " requires it, and failing at first acquire is harder to diagnose"
                            + " than failing here");
        }
        String storeAgentId = stateStore.getAgentId();
        // getAgentId() returns a final field the store's constructor requires to be non-null,
        // so the equality check below holds unconditionally.
        if (!agentId.equals(storeAgentId)) {
            throw new IllegalArgumentException(
                    "agentId '"
                            + agentId
                            + "' does not match the state store's agent id '"
                            + storeAgentId
                            + "' — guard keys and persisted slots would be scoped by different"
                            + " agents, and equal slots would no longer imply equal locks");
        }
        return agentId;
    }

    public SandboxAcquireResult acquire(
            SandboxContext sandboxContext, RuntimeContext runtimeContext) throws Exception {
        // Priority 1: user-supplied sandbox — guard does not apply
        if (sandboxContext.getExternalSandbox() != null) {
            Sandbox external = sandboxContext.getExternalSandbox();
            log.debug(
                    "[sandbox] Priority 1: using user-managed sandbox: {}",
                    external.getState() != null ? external.getState().getSessionId() : "?");
            return SandboxAcquireResult.userManaged(external);
        }

        SandboxReleasePolicy releasePolicy = sandboxContext.getReleasePolicy();
        if (releasePolicy == SandboxReleasePolicy.RETAIN && !client.supportsRetention()) {
            throw new SandboxException.SandboxConfigurationException(
                    "RETAIN is not supported by this sandbox client");
        }

        // Priority 2: user-supplied state — guard does not apply
        if (sandboxContext.getExternalSandboxState() != null) {
            Sandbox sandbox =
                    typedClient()
                            .resume(
                                    sandboxContext.getExternalSandboxState(),
                                    perCallOptions(sandboxContext, null, runtimeContext));
            log.debug(
                    "[sandbox] Priority 2: resuming from explicit state: {}",
                    sandboxContext.getExternalSandboxState().getSessionId());
            return SandboxAcquireResult.selfManaged(sandbox, SandboxLease.noop(), releasePolicy);
        }

        // Priority 3 / 4: harness-managed — apply guard when a scope key is present
        Optional<SandboxIsolationKey> scopeKey =
                SandboxIsolationKey.resolve(
                        sandboxContext.getIsolationScope(), runtimeContext, agentId);

        if (releasePolicy == SandboxReleasePolicy.RETAIN && scopeKey.isEmpty()) {
            throw new SandboxException.SandboxConfigurationException(
                    "RETAIN requires a stable sandbox isolation key (userId/sessionId or"
                            + " AGENT/GLOBAL scope)");
        }

        SandboxLease lease = SandboxLease.noop();
        if (scopeKey.isPresent()) {
            // The persisted slot key and the guard key differ for USER scope: the slot is
            // sandbox/user/{agentId}/{userId}, so the guard must discriminate by agent too.
            // Otherwise a subagent spawned inside its parent's call window would request the
            // key its parent holds for the whole call and deadlock.
            SandboxIsolationKey guardKey = scopeKey.get().forExecutionGuard(agentId);
            log.debug(
                    "[sandbox] Acquiring execution guard for scope {} (guard key {})",
                    scopeKey.get(),
                    guardKey);
            lease = executionGuard.tryEnter(guardKey);
        }

        try {
            @SuppressWarnings("unchecked")
            SandboxClient<SandboxClientOptions> typedClient =
                    (SandboxClient<SandboxClientOptions>) client;
            String persistedSnapshotId = null;
            if (scopeKey.isPresent()) {
                try {
                    Optional<String> stateJson = stateStore.load(scopeKey.get());
                    if (stateJson.isPresent()) {
                        // 诊断：命中持久化 state，走 Priority 3 resume（复用旧沙箱）
                        log.info(
                                "[sandbox-diag] Priority 3 HIT: resuming from persisted state"
                                        + " (scope={}, stateLen={})",
                                scopeKey.get(),
                                stateJson.get() != null ? stateJson.get().length() : 0);
                        SandboxState state =
                                client.deserializeState(
                                        stateJson.get(), sandboxContext.getSnapshotSpec());
                        // Overwrite stale WorkspaceSpec with current application config
                        if (sandboxContext.getWorkspaceSpec() != null) {
                            WorkspaceSpec perCall = sandboxContext.getWorkspaceSpec().copy();
                            narrowProjectionToCallScope(
                                    perCall, sandboxContext.getIsolationScope(), runtimeContext);
                            state.setWorkspaceSpec(perCall);
                        }
                        if (state.getSnapshot() != null) {
                            persistedSnapshotId = state.getSnapshot().getId();
                        }
                        try {
                            SandboxClientOptions options =
                                perCallOptions(sandboxContext, scopeKey.get().getValue(), runtimeContext);
                            Sandbox sandbox =
                                    options == null
                                            ? client.resume(state)
                                            : typedClient.resume(state, options);
                            return SandboxAcquireResult.selfManaged(sandbox, lease, releasePolicy);
                        } catch (SandboxException.SandboxNotAllocatedException e) {
                            // No existing allocation can be replaced. Reuse the normal create
                            // path with current options and carry over the saved snapshot id.
                            log.debug(
                                    "[sandbox] Persisted state has no allocation: {}",
                                    e.getMessage());
                        }
                    }
                    // 诊断：load 返回空 = 上一轮没写成功 / 写入路径与读取路径不一致 / 被清除
                    log.info(
                            "[sandbox-diag] Priority 3 MISS: no persisted state for scope={}"
                                    + " → falling through to Priority 4 create",
                            scopeKey.get());
                } catch (Exception e) {
                    if (releasePolicy == SandboxReleasePolicy.RETAIN) {
                        // The stored id may still name a live sandbox. Do not overwrite it with
                        // a fresh instance when the state store or deserializer is unavailable.
                        throw e;
                    }
                    log.warn(
                            "[sandbox-diag] Priority 3 ERROR: failed to load persisted state for"
                                    + " scope={}, falling through to fresh create: {}",
                            scopeKey.get(),
                            e.getMessage(),
                            e);
                }
            } else {
                // 诊断：没有 scopeKey（USER/SESSION 缺失关键字段），Priority 3 直接跳过
                log.info(
                        "[sandbox-diag] Priority 3 SKIP: no scope key resolved"
                                + " (isolationScope={}, runtimeContext={})",
                        sandboxContext.getIsolationScope(),
                        runtimeContext);
            }

            log.info(
                    "[sandbox-diag] Priority 4: creating new sandbox (scope={})",
                    scopeKey.isPresent() ? scopeKey.get() : "none");
            WorkspaceSpec spec =
                    sandboxContext.getWorkspaceSpec() != null
                            ? sandboxContext.getWorkspaceSpec().copy()
                            : new WorkspaceSpec();
            narrowProjectionToCallScope(spec, sandboxContext.getIsolationScope(), runtimeContext);

            // Resolve the per-call user id (the discriminating value of the isolation key, e.g.
            // userId for USER scope) so concrete backends can derive per-user sandbox config such
            // as an OSS bucket mount path scoped to the user.
            String callUserId = scopeKey.isPresent() ? scopeKey.get().getValue() : null;
            SandboxClientOptions perCallOptions =
                    perCallOptions(sandboxContext, callUserId, runtimeContext);

            Sandbox sandbox =
                    typedClient().create(spec, sandboxContext.getSnapshotSpec(), perCallOptions);
            carryOverPersistedSnapshotId(
                    sandbox, persistedSnapshotId, sandboxContext.getSnapshotSpec());
            return SandboxAcquireResult.selfManaged(sandbox, lease, releasePolicy);

        } catch (Exception e) {
            // Guard must be released if acquire fails — the caller won't see the result
            lease.close();
            throw e;
        }
    }

    /**
     * Restricts this call's projection to the {@code .skills-cache} subtree that this call
     * actually stages into.
     *
     * <p>Without this, projection walks the whole shared cache and every user's sandbox start
     * uploads the staged skills of every other user who ever touched the workspace. The segment
     * is derived through {@link MarketplaceStager#cacheSegmentFor} rather than the raw isolation
     * key, because the two must agree exactly — a mismatch would silently hydrate an empty
     * subtree and leave the model with no skills at all.
     */
    private static void narrowProjectionToCallScope(
            WorkspaceSpec spec, IsolationScope isolationScope, RuntimeContext runtimeContext) {
        if (spec == null) {
            return;
        }
        String segment = MarketplaceStager.cacheSegmentFor(isolationScope, runtimeContext);
        String applied =
                WorkspaceProjectionApplier.narrowIncludeRoot(
                        spec,
                        MarketplaceStager.CACHE_DIR,
                        MarketplaceStager.CACHE_DIR + "/" + segment);
        if (applied != null) {
            // Emitted per call at debug because a wrong segment is invisible from the outside:
            // it projects an empty subtree and the agent silently loses its skills.
            log.debug(
                    "[sandbox-projection] Narrowed {} to {} (isolationScope={}, userId={})",
                    MarketplaceStager.CACHE_DIR,
                    applied,
                    isolationScope,
                    runtimeContext != null ? runtimeContext.getUserId() : null);
        }
    }

    /**
     * Builds the per-call options passed to {@link SandboxClient#create} /
     * {@link SandboxClient#resume(SandboxState, SandboxClientOptions)}: the per-call user id
     * (isolation key value) plus the per-call workspace root read from the
     * {@link #CALL_WORKSPACE_ROOT_KEY} runtime attribute (session-isolated working directory).
     */
    private SandboxClientOptions perCallOptions(
            SandboxContext sandboxContext, String callUserId, RuntimeContext runtimeContext) {
        String callWorkspaceRoot =
                runtimeContext != null
                        ? runtimeContext.get(CALL_WORKSPACE_ROOT_KEY, String.class)
                        : null;
        return sandboxContext
                .getClientOptions()
                .withCallUserId(callUserId)
                .withCallWorkspaceRoot(callWorkspaceRoot);
    }

    @SuppressWarnings("unchecked")
    private SandboxClient<SandboxClientOptions> typedClient() {
        return (SandboxClient<SandboxClientOptions>) client;
    }

    /**
     * Keeps workspace continuity when a failed resume falls through to a fresh create: points
     * the new sandbox at the snapshot id persisted for this scope, so {@link Sandbox#start()}
     * restores the workspace from the previous archive instead of silently resetting it, and
     * {@link Sandbox#stop()} overwrites that same archive instead of orphaning it. The snapshot
     * is rebuilt from the current spec, so it carries a bound client regardless of how the
     * persisted state deserialized.
     */
    private static void carryOverPersistedSnapshotId(
            Sandbox sandbox, String persistedSnapshotId, SandboxSnapshotSpec snapshotSpec) {
        SandboxState state = sandbox.getState();
        if (persistedSnapshotId == null
                || persistedSnapshotId.isBlank()
                || snapshotSpec == null
                || state == null
                || state.getSnapshot() == null
                || persistedSnapshotId.equals(state.getSnapshot().getId())) {
            return;
        }
        log.info(
                "[sandbox] Resume fell back to fresh create; carrying over snapshot id {} (fresh"
                        + " id was {})",
                persistedSnapshotId,
                state.getSnapshot().getId());
        state.setSnapshot(snapshotSpec.build(persistedSnapshotId));
    }

    public void release(SandboxAcquireResult result) {
        if (result == null) {
            return;
        }
        Sandbox sandbox = result.getSandbox();
        if (sandbox == null) {
            return;
        }

        // User-managed sandboxes (Priority 1) are owned by the caller — the harness must not
        // stop/snapshot or shutdown them, since the caller relies on the sandbox staying alive
        // across multiple acquire/release cycles (e.g. a registry that reuses one container per
        // user across the browser path and successive agent turns).
        if (!result.isSelfManaged()) {
            return;
        }

        boolean stopped = false;
        try {
            sandbox.stop();
            stopped = true;
        } catch (Exception e) {
            log.warn("[sandbox] Sandbox stop failed: {}", e.getMessage(), e);
        }

        if (result.getReleasePolicy() == SandboxReleasePolicy.RETAIN) {
            // A failed persist must not prune snapshots still referenced by the last archive.
            if (stopped) {
                try {
                    sandbox.onRetained();
                } catch (Exception e) {
                    log.warn(
                            "[sandbox] Retained sandbox maintenance failed: {}", e.getMessage(), e);
                }
            }
            return;
        }

        try {
            sandbox.shutdown();
        } catch (Exception e) {
            log.warn("[sandbox] Sandbox shutdown failed: {}", e.getMessage(), e);
        }
    }

    /**
     * Cleans up the allocations a failed start made, without overwriting the previous snapshot.
     * Called for every {@link SandboxReleasePolicy} before the policy is applied: the backend
     * distinguishes new allocations from pre-existing retained resources, so an instance that
     * existed before the failed start is never destroyed.
     *
     * @throws Exception propagated from {@link Sandbox#cleanupAfterStartFailure()}
     */
    public void discard(SandboxAcquireResult result) throws Exception {
        if (result == null || !result.isSelfManaged() || result.getSandbox() == null) {
            return;
        }
        result.getSandbox().cleanupAfterStartFailure();
    }

    public void persistState(
            SandboxAcquireResult result,
            SandboxContext sandboxContext,
            RuntimeContext runtimeContext) {
        if (result == null || result.getSandbox() == null) {
            return;
        }
        // User-managed sandboxes carry their own persistence story (the registry owns the
        // lifecycle). Writing through the harness state store would double-track state and
        // could conflict with the caller's snapshot policy.
        if (!result.isSelfManaged()) {
            return;
        }
        SandboxState state = result.getSandbox().getState();
        if (state == null) {
            return;
        }

        Optional<SandboxIsolationKey> scopeKey =
                SandboxIsolationKey.resolve(
                        sandboxContext != null ? sandboxContext.getIsolationScope() : null,
                        runtimeContext,
                        agentId);
        if (scopeKey.isEmpty()) {
            // 诊断：写盘时解析不出 scopeKey（与读侧一致地跳过），下一轮 load 自然 MISS
            log.info(
                    "[sandbox-diag] persistState SKIP: no scope key resolved"
                            + " (isolationScope={}, runtimeContext={})",
                    sandboxContext != null ? sandboxContext.getIsolationScope() : null,
                    runtimeContext);
            return;
        }

        try {
            String json = client.serializeState(state);
            stateStore.save(scopeKey.get(), json);
            // 诊断：写盘成功，记录 scopeKey + sessionId + state 长度，便于和读侧 load 对照
            log.info(
                    "[sandbox-diag] persistState OK: scope={}, sandboxId={}, sessionId={},"
                            + " stateLen={}",
                    scopeKey.get(),
                    state.getSessionId() != null ? state.getSessionId() : "?",
                    state.getSessionId(),
                    json != null ? json.length() : 0);
        } catch (Exception e) {
            // 诊断：写盘抛异常 = 下一轮 load 必然 MISS 的直接原因
            log.warn(
                    "[sandbox-diag] persistState ERROR: scope={}, error={}",
                    scopeKey.get(),
                    e.getMessage(),
                    e);
        }
    }

    public void clearState(SandboxContext sandboxContext, RuntimeContext runtimeContext) {
        Optional<SandboxIsolationKey> scopeKey =
                SandboxIsolationKey.resolve(
                        sandboxContext != null ? sandboxContext.getIsolationScope() : null,
                        runtimeContext,
                        agentId);
        if (scopeKey.isEmpty()) {
            return;
        }

        try {
            stateStore.delete(scopeKey.get());
        } catch (Exception e) {
            log.warn("[sandbox] Failed to clear sandbox state: {}", e.getMessage(), e);
        }
    }
}
