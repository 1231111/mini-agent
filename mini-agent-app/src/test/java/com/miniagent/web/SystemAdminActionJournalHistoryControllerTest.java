package com.miniagent.web;

import com.miniagent.agent.execution.ActionExecutionStatus;
import com.miniagent.agent.execution.ActionJournal;
import com.miniagent.agent.execution.ActionJournalEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SystemAdminActionJournalHistoryControllerTest {
    private static final String RECEIPT = "a".repeat(64);
    private ActionJournal actionJournal;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        actionJournal = mock(ActionJournal.class);
        SystemAdminController controller = new SystemAdminController();
        ReflectionTestUtils.setField(controller, "actionJournal", actionJournal);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void rejectsMalformedReceiptIdsBeforeQueryingJournal() throws Exception {
        for (String receiptId : List.of("short", "a".repeat(63), "g".repeat(64))) {
            mvc.perform(get("/api/admin/action-journal/receipts/{receiptId}/history", receiptId))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(actionJournal);
    }

    @Test
    void normalizesReceiptAndCapsPageSizeAndOffsetInTheBackingQuery() throws Exception {
        ActionJournalEvent event = new ActionJournalEvent(4, RECEIPT, 2,
                ActionExecutionStatus.FAILED, ActionExecutionStatus.RUNNING,
                ActionJournalEvent.Source.RETRY_CLAIM, "EFFECT_RETRY_NO_DISPATCH", "b".repeat(64), 1234);
        when(actionJournal.history(RECEIPT, ActionJournal.MAX_HISTORY_PAGE_SIZE,
                ActionJournal.MAX_HISTORY_OFFSET)).thenReturn(List.of(event));

        mvc.perform(get("/api/admin/action-journal/receipts/{receiptId}/history", RECEIPT.toUpperCase())
                        .param("limit", Integer.toString(Integer.MAX_VALUE))
                        .param("offset", Integer.toString(Integer.MAX_VALUE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data[0].eventId").value(4))
                .andExpect(jsonPath("$.data[0].receiptId").value(RECEIPT))
                .andExpect(jsonPath("$.data[0].fromStatus").value("FAILED"))
                .andExpect(jsonPath("$.data[0].toStatus").value("RUNNING"))
                .andExpect(jsonPath("$.data[0].source").value("RETRY_CLAIM"))
                .andExpect(jsonPath("$.data[0].resultDigest").value("b".repeat(64)))
                .andExpect(jsonPath("$.data[0].message").doesNotExist())
                .andExpect(jsonPath("$.data[0].arguments").doesNotExist());
        verify(actionJournal).history(RECEIPT, ActionJournal.MAX_HISTORY_PAGE_SIZE,
                ActionJournal.MAX_HISTORY_OFFSET);
        verify(actionJournal, never()).reconcile(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        verify(actionJournal, never()).append(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void clampsNegativeBoundsToSmallestValidPage() throws Exception {
        when(actionJournal.history(RECEIPT, 1, 0)).thenReturn(List.of());

        mvc.perform(get("/api/admin/action-journal/receipts/{receiptId}/history", RECEIPT)
                        .param("limit", "-7").param("offset", "-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        verify(actionJournal).history(RECEIPT, 1, 0);
        verify(actionJournal, never()).reconcile(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        verify(actionJournal, never()).append(org.mockito.ArgumentMatchers.any());
    }
}
