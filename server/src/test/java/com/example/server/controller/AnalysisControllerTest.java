package com.example.server.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AnalysisMode;
import com.example.server.entity.MediaFile;
import com.example.server.service.*;
import com.example.server.service.mode.ModeRouter;
import java.util.List;
import org.junit.jupiter.api.Test;

class AnalysisControllerTest {
  @Test
  void revisionUsesBodyModeWhenQueryIsMissingAndAllowsExplicitQueryOverride() {
    AiService ai = mock(AiService.class);
    AnalysisDispatchService dispatch = mock(AnalysisDispatchService.class);
    MediaService media = mock(MediaService.class);
    MediaFile owned = new MediaFile();
    when(media.requireOwnedMetadata(7L, 3L)).thenReturn(owned);
    when(ai.revisionGoal(any())).thenReturn("goal");
    when(dispatch.submitTracked(any(), anyString(), any(), any()))
        .thenReturn(
            new AnalysisDispatchService.Submission(
                AnalysisDispatchService.SubmissionResult.ACCEPTED, "run-1"));
    AnalysisController controller =
        new AnalysisController(
            ai,
            dispatch,
            mock(AgentCheckpointService.class),
            mock(AgentEvaluationService.class),
            mock(AgentTelemetry.class),
            media,
            mock(TaskEventService.class),
            mock(AnalysisStatusService.class),
            mock(ModeRouter.class),
            Runnable::run);
    AgentFeedback feedback =
        new AgentFeedback(
            7L, "goal", "LEARNING", null, null, null, null, List.of("new task"), null, null, null);

    var response = controller.reviseAgentResult(feedback, null, 3L);
    assertEquals(202, response.getStatusCode().value());
    assertEquals("run-1", response.getHeaders().getFirst("X-Analysis-Run"));
    verify(dispatch).submitTracked(owned, "goal", feedback, AnalysisMode.LEARNING);
    assertEquals(202, controller.reviseAgentResult(feedback, "REVIEW", 3L).getStatusCode().value());
    verify(dispatch).submitTracked(owned, "goal", feedback, AnalysisMode.REVIEW);
  }
}
