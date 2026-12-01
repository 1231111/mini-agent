package com.miniagent.agent.sandbox.artifact;

import com.miniagent.agent.sandbox.spi.SandboxExecutionRequest;
import com.miniagent.agent.sandbox.spi.SandboxInputArtifact;
import com.miniagent.agent.tool.WorkspaceContext;
import com.miniagent.common.context.OwnerContext;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Tenant/user-isolated facade over local content-addressed storage.
 * It accepts no owner or path from the task: the current authenticated owner
 * and workspace session determine the only child store that can be opened.
 */
public final class OwnerScopedSandboxArtifactStore {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final String OWNER_PREFIX = "owner-";
    private static final byte[] OWNER_SCOPE_DOMAIN = "miniagent-sandbox-owner-scope-v1".getBytes(StandardCharsets.US_ASCII);
    private static final Set<PosixFilePermission> PRIVATE_DIRECTORY_PERMISSIONS = Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
    private static final Set<AclEntryPermission> OWNER_ACL_PERMISSIONS = Set.copyOf(EnumSet.allOf(AclEntryPermission.class));

    private final Path baseRoot;
    private final List<DirectoryPin> basePins;
    private final ConcurrentHashMap<String, FileSandboxArtifactStore> ownerStores = new ConcurrentHashMap<>();

    /** The root must already exist and be private to the service identity. */
    public OwnerScopedSandboxArtifactStore(Path privateBaseRoot) throws IOException {
        if (privateBaseRoot == null || !privateBaseRoot.isAbsolute())
            throw new IllegalArgumentException("artifact base root must be an existing absolute deployment path");
        this.baseRoot = privateBaseRoot.normalize();
        if (!this.baseRoot.equals(privateBaseRoot)) throw new IOException("artifact base root must already be normalized");
        this.basePins = pinDirectoryChain(baseRoot);
        requirePrivatePosixDirectory(baseRoot);
    }

    /** Stores immutable bundle bytes beneath the authenticated tenant/user child. */
    public SandboxInputArtifact putInput(List<SandboxBundleCodec.Entry> entries) throws IOException {
        Scope scope = currentScope();
        requireBaseUnchanged();
        String ownerKey = ownerDirectoryKey(scope.tenantId(), scope.ownerId());
        FileSandboxArtifactStore store = ownerStore(ownerKey, true);
        requireBaseUnchanged();
        return store.putInput(entries);
    }

    /**
     * Opens only the current owner's digest after proving the complete request
     * tenant/user/session is identical to the bound authentication/workspace.
     * Missing owner directories are rejected and never created by this method.
     */
    public java.io.InputStream openVerified(SandboxExecutionRequest request) throws IOException {
        if (request == null) throw new IllegalArgumentException("sandbox request is required");
        Scope scope = currentScope();
        var identity = request.identity();
        if (!identity.tenantId().equals(scope.tenantId()) || !identity.ownerId().equals(scope.ownerId())
                || !identity.sessionId().equals(scope.sessionId()))
            throw new SecurityException("sandbox request identity does not match the authenticated owner and workspace session");
        requireBaseUnchanged();
        String ownerKey = ownerDirectoryKey(scope.tenantId(), scope.ownerId());
        FileSandboxArtifactStore store = ownerStore(ownerKey, false);
        requireBaseUnchanged();
        return store.openVerified(request.input());
    }

    /** Reads an exact owner-scoped output digest without exposing a host path. */
    public String putReceiptBlob(SandboxExecutionRequest request, byte[] content, long maximumBytes) throws IOException {
        if (request == null) throw new IllegalArgumentException("sandbox request is required");
        Scope scope = currentScope();
        if (!request.identity().tenantId().equals(scope.tenantId())
                || !request.identity().ownerId().equals(scope.ownerId())
                || !request.identity().sessionId().equals(scope.sessionId()))
            throw new SecurityException("sandbox output publication differs from the current owner/session");
        requireBaseUnchanged();
        return ownerStore(ownerDirectoryKey(scope.tenantId(), scope.ownerId()), false)
                .putReceiptBlob(content, maximumBytes);
    }

    public java.io.InputStream openReceiptBlob(SandboxExecutionRequest request, String digest, long maximumBytes) throws IOException {
        if (request == null) throw new IllegalArgumentException("sandbox request is required");
        Scope scope = currentScope();
        var identity = request.identity();
        if (!identity.tenantId().equals(scope.tenantId()) || !identity.ownerId().equals(scope.ownerId())
                || !identity.sessionId().equals(scope.sessionId()))
            throw new SecurityException("sandbox output request differs from the authenticated owner and session");
        requireBaseUnchanged();
        FileSandboxArtifactStore store = ownerStore(ownerDirectoryKey(scope.tenantId(), scope.ownerId()), false);
        requireBaseUnchanged();
        return store.openReceiptBlob(digest, maximumBytes);
    }

    private FileSandboxArtifactStore ownerStore(String ownerKey, boolean create) throws IOException {
        FileSandboxArtifactStore cached = ownerStores.get(ownerKey);
        requireBaseUnchanged();
        Path ownerRoot = baseRoot.resolve(OWNER_PREFIX + ownerKey).normalize();
        if (!ownerRoot.getParent().equals(baseRoot)) throw new IOException("derived owner root escaped its base");
        if (cached != null) {
            requirePrivateOwnerDirectory(ownerRoot);
            return cached;
        }
        if (create) createPrivateOwnerDirectory(ownerRoot);
        else {
            try { requirePrivateOwnerDirectory(ownerRoot); }
            catch (java.nio.file.NoSuchFileException missing) {
                throw new IOException("sandbox owner artifact directory does not exist", missing);
            }
        }
        requireBaseUnchanged();
        FileSandboxArtifactStore created = new FileSandboxArtifactStore(ownerRoot);
        FileSandboxArtifactStore raced = ownerStores.putIfAbsent(ownerKey, created);
        return raced == null ? created : raced;
    }

    private void createPrivateOwnerDirectory(Path ownerRoot) throws IOException {
        try {
            if (Files.getFileStore(baseRoot).supportsFileAttributeView("posix")) {
                Files.createDirectory(ownerRoot, PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY_PERMISSIONS));
            } else if (Files.getFileStore(baseRoot).supportsFileAttributeView("acl")) {
                Files.createDirectory(ownerRoot, ownerOnlyAclAttribute(baseRoot));
            } else {
                throw new IOException("filesystem cannot create a verifiably private owner directory");
            }
        } catch (java.nio.file.FileAlreadyExistsException concurrentCreation) {
            // A concurrent creator is accepted only after its directory identity,
            // canonical path, and private permissions/ACL are independently checked.
        }
        requirePrivateOwnerDirectory(ownerRoot);
    }

    private static FileAttribute<List<AclEntry>> ownerOnlyAclAttribute(Path parent) throws IOException {
        UserPrincipal owner = Files.getOwner(parent, LinkOption.NOFOLLOW_LINKS);
        AclEntry ownerGrant = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(OWNER_ACL_PERMISSIONS).build();
        return new FileAttribute<>() {
            @Override public String name() { return "acl:acl"; }
            @Override public List<AclEntry> value() { return List.of(ownerGrant); }
        };
    }

    private static void requirePrivateOwnerDirectory(Path directory) throws IOException {
        requireCanonicalDirectory(directory);
        if (Files.getFileStore(directory).supportsFileAttributeView("posix")) {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS);
            if (!permissions.equals(PRIVATE_DIRECTORY_PERMISSIONS))
                throw new IOException("owner artifact directory must use owner-only POSIX permissions");
            return;
        }
        if (Files.getFileStore(directory).supportsFileAttributeView("acl")) {
            AclFileAttributeView view = Files.getFileAttributeView(directory, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (view == null) throw new IOException("filesystem ACL view is unavailable");
            UserPrincipal owner = Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS);
            List<AclEntry> entries = view.getAcl();
            if (entries.size() != 1 || entries.getFirst().type() != AclEntryType.ALLOW
                    || !entries.getFirst().principal().equals(owner)
                    || !entries.getFirst().permissions().containsAll(OWNER_ACL_PERMISSIONS)
                    || !entries.getFirst().flags().isEmpty() || !Files.isReadable(directory)
                    || !Files.isWritable(directory) || !Files.isExecutable(directory))
                throw new IOException("owner artifact directory ACL is not private to its service owner");
            return;
        }
        throw new IOException("filesystem cannot verify private owner directory permissions");
    }

    private Scope currentScope() {
        OwnerContext owner = OwnerContext.capture();
        Long user = owner.userId();
        String tenant = owner.tenantId();
        String session = WorkspaceContext.getSessionOverride();
        String userId = user == null ? null : Long.toString(user);
        if (user == null || user <= 0 || !validIdentity(tenant) || !validIdentity(userId) || !validIdentity(session))
            throw new SecurityException("authenticated owner and workspace session are required for sandbox artifacts");
        return new Scope(tenant, userId, session);
    }

    private void requireBaseUnchanged() throws IOException {
        for (DirectoryPin pin : basePins) {
            BasicFileAttributes current = requireCanonicalDirectory(pin.path());
            if (!Objects.equals(pin.fileKey(), current.fileKey()) || !pin.createdAt().equals(current.creationTime()))
                throw new IOException("sandbox artifact base or an ancestor changed");
        }
        requirePrivatePosixDirectory(baseRoot);
    }

    private static List<DirectoryPin> pinDirectoryChain(Path directory) throws IOException {
        List<Path> paths = new ArrayList<>();
        for (Path current = directory; current != null; current = current.getParent()) paths.add(current);
        java.util.Collections.reverse(paths);
        List<DirectoryPin> pins = new ArrayList<>(paths.size());
        for (Path path : paths) {
            BasicFileAttributes attributes = requireCanonicalDirectory(path);
            pins.add(new DirectoryPin(path, attributes.fileKey(), attributes.creationTime()));
        }
        return List.copyOf(pins);
    }

    private static BasicFileAttributes requireCanonicalDirectory(Path directory) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink() || attributes.isOther()
                || !directory.toRealPath().equals(directory))
            throw new IOException("sandbox artifact root must be a canonical non-link directory");
        return attributes;
    }

    private static void requirePrivatePosixDirectory(Path directory) throws IOException {
        if (!Files.getFileStore(directory).supportsFileAttributeView("posix")) return;
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS);
        if (permissions.stream().anyMatch(permission -> switch (permission) {
            case GROUP_READ, GROUP_WRITE, GROUP_EXECUTE, OTHERS_READ, OTHERS_WRITE, OTHERS_EXECUTE -> true;
            default -> false;
        })) throw new IOException("sandbox artifact base must be private to the service identity");
    }

    private static boolean validIdentity(String value) {
        return value != null && ID.matcher(value).matches();
    }

    private static String ownerDirectoryKey(String tenantId, String ownerId) throws IOException {
        byte[] tenant = tenantId.getBytes(StandardCharsets.UTF_8);
        byte[] owner = ownerId.getBytes(StandardCharsets.US_ASCII);
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            try (DataOutputStream output = new DataOutputStream(new java.security.DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
                output.writeInt(OWNER_SCOPE_DOMAIN.length);
                output.write(OWNER_SCOPE_DOMAIN);
                output.writeInt(tenant.length);
                output.write(tenant);
                output.writeInt(owner.length);
                output.write(owner);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private record Scope(String tenantId, String ownerId, String sessionId) { }
    private record DirectoryPin(Path path, Object fileKey, FileTime createdAt) { }
}
