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

import io.agentscope.harness.agent.sandbox.layout.DirEntry;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceEntry;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceProjectionEntry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

/**
 * Builds a deterministic archive payload for workspace projection entries.
 *
 * <p>The payload contains:
 * <ul>
 *   <li>projected files as a tar archive (for sandbox hydration)</li>
 *   <li>a content hash used to skip unchanged projections across calls</li>
 * </ul>
 */
public final class WorkspaceProjectionApplier {

    private WorkspaceProjectionApplier() {}

    /**
     * Whether any projection entry in the spec is marked as managed by the capability
     * grant layer. Only marked specs run the authoritative (revoking) application;
     * unmarked specs keep the generic overlay semantics, so the authorization fix does
     * not change projection behaviour for everyone else.
     *
     * @param spec the workspace spec to inspect ({@code null} counts as unmanaged)
     * @return {@code true} when at least one projection entry is grant-managed
     */
    public static boolean isAuthorizationManaged(WorkspaceSpec spec) {
        if (spec == null || spec.getEntries() == null) {
            return false;
        }
        List<WorkspaceProjectionEntry> projections = new ArrayList<>();
        collectProjectionEntries(spec.getEntries(), projections);
        return projections.stream().anyMatch(WorkspaceProjectionEntry::isAuthorizationManaged);
    }

    /**
     * Merged {@code revokeRoots} of the managed projection entries: the whole projection
     * namespaces a rebuild must clear (e.g. the {@code .skills-cache} tree) so that no
     * stale file of any earlier era survives. Empty when the spec is unmanaged or no
     * managed entry declared its roots.
     *
     * @param spec the workspace spec to inspect
     * @return the deduplicated, order-preserving namespace roots to clear on rebuild
     */
    public static List<String> managedRevokeRoots(WorkspaceSpec spec) {
        if (spec == null || spec.getEntries() == null) {
            return List.of();
        }
        List<WorkspaceProjectionEntry> projections = new ArrayList<>();
        collectProjectionEntries(spec.getEntries(), projections);
        Set<String> roots = new LinkedHashSet<>();
        for (WorkspaceProjectionEntry entry : projections) {
            if (entry.isAuthorizationManaged() && entry.getRevokeRoots() != null) {
                roots.addAll(entry.getRevokeRoots());
            }
        }
        return List.copyOf(roots);
    }

    /**
     * Builds projection payload from all {@link WorkspaceProjectionEntry} items in the spec.
     */
    public static ProjectionPayload build(WorkspaceSpec spec) throws Exception {
        ProjectionPlan plan = prepare(spec);
        return plan == null
                ? null
                : new ProjectionPayload(
                        plan.hash(), plan.archive(), plan.paths().size(), plan.paths());
    }

    /** Capture one consistent view. Avoid creating a tar until the backend needs one. */
    static ProjectionPlan prepare(WorkspaceSpec spec) throws Exception {
        if (spec == null || spec.getEntries().isEmpty()) {
            return null;
        }
        List<WorkspaceProjectionEntry> entries = new ArrayList<>();
        collectProjectionEntries(spec.getEntries(), entries);
        if (entries.isEmpty()) {
            return null;
        }

        Map<String, Path> projectedFiles = collectProjectedFiles(entries);
        List<Map.Entry<String, Path>> ordered = new ArrayList<>(projectedFiles.entrySet());
        ordered.sort(Comparator.comparing(Map.Entry::getKey));

        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        List<SourceFile> sources = new ArrayList<>(ordered.size());
        for (Map.Entry<String, Path> file : ordered) {
            String rel = file.getKey();
            Path src = file.getValue();
            byte[] content = Files.readAllBytes(src);
            int mode = TarFileModes.modeOf(src);
            // Preserve the persisted hash format, including permission-only changes.
            digest.update(rel.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update((byte) (mode >>> 8));
            digest.update((byte) mode);
            digest.update(content);
            sources.add(new SourceFile(rel, mode, content));
        }
        return new ProjectionPlan(HexFormat.of().formatHex(digest.digest()), sources);
    }

    private record SourceFile(String path, int mode, byte[] bytes) {}

    /** A projected file's relative path, POSIX permissions, byte count and content digest. */
    public record Fingerprint(String path, int mode, long size, String sha256) {}

    /** Request-scoped projection. The digest, backend comparison and archive use the same bytes. */
    public static final class ProjectionPlan {
        private final String hash;
        private final List<SourceFile> sources;
        private final List<String> paths;

        private ProjectionPlan(String hash, List<SourceFile> sources) {
            this.hash = hash;
            this.sources = sources;
            this.paths = sources.stream().map(SourceFile::path).toList();
        }

        public String hash() {
            return hash;
        }

        public List<String> paths() {
            return paths;
        }

        /** Compute per-file hashes only for backends which need a differential transfer. */
        public List<Fingerprint> fingerprints() throws NoSuchAlgorithmException {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            List<Fingerprint> result = new ArrayList<>(sources.size());
            for (SourceFile file : sources) {
                result.add(
                        new Fingerprint(
                                file.path(),
                                file.mode(),
                                file.bytes().length,
                                HexFormat.of().formatHex(sha.digest(file.bytes()))));
            }
            return List.copyOf(result);
        }

        public byte[] archive() throws IOException {
            return archive(null);
        }

        /** Only source entries can be written. A backend response cannot add paths to the tar. */
        public byte[] archive(Set<String> selected) throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            // Always use UTF-8 so non-ASCII names match the revocation manifest on every host.
            try (TarArchiveOutputStream tar =
                    new TarArchiveOutputStream(baos, StandardCharsets.UTF_8.name())) {
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
                for (SourceFile file : sources) {
                    if (selected != null && !selected.contains(file.path())) continue;
                    TarArchiveEntry entry = new TarArchiveEntry(file.path());
                    entry.setMode(file.mode());
                    entry.setSize(file.bytes().length);
                    tar.putArchiveEntry(entry);
                    tar.write(file.bytes());
                    tar.closeArchiveEntry();
                }
                tar.finish();
            }
            return baos.toByteArray();
        }
    }

    /**
     * Swaps one of the projection's include roots for a narrower one (e.g. {@code .skills-cache}
     * → {@code .skills-cache/<scope>}), so a call does not hydrate content staged for other
     * isolation scopes. No-op when the entry or the root is absent.
     *
     * <p>Installs a fresh entry rather than mutating the one it finds: {@link
     * WorkspaceSpec#copy()} shares {@link WorkspaceEntry} instances between the build-time spec
     * and every per-call copy, so an in-place edit would narrow the projection for all callers,
     * not just this one.
     *
     * @param spec    the per-call spec to narrow; ignored when {@code null}
     * @param from    the include root to replace, relative to the projection source root
     * @param to      the narrowed include root, relative to the same source root
     * @return {@code to} when the root was narrowed, {@code null} when nothing was changed
     */
    public static String narrowIncludeRoot(WorkspaceSpec spec, String from, String to) {
        if (spec == null || from == null || to == null) {
            return null;
        }
        Map<String, WorkspaceEntry> entries = spec.getEntries();
        if (!(entries.get(WorkspaceProjectionEntry.ENTRY_KEY)
                instanceof WorkspaceProjectionEntry projection)) {
            return null;
        }
        List<String> roots = projection.getIncludeRoots();
        int at = roots.indexOf(from);
        if (at < 0 || from.equals(to)) {
            return null;
        }
        List<String> narrowed = new ArrayList<>(roots);
        narrowed.set(at, to);
        WorkspaceProjectionEntry replacement = new WorkspaceProjectionEntry();
        replacement.setSourceRoot(projection.getSourceRoot());
        replacement.setIncludeRoots(narrowed);
        replacement.setEphemeral(projection.isEphemeral());
        Map<String, WorkspaceEntry> swapped = new LinkedHashMap<>(entries);
        swapped.put(WorkspaceProjectionEntry.ENTRY_KEY, replacement);
        spec.setEntries(swapped);
        return to;
    }

    private static void collectProjectionEntries(
            Map<String, WorkspaceEntry> map, List<WorkspaceProjectionEntry> out) {
        for (WorkspaceEntry entry : map.values()) {
            if (entry instanceof WorkspaceProjectionEntry projection) {
                out.add(projection);
            } else if (entry instanceof DirEntry dir && !dir.getChildren().isEmpty()) {
                collectProjectionEntries(dir.getChildren(), out);
            }
        }
    }

    private static Map<String, Path> collectProjectedFiles(List<WorkspaceProjectionEntry> entries)
            throws IOException {
        Map<String, Path> files = new LinkedHashMap<>();
        for (WorkspaceProjectionEntry entry : entries) {
            if (entry.getSourceRoot() == null || entry.getSourceRoot().isBlank()) {
                continue;
            }
            Path sourceRoot = Path.of(entry.getSourceRoot()).toAbsolutePath().normalize();
            if (!Files.exists(sourceRoot) || isRuntimeDirectory(sourceRoot.getFileName())) {
                continue;
            }
            Path realSourceRoot = sourceRoot.toRealPath();
            if (isJournalTree(realSourceRoot)) {
                continue;
            }
            for (String root : entry.getIncludeRoots()) {
                if (root == null || root.isBlank()) {
                    continue;
                }
                Path resolved = sourceRoot.resolve(root).normalize();
                if (!resolved.startsWith(sourceRoot)
                        || containsRuntimeDirectory(sourceRoot.relativize(resolved))
                        || !Files.exists(resolved)) {
                    continue;
                }
                // Native Thread journals belong to the host even when a projected directory
                // contains a caller's workspace namespace.
                if (isRuntimeTarget(realSourceRoot, resolved)) {
                    continue;
                }
                if (Files.isRegularFile(resolved)) {
                    files.put(normalizePath(root), resolved);
                } else if (Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS)) {
                    collectDirectory(sourceRoot, realSourceRoot, resolved, files);
                }
            }
        }
        return files;
    }

    private static void collectDirectory(
            Path sourceRoot, Path realSourceRoot, Path directory, Map<String, Path> files)
            throws IOException {
        boolean windows = directory.getFileSystem().getSeparator().equals("\\");
        // Preserve depth-first visit order without one open directory or Java frame per level.
        var stack = new ArrayDeque<Iterator<Path>>();
        stack.push(directoryEntries(directory));
        while (!stack.isEmpty()) {
            var entries = stack.peek();
            if (!entries.hasNext()) {
                stack.pop();
                continue;
            }
            Path child = entries.next();
            if (isRuntimeDirectory(child.getFileName())) {
                continue;
            }
            var attrs =
                    Files.readAttributes(
                            child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isDirectory()) {
                // Windows junctions may be reported as ordinary directories.
                if (!windows || !isRuntimeTarget(realSourceRoot, child)) {
                    stack.push(directoryEntries(child));
                }
            } else if (attrs.isRegularFile()
                    || (attrs.isSymbolicLink()
                            && Files.isRegularFile(child)
                            && !isRuntimeTarget(realSourceRoot, child))) {
                files.put(normalizePath(sourceRoot.relativize(child).toString()), child);
            }
        }
    }

    private static Iterator<Path> directoryEntries(Path directory) throws IOException {
        var paths = new ArrayList<Path>();
        try (var entries = Files.newDirectoryStream(directory)) {
            entries.forEach(paths::add);
        } catch (DirectoryIteratorException traversalFailure) {
            throw traversalFailure.getCause();
        }
        return paths.iterator();
    }

    private static boolean isJournalTree(Path path) {
        // The runtime root itself, POSIX agent objects, and the Windows SQLite database.
        Path previous = null;
        for (Path segment : path) {
            if (isRuntimeDirectory(previous)) {
                String name = segment.toString().toLowerCase(Locale.ROOT);
                if (name.equals("agents")
                        || name.equals("journal.sqlite3")
                        || name.startsWith("journal.sqlite3-")) {
                    return true;
                }
            }
            previous = segment;
        }
        return isRuntimeDirectory(previous);
    }

    private static boolean isRuntimeTarget(Path realSourceRoot, Path path) throws IOException {
        Path realPath = path.toRealPath();
        return realPath.startsWith(realSourceRoot)
                ? containsRuntimeDirectory(realSourceRoot.relativize(realPath))
                : containsRuntimeDirectory(realPath);
    }

    private static boolean containsRuntimeDirectory(Path path) {
        for (Path segment : path) {
            if (isRuntimeDirectory(segment)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRuntimeDirectory(Path segment) {
        return segment != null && ".agentscope-runtime".equalsIgnoreCase(segment.toString());
    }

    private static String normalizePath(String path) {
        return path.replace('\\', '/');
    }

    /**
     * Projection result used at sandbox start.
     *
     * @param hash deterministic hash over projected file paths, modes and bytes
     * @param tarBytes tar archive containing projected files
     * @param fileCount number of projected files
     * @param paths workspace-relative POSIX paths of the projected files; the sandbox keeps
     *     the last applied list so a later, narrower projection can revoke exactly these
     *     files (authoritative replace, never overlay)
     */
    public record ProjectionPayload(
            String hash, byte[] tarBytes, int fileCount, List<String> paths) {

        /**
         * Compatibility constructor for the pre-manifest three-component shape; the
         * recorded path list defaults to empty (nothing revocable). Prefer the canonical
         * constructor.
         *
         * @param hash deterministic hash over projected file paths, modes and bytes
         * @param tarBytes tar archive containing projected files
         * @param fileCount number of projected files
         */
        public ProjectionPayload(String hash, byte[] tarBytes, int fileCount) {
            this(hash, tarBytes, fileCount, List.of());
        }
    }
}
