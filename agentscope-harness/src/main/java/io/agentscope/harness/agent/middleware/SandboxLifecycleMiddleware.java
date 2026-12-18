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
package io.agentscope.harness.agent.middleware;

import io.agentscope.core.agent.CapabilitySurface;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.sandbox.PinnedSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.filesystem.spec.SandboxFilesystemSpec;
import io.agentscope.harness.agent.sandbox.SandboxAcquireResult;
import io.agentscope.harness.agent.sandbox.SandboxContext;
import io.agentscope.harness.agent.sandbox.SandboxManager;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceEntry;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceProjectionEntry;
import io.agentscope.harness.agent.skill.runtime.MarketplaceStager;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/** 按调用绑定懒加载沙箱，待共享异步任务结束后释放并持久化状态。 */
public class SandboxLifecycleMiddleware implements HarnessRuntimeMiddleware {

    private static final Logger log = LoggerFactory.getLogger(SandboxLifecycleMiddleware.class);

    private final SandboxManager sandboxManager;
    private final SandboxBackedFilesystem filesystemProxy;
    private volatile BeforeSandboxStart beforeStartCallback;
    private volatile boolean projectionAwareCallback;

    public SandboxLifecycleMiddleware(
            SandboxManager sandboxManager, SandboxBackedFilesystem filesystemProxy) {
        this.sandboxManager = sandboxManager;
        this.filesystemProxy = filesystemProxy;
    }

    /** 生命周期由 HarnessAgent 显式驱动，不参与扩展点调度。 */
    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.noneOf(ExtensionPoint.class);
    }

    /**
     * Before-start callback that can also narrow the projected {@code .skills-cache} subtree.
     * Runs before the sandbox session is bound and before {@link
     * io.agentscope.harness.agent.sandbox.Sandbox#start()} applies workspace projection.
     */
    @FunctionalInterface
    public interface BeforeSandboxStart {

        /**
         * Materialises pre-start host resources (e.g. stages {@code .skills-cache/}).
         *
         * @param ctx the per-call {@link RuntimeContext}
         * @return the {@code .skills-cache} projection roots this call is granted — the
         *     configured whole-tree {@code .skills-cache} include-root is replaced by these
         *     explicit per-skill subtrees; {@code null} keeps the configured projection
         */
        List<String> beforeStart(RuntimeContext ctx);
    }

    /**
     * Registers a callback that runs before the sandbox session is bound and before
     * {@link io.agentscope.harness.agent.sandbox.Sandbox#start()} applies workspace projection.
     * This allows callers to materialise resources on the host workspace (e.g.
     * {@code .skills-cache/}) so that projection picks them up in the same call. The callback
     * cannot narrow the projection; see {@link #setProjectionAwareBeforeStart(BeforeSandboxStart)}.
     *
     * @param callback receives the per-call {@link RuntimeContext}; may be {@code null} to clear
     */
    public void setBeforeStartCallback(Consumer<RuntimeContext> callback) {
        this.projectionAwareCallback = false;
        this.beforeStartCallback =
                callback != null
                        ? ctx -> {
                            callback.accept(ctx);
                            return null;
                        }
                        : null;
    }

    /**
     * Registers a projection-aware before-start callback: besides materialising pre-start host
     * resources, its return value narrows the {@code .skills-cache} workspace projection to the
     * explicit per-skill cache roots granted for this call (grant-layer guarantee: cache
     * directories staged by earlier calls under wider grants stay on disk but no longer project
     * into this call's sandbox). The shared configured {@link SandboxContext} is never mutated —
     * narrowing derives a per-call copy, so concurrent calls keep independent views.
     *
     * @param callback the before-start hook; may be {@code null} to clear
     */
    public void setProjectionAwareBeforeStart(BeforeSandboxStart callback) {
        this.projectionAwareCallback = callback != null;
        this.beforeStartCallback = callback;
    }

    /**
     * Binds the sandbox lifecycle for the current call. Runs on the harness call path (before
     * the agent's reasoning begins) so the sandbox is available for both the
     * {@code call()} and {@code streamEvents()} flows.
     *
     * @param ctx the per-call RuntimeContext (must not be null)
     */
    public void acquireForCall(RuntimeContext ctx) {
        if (ctx == null) {
            return;
        }
        SandboxContext sandboxContext = ctx.get(SandboxContext.class);
        if (sandboxContext == null) {
            return;
        }
        try {
            BeforeSandboxStart cb = beforeStartCallback;
            // A projection-aware callback carries the authorization decision for the cache
            // subtree: when it fails, nothing of the cache may project (fail-closed). The
            // legacy Consumer variant carries no grant decision — its failure keeps the
            // configured projection (historical behaviour).
            boolean projectionAware = cb != null && projectionAwareCallback;
            List<String> cacheRoots = null;
            if (cb != null) {
                try {
                    cacheRoots = cb.beforeStart(ctx);
                } catch (Exception e) {
                    log.warn(
                            "[sandbox-mw] beforeStartCallback failed; {}: {}",
                            projectionAware
                                    ? "failing closed — no .skills-cache projects for this call"
                                    : "proceeding with sandbox start",
                            e.getMessage(),
                            e);
                    if (projectionAware) {
                        cacheRoots = List.of();
                    }
                }
            }
            if (cacheRoots != null) {
                boolean authorizationEngaged = isAuthorizationEngaged(ctx);
                SandboxContext narrowed =
                        narrowSkillsCacheProjection(
                                sandboxContext, cacheRoots, authorizationEngaged);
                if (narrowed == sandboxContext) {
                    if (cacheRoots.isEmpty()) {
                        // Nothing granted, nothing narrowable — expected for cache-less specs.
                        log.debug(
                                "[sandbox-mw] no cache projection entry to narrow for this"
                                        + " sandbox");
                    } else {
                        log.warn(
                                "[sandbox-mw] projection-aware callback produced cache roots"
                                        + " but the workspace spec has no .skills-cache"
                                        + " projection entry; grant narrowing is NOT applied"
                                        + " to this sandbox (external sandbox or misconfigured"
                                        + " spec?)");
                    }
                } else if (authorizationEngaged
                        && (sandboxContext.getExternalSandbox() != null
                                || sandboxContext.getExternalSandboxState() != null)) {
                    // The narrowed spec is silently discarded by the external-sandbox
                    // acquire priorities — surface it instead of a silent unmanaged cache.
                    log.warn(
                            "[sandbox-mw] grant narrowing derived for an external sandbox"
                                    + " context; external sandboxes project by their own spec"
                                    + " and ignore the narrowed workspaceSpec (no revocation"
                                    + " applies)");
                }
                sandboxContext = narrowed;
            }
            filesystemProxy.bindLifecycle(sandboxManager, sandboxContext, ctx);
            if (sandboxContext.getExternalSandbox() != null
                    || sandboxContext.getExternalSandboxState() != null) {
                filesystemProxy.requireSandbox(ctx);
            }
        } catch (Exception e) {
            log.error("[sandbox-mw] Failed to acquire/start sandbox", e);
            throw new RuntimeException(e);
        }
    }

    public void releaseForCall(RuntimeContext ctx) {
        if (ctx == null) {
            return;
        }
        // 异步子任务延迟释放时仍使用原绑定，不受调用方复用上下文的影响。
        RuntimeContext releaseContext = RuntimeContext.builder(ctx).build();
        filesystemProxy.requestRelease(releaseContext, () -> releaseNow(releaseContext));
    }

    private void releaseNow(RuntimeContext ctx) {
        SandboxAcquireResult result = filesystemProxy.consumeAcquireResult(ctx);
        log.info(
                "[sandbox-diag] releaseForCall: sessionId={}, userId={}, acquired={}",
                ctx.getSessionId(),
                ctx.getUserId(),
                result != null);
        if (result == null) {
            return;
        }
        if (!result.beginRelease()) {
            return;
        }
        try {
            // 先释放，再保存 stop 更新后的工作区及快照状态。
            try {
                markMirrorSandboxReleased(result);
                sandboxManager.release(result);
            } catch (Exception e) {
                log.warn("[sandbox-mw] Failed to release sandbox session", e);
            }
            try {
                sandboxManager.persistState(result, ctx.get(SandboxContext.class), ctx);
            } catch (Exception e) {
                log.warn("[sandbox-mw] Failed to persist sandbox state", e);
            }
        } finally {
            result.getLease().close();
        }
    }

    private static void markMirrorSandboxReleased(SandboxAcquireResult result) {
        if (result.isSelfManaged()) {
            PinnedSandboxFilesystem.markSandboxReleased(result.getSandbox());
        }
    }

    /**
     * Replaces the configured whole-tree {@code .skills-cache} include-root with the explicit
     * per-skill cache subtrees of this call, on a derived {@link SandboxContext}/{@link
     * WorkspaceSpec} copy. The shared configured context is never mutated, so concurrent calls
     * against the same agent bean keep independent projection views (issue #2490's per-call
     * binding, applied to the spec). Contexts whose projection does not cover {@code
     * .skills-cache} are returned unchanged.
     *
     * @param original the per-call sandbox context from the {@link RuntimeContext}
     * @param cacheRoots the granted {@code .skills-cache} subtrees (workspace-relative,
     *     forward slashes); an empty list removes the cache from projection entirely
     * @param authorizationEngaged whether this call runs under a restricted capability
     *     surface: managed (revoking) semantics are gated on authorization being engaged,
     *     so deployments that never enable the grant layer keep the generic overlay
     *     projection behaviour regardless of stager presence
     * @return a derived context with the narrowed projection, or {@code original} when nothing
     *     can (or needs to) be narrowed
     */
    private static SandboxContext narrowSkillsCacheProjection(
            SandboxContext original, List<String> cacheRoots, boolean authorizationEngaged) {
        WorkspaceSpec spec = original.getWorkspaceSpec();
        if (spec == null) {
            return original;
        }
        WorkspaceEntry entry =
                spec.getEntries().get(SandboxFilesystemSpec.WORKSPACE_PROJECTION_ENTRY_KEY);
        if (!(entry instanceof WorkspaceProjectionEntry projection) || !hasCacheRoot(projection)) {
            return original;
        }
        WorkspaceSpec narrowedSpec = spec.copy();
        WorkspaceProjectionEntry narrowed = new WorkspaceProjectionEntry();
        narrowed.setSourceRoot(projection.getSourceRoot());
        narrowed.setEphemeral(projection.isEphemeral());
        // The narrowing itself (per-skill cache subtrees of this call's enabled set) is
        // the maintainer-requested per-call projection constraint ("需要约束当前调用
        // 可访问/投影的文件集合") and applies whenever a stager is wired. The managed
        // marker — authoritative revocation and rebuild — is additionally gated on the
        // call running under a restricted capability surface: deployments that never
        // enable the grant layer keep pure overlay semantics. The revoke roots name the
        // whole cache namespace so a managed pass that cannot trust its bookkeeping can
        // rebuild it.
        narrowed.setAuthorizationManaged(authorizationEngaged);
        if (authorizationEngaged) {
            narrowed.setRevokeRoots(List.of(MarketplaceStager.CACHE_DIR));
        }
        List<String> roots =
                new ArrayList<>(projection.getIncludeRoots().size() + cacheRoots.size());
        for (String root : projection.getIncludeRoots()) {
            // Variant spellings of the cache root (leading ./, trailing /) project the
            // same tree; normalize the match so narrowing is never silently disabled.
            if (!isCacheRoot(root)) {
                roots.add(root);
            }
        }
        roots.addAll(cacheRoots);
        narrowed.setIncludeRoots(roots);
        Map<String, WorkspaceEntry> entries = new LinkedHashMap<>(narrowedSpec.getEntries());
        entries.put(SandboxFilesystemSpec.WORKSPACE_PROJECTION_ENTRY_KEY, narrowed);
        narrowedSpec.setEntries(entries);
        return SandboxContext.builder()
                .client(original.getClient())
                .clientOptions(original.getClientOptions())
                .workspaceSpec(narrowedSpec)
                .snapshotSpec(original.getSnapshotSpec())
                .externalSandbox(original.getExternalSandbox())
                .externalSandboxState(original.getExternalSandboxState())
                .isolationScope(original.getIsolationScope())
                .releasePolicy(original.getReleasePolicy())
                .build();
    }

    private static boolean hasCacheRoot(WorkspaceProjectionEntry projection) {
        return projection.getIncludeRoots().stream()
                .anyMatch(SandboxLifecycleMiddleware::isCacheRoot);
    }

    /**
     * Variant-tolerant cache-root match: any spelling that resolves to the same tree as
     * the canonical {@code .skills-cache} (leading {@code ./}, trailing {@code /},
     * interior {@code //} or {@code .} segments) counts, mirroring how
     * {@code WorkspaceProjectionApplier} normalizes roots — a variant spelling must not
     * silently disable narrowing.
     */
    private static boolean isCacheRoot(String root) {
        if (root == null || root.isBlank()) {
            return false;
        }
        try {
            return java.nio.file.Path.of(root)
                    .normalize()
                    .equals(java.nio.file.Path.of(MarketplaceStager.CACHE_DIR));
        } catch (java.nio.file.InvalidPathException e) {
            // A merely-configured root with platform-illegal characters is a non-match,
            // not a call failure (it fails later in staging if it is ever used at all).
            return false;
        }
    }

    /**
     * Whether this call runs under an engaged authorization: a restricted capability
     * surface on the context. Unrestricted (or absent) surfaces mean the grant layer is
     * not in play and projections keep the generic overlay semantics.
     */
    private static boolean isAuthorizationEngaged(RuntimeContext ctx) {
        CapabilitySurface surface = ctx != null ? ctx.get(CapabilitySurface.class) : null;
        return surface != null && !surface.isUnrestricted();
    }
}
