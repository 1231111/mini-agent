package com.miniagent.agent.tool;

import com.miniagent.common.context.OwnerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.assertThat;

class PathGuardOwnerIsolationTest {
    @TempDir Path data;
    String previousData;

    @BeforeEach void setup() {
        previousData = System.getProperty("miniagent.data.dir");
        System.setProperty("miniagent.data.dir", data.toString());
        PathGuard.setLocalFilesystemAccess(false);
        PathGuard.clearExtraRoots();
        WorkspaceContext.clearAll();
        OwnerContext.setCurrentUser(11L);
    }

    @AfterEach void cleanup() {
        if (previousData == null) System.clearProperty("miniagent.data.dir");
        else System.setProperty("miniagent.data.dir", previousData);
        OwnerContext.clearCurrentUser();
        WorkspaceContext.clearAll();
        PathGuard.clearExtraRoots();
        PathGuard.setLocalFilesystemAccess(false);
    }

    @Test void sharedServerRejectsOtherOwnersDataAndHostSource() {
        assertThat(PathGuard.isAllowed(data.resolve("workspace/11/index.html"))).isTrue();
        assertThat(PathGuard.isAllowed(data.resolve("media/uploads/11/document.txt"))).isTrue();
        assertThat(PathGuard.isAllowed(data.resolve("media/generated/11/output.png"))).isTrue();
        assertThat(PathGuard.isAllowed(data.resolve("workspace/12/index.html"))).isFalse();
        assertThat(PathGuard.isAllowed(data.resolve("media/uploads/12/document.txt"))).isFalse();
        assertThat(PathGuard.isAllowed(data.resolve("memory/facts.json"))).isFalse();
        PathGuard.allowRoots(data.toString());
        assertThat(PathGuard.isAllowed(data.resolve("media/generated/12/output.png"))).isFalse();
        assertThat(PathGuard.isAllowed(Path.of(System.getProperty("user.dir")).resolve("pom.xml"))).isFalse();
    }

    @Test void missingIdentityCannotFallBackToSharedWorkspace() {
        OwnerContext.clearCurrentUser();
        assertThat(PathGuard.allowedRoots()).isEmpty();
        assertThat(PathGuard.isAllowed(data.resolve("workspace/output.txt"))).isFalse();
    }

    @Test void childWorkspaceDoesNotGrantParentsFiles() {
        WorkspaceContext.setRootOverride(data.resolve("workspace/11/_sub/child"));
        assertThat(PathGuard.isAllowed(data.resolve("workspace/11/_sub/child/out.txt"))).isTrue();
        assertThat(PathGuard.isAllowed(data.resolve("workspace/11/private.txt"))).isFalse();
    }

    @Test void ownedRootLinkCannotRedefineOwnerBoundary() throws Exception {
        Path uploads = Files.createDirectories(data.resolve("media/uploads"));
        Path neighbour = Files.createDirectories(uploads.resolve("12"));
        try { Files.createSymbolicLink(uploads.resolve("11"), neighbour); }
        catch (Exception unavailable) { org.junit.jupiter.api.Assumptions.abort("Symlink unavailable"); }
        assertThat(PathGuard.isAllowed(uploads.resolve("11/document.txt"))).isFalse();
    }
}
