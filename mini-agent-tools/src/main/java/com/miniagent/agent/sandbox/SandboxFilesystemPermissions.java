package com.miniagent.agent.sandbox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.LinkOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Restricts host-side sandbox metadata and staging ancestors to the service account. */
final class SandboxFilesystemPermissions {
    private static final Set<PosixFilePermission> OWNER_DIRECTORY_PERMISSIONS =
            PosixFilePermissions.fromString("rwx------");
    private static final Set<AclEntryPermission> PRIVATE_DIRECTORY_PERMISSIONS =
            EnumSet.allOf(AclEntryPermission.class);
    private static final Set<AclEntryPermission> OWNER_REQUIRED_DIRECTORY_PERMISSIONS = EnumSet.of(
            AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA,
            AclEntryPermission.EXECUTE, AclEntryPermission.DELETE_CHILD, AclEntryPermission.READ_ATTRIBUTES,
            AclEntryPermission.WRITE_ATTRIBUTES, AclEntryPermission.DELETE, AclEntryPermission.READ_ACL,
            AclEntryPermission.WRITE_ACL, AclEntryPermission.SYNCHRONIZE);

    private SandboxFilesystemPermissions() { }

    /** Creates a private directory at creation time on POSIX, then verifies/locks it on every platform. */
    static Path createOwnerOnlyDirectory(Path directory) throws IOException {
        try {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(OWNER_DIRECTORY_PERMISSIONS));
        } catch (UnsupportedOperationException nonPosixFilesystem) {
            Files.createDirectory(directory);
        }
        ownerOnlyDirectory(directory);
        return directory;
    }

    static Path ensureOwnerOnlyDirectory(Path directory) throws IOException {
        try {
            return createOwnerOnlyDirectory(directory);
        } catch (FileAlreadyExistsException alreadyExists) {
            if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw alreadyExists;
            ownerOnlyDirectory(directory);
            return directory;
        }
    }

    static void ownerOnlyDirectory(Path directory) throws IOException {
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("sandbox private directory must be a real directory");
        String operatingSystem = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (operatingSystem.contains("mac") || operatingSystem.contains("darwin")) clearMacAcl(directory);
        try {
            Files.setPosixFilePermissions(directory, OWNER_DIRECTORY_PERMISSIONS);
            if (!Files.getPosixFilePermissions(directory).equals(OWNER_DIRECTORY_PERMISSIONS))
                throw new IOException("sandbox staging directory permissions are not owner-only");
            return;
        } catch (UnsupportedOperationException nonPosixFilesystem) {
            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"))
                throw new IOException("sandbox staging requires a filesystem with enforceable owner permissions", nonPosixFilesystem);
        }

        // setAcl alone does not reliably clear inherited Windows ACEs. Protect the DACL first,
        // then replace it and verify the resulting allow-list. ProcessBuilder passes the path as
        // one argument, so paths containing spaces or shell metacharacters are not interpreted.
        disableWindowsAclInheritance(directory);
        AclFileAttributeView acl = Files.getFileAttributeView(directory, AclFileAttributeView.class);
        if (acl == null) throw new IOException("sandbox staging requires a Windows ACL-capable filesystem");
        UserPrincipal owner = acl.getOwner();
        UserPrincipalLookupService lookup = directory.getFileSystem().getUserPrincipalLookupService();
        List<UserPrincipal> trusted = new ArrayList<>();
        trusted.add(owner);
        addTrustedPrincipal(trusted, lookup, "NT AUTHORITY\\SYSTEM", owner);
        addTrustedPrincipal(trusted, lookup, "BUILTIN\\Administrators", owner);

        List<AclEntry> privateAcl = trusted.stream().map(principal -> AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(principal)
                .setPermissions(PRIVATE_DIRECTORY_PERMISSIONS)
                .setFlags(EnumSet.of(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT))
                .build()).toList();
        acl.setAcl(privateAcl);

        List<AclEntry> applied = acl.getAcl();
        for (AclEntry entry : applied) {
            if (entry.type() != AclEntryType.ALLOW || !trusted.contains(entry.principal()))
                throw new IOException("sandbox staging ACL contains an untrusted or unexpected entry");
        }
        boolean ownerCanUseDirectory = applied.stream().anyMatch(entry -> entry.type() == AclEntryType.ALLOW
                && entry.principal().equals(owner)
                && entry.permissions().containsAll(OWNER_REQUIRED_DIRECTORY_PERMISSIONS));
        if (!ownerCanUseDirectory) throw new IOException("sandbox staging ACL does not preserve service-account access");
    }

    private static void addTrustedPrincipal(List<UserPrincipal> trusted, UserPrincipalLookupService lookup,
                                            String accountName, UserPrincipal owner) {
        try {
            UserPrincipal principal = lookup.lookupPrincipalByName(accountName);
            if (!principal.equals(owner) && !trusted.contains(principal)) trusted.add(principal);
        } catch (IOException | UnsupportedOperationException unavailableTrustedPrincipal) {
            // The directory owner alone is sufficient. Unknown principals are never added.
        }
    }

    private static void disableWindowsAclInheritance(Path directory) throws IOException {
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot == null || systemRoot.isBlank()) throw new IOException("Windows SystemRoot is unavailable for sandbox ACL enforcement");
        Path icacls = Path.of(systemRoot, "System32", "icacls.exe");
        if (!Files.isRegularFile(icacls)) throw new IOException("Windows icacls.exe is unavailable for sandbox ACL enforcement");
        Process process;
        try {
            process = new ProcessBuilder(icacls.toString(), directory.toAbsolutePath().normalize().toString(), "/inheritance:r")
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException failedToStart) {
            throw new IOException("could not disable inherited Windows ACLs for sandbox staging", failedToStart);
        }
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("timed out while disabling inherited Windows ACLs for sandbox staging");
            }
            if (process.exitValue() != 0)
                throw new IOException("could not disable inherited Windows ACLs for sandbox staging");
        } catch (InterruptedException interrupted) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while disabling inherited Windows ACLs for sandbox staging", interrupted);
        }
    }

    private static void clearMacAcl(Path directory) throws IOException {
        Path chmod = Path.of("/bin/chmod");
        if (!Files.isExecutable(chmod)) throw new IOException("macOS chmod is unavailable for sandbox ACL enforcement");
        Process process;
        try {
            process = new ProcessBuilder(chmod.toString(), "-N", directory.toAbsolutePath().normalize().toString())
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException failedToStart) {
            throw new IOException("could not clear inherited macOS ACLs for sandbox staging", failedToStart);
        }
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("timed out while clearing inherited macOS ACLs for sandbox staging");
            }
            if (process.exitValue() != 0)
                throw new IOException("could not clear inherited macOS ACLs for sandbox staging");
        } catch (InterruptedException interrupted) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while clearing inherited macOS ACLs for sandbox staging", interrupted);
        }
    }
}
