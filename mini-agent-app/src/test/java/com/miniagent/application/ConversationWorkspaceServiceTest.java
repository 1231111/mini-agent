package com.miniagent.application;

import com.miniagent.config.service.DatabaseConversationStore;
import com.miniagent.config.storage.MediaStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConversationWorkspaceServiceTest {
    @TempDir Path root;

    private ConversationWorkspaceService service(DatabaseConversationStore store, boolean local) {
        MediaStorage media = mock(MediaStorage.class);
        when(media.workspaceDir()).thenReturn(root);
        return new ConversationWorkspaceService(store, media, local);
    }

    @Test void defaultsAndBindingsAreRestrictedToCurrentOwner() throws Exception {
        DatabaseConversationStore store = mock(DatabaseConversationStore.class);
        var service = service(store, false);
        Path first = service.defaultRoot(11L);
        Path second = service.defaultRoot(12L);
        assertThat(first).isNotEqualTo(second);
        assertThat(service.effectiveRoot("new", 11L)).isEqualTo(first);
        Path ownProject = Files.createDirectories(first.resolve("project"));
        when(store.setWorkspaceRoot(11L, "session", ownProject.toString())).thenReturn(true);
        assertThat(service.bind("session", 11L, ownProject.toString())).isEqualTo(ownProject.toString());
        assertThatThrownBy(() -> service.bind("session", 11L, second.toString()))
                .isInstanceOf(SecurityException.class);
        verify(store, never()).setWorkspaceRoot(11L, "session", second.toString());
        assertThatThrownBy(() -> service.defaultRoot(null)).isInstanceOf(SecurityException.class);
    }

    @Test void legacyForeignBindingIsRejectedBeforeExecution() {
        DatabaseConversationStore store = mock(DatabaseConversationStore.class);
        var service = service(store, false);
        var conversation = new DatabaseConversationStore.Conversation();
        conversation.workspaceRoot = service.defaultRoot(12L).toString();
        when(store.getForUser(11L, "session")).thenReturn(conversation);
        assertThatThrownBy(() -> service.effectiveRoot("session", 11L))
                .isInstanceOf(SecurityException.class);
    }

    @Test void explicitDesktopModeAllowsSelectedLocalProject() throws Exception {
        DatabaseConversationStore store = mock(DatabaseConversationStore.class);
        var service = service(store, true);
        Path project = Files.createDirectories(root.resolve("local-project")).toRealPath();
        when(store.setWorkspaceRoot(11L, "session", project.toString())).thenReturn(true);
        assertThat(service.bind("session", 11L, project.toString())).isEqualTo(project.toString());
        assertThat(service.defaultRoot(11L)).isEqualTo(root.toAbsolutePath().normalize());
    }
    @Test void backgroundContinuationRejectsRebindingAndMissingOriginalProject() throws Exception {
        var store = mock(DatabaseConversationStore.class);
        var service = service(store, false);
        Path first = Files.createDirectories(service.defaultRoot(11L).resolve("first")).toRealPath();
        Path second = Files.createDirectories(service.defaultRoot(11L).resolve("second")).toRealPath();
        var conversation = new DatabaseConversationStore.Conversation();
        conversation.workspaceRoot = first.toString();
        when(store.getForUser(11L, "s")).thenReturn(conversation);
        assertThat(service.requirePinnedRoot("s", 11L, first.toString())).isEqualTo(first);
        conversation.workspaceRoot = second.toString();
        assertThatThrownBy(() -> service.requirePinnedRoot("s", 11L, first.toString()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("变更");
        Files.delete(first);
        assertThatThrownBy(() -> service.requirePinnedRoot("s", 11L, first.toString()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("失效");
    }
}
