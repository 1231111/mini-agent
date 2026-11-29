package com.miniagent.agent.sandbox;

import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceSandboxStagePermissionsTest {
    @TempDir Path data;
    private String previousData;

    @AfterEach void restoreDataRoot() {
        if (previousData == null) System.clearProperty("miniagent.data.dir");
        else System.setProperty("miniagent.data.dir", previousData);
        OwnerContext.clearCurrentUser();
    }

    @Test void hostStagingAncestorsArePrivateWhileContainerMountRootsRemainReadable() throws Exception {
        previousData = System.getProperty("miniagent.data.dir");
        data = data.toRealPath();
        System.setProperty("miniagent.data.dir", data.toString());
        Path workspace = Files.createDirectories(data.resolve("workspace/7")).toRealPath();
        Files.writeString(workspace.resolve("main.py"), "print('isolated')\n");
        boolean posix = Files.getFileStore(data).supportsFileAttributeView("posix");
        if (!posix) grantBroadInheritedRead(data);
        OwnerContext.setCurrentUser(7L);

        try (WorkspaceSandbox sandbox = WorkspaceSandbox.prepare(7L, "private-stage-session",
                workspace, new SandboxProperties())) {
            if (posix) {
                assertThat(Files.getPosixFilePermissions(data.resolve("sandbox-staging")))
                        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
                assertThat(Files.getPosixFilePermissions(sandbox.runRoot()))
                        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
                // Docker mounts this child directory read-only; its parent remains private.
                assertThat(Files.getPosixFilePermissions(sandbox.staging()))
                        .isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
            } else {
                assertWindowsPrivateAcl(data.resolve("sandbox-staging"));
                assertWindowsPrivateAcl(sandbox.runRoot());
                assertWindowsPrivateAcl(sandbox.staging());
            }
        }
    }

    @Test void rejectsHarmlessNamedHardLinkToSensitiveFileOutsideWorkspace() throws Exception {
        previousData = System.getProperty("miniagent.data.dir");
        data = data.toRealPath();
        System.setProperty("miniagent.data.dir", data.toString());
        Path workspace = Files.createDirectories(data.resolve("workspace/7")).toRealPath();
        Path sensitive = Files.createDirectories(data.resolve("private")).resolve(".env");
        Files.writeString(sensitive, "HOST_SECRET=must-not-enter-the-sandbox\n");
        Files.createLink(workspace.resolve("notes.txt"), sensitive);
        OwnerContext.setCurrentUser(7L);

        assertThatThrownBy(() -> WorkspaceSandbox.snapshotCurrent(7L, "hardlink-session", workspace, new SandboxProperties()))
                .isInstanceOf(SecurityException.class).hasMessageContaining("hard-linked");
    }

    private static void assertWindowsPrivateAcl(Path directory) throws Exception {
        AclFileAttributeView acl = Files.getFileAttributeView(directory, AclFileAttributeView.class);
        assertThat(acl).as("Windows sandbox staging must have an enforceable ACL").isNotNull();
        String owner = acl.getOwner().getName().toLowerCase(Locale.ROOT);
        assertThat(acl.getAcl()).allSatisfy(entry -> {
            assertThat(entry.type()).isEqualTo(AclEntryType.ALLOW);
            String principal = entry.principal().getName().toLowerCase(Locale.ROOT);
            assertThat(principal.equals(owner) || principal.contains("system") || principal.contains("administrators"))
                    .as("unexpected sandbox ACL principal: " + principal).isTrue();
        });
    }

    private static void grantBroadInheritedRead(Path parent) throws Exception {
        Path icacls = Path.of(System.getenv("SystemRoot"), "System32", "icacls.exe");
        Process process = new ProcessBuilder(icacls.toString(), parent.toString(), "/grant",
                "*S-1-5-32-545:(OI)(CI)RX")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("timed out while preparing inherited Windows ACL test case");
        }
        assertThat(process.exitValue()).as("prepare intentionally broad inherited ACL").isZero();
    }
}
