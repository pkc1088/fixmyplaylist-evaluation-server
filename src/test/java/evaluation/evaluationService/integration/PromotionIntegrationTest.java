package evaluation.evaluationService.integration;

import evaluation.evaluationService.evaluation.adapter.out.persistence.PromotionOutboxJpaEntity;
import evaluation.evaluationService.evaluation.adapter.out.persistence.PromotionOutboxSdjRepository;
import evaluation.evaluationService.evaluation.application.port.out.CommandEvaluationCasePort;
import evaluation.evaluationService.evaluation.application.port.out.QueryEvaluationCasePort;
import evaluation.evaluationService.evaluation.application.port.out.QueryReferenceCasePort;
import evaluation.evaluationService.evaluation.domain.model.EvaluationCase;
import evaluation.evaluationService.evaluation.domain.model.ReferenceCase;
import evaluation.evaluationService.evaluation.domain.model.enums.EvaluationLabel;
import evaluation.evaluationService.evaluation.domain.model.enums.EvaluationStatus;
import evaluation.evaluationService.integration.support.IntegrationTestSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Tag("integration")
@DisplayName("사람 검수 승격 및 Promotion Outbox 트랜잭션·재시도 통합 테스트")
class PromotionIntegrationTest extends IntegrationTestSupport {

    @Autowired
    private CommandEvaluationCasePort commandEvaluationCasePort;

    @Autowired
    private QueryEvaluationCasePort queryEvaluationCasePort;

    @Autowired
    private QueryReferenceCasePort queryReferenceCasePort;

    @Autowired
    private PromotionOutboxSdjRepository promotionOutboxRepository;

    @Test
    @SuppressWarnings("unchecked")
    void promoteTransitionsEvaluationCaseSavesReferenceCaseAndMarksOutboxIndexed() throws Exception {
        seedAiEvaluatedCase("promo-ok-1", "Target Song", "Source Song", EvaluationLabel.SUCCESS, 0.88);

        mockMvc.perform(post("/api/admin/rag/promote/promo-ok-1")
                        .header("X-Evaluation-Secret", evaluationSecret)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"humanLabel\":\"SUCCESS\",\"humanReason\":\"Verified official audio\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.indexed").value(1))
                .andExpect(jsonPath("$.failed").value(0));

        EvaluationCase reviewed = queryEvaluationCasePort.loadById("promo-ok-1");
        assertEquals(EvaluationStatus.HUMAN_REVIEWED, reviewed.getEvaluationStatus());
        assertEquals(EvaluationLabel.SUCCESS, reviewed.getHumanLabel());
        assertEquals("Verified official audio", reviewed.getHumanReason());
        assertNotNull(reviewed.getReviewedAt());

        List<ReferenceCase> refs = queryReferenceCasePort.loadByIds(List.of("promo-ok-1"));
        assertEquals(1, refs.size());
        assertEquals("promo-ok-1", refs.get(0).getReferenceCaseId());
        assertEquals("Target Song", refs.get(0).getTargetTitle());
        assertEquals("Source Song", refs.get(0).getSourceTitle());
        assertEquals(EvaluationLabel.SUCCESS, refs.get(0).getHumanLabel());
        assertEquals("Verified official audio", refs.get(0).getHumanReason());

        PromotionOutboxJpaEntity outbox = promotionOutboxRepository.findById("promo-ok-1").orElseThrow();
        assertEquals(PromotionOutboxJpaEntity.Status.INDEXED, outbox.getStatus());
        assertNull(outbox.getLastFailureType());

        ArgumentCaptor<List<String>> idCaptor = ArgumentCaptor.forClass(List.class);
        verify(embeddingStore, times(1)).addAll(idCaptor.capture(), anyList(), anyList());
        String expectedPointId = UUID.nameUUIDFromBytes("promo-ok-1".getBytes(StandardCharsets.UTF_8)).toString();
        assertEquals(List.of(expectedPointId), idCaptor.getValue());
    }

    @Test
    void preservesMysqlCommitWhenVectorIndexingFailsAndRecoversViaRetryEndpoint() throws Exception {
        seedAiEvaluatedCase("promo-fail-1", "Target Fail", "Source Fail", EvaluationLabel.FAIL, 0.51);
        doThrow(new IllegalStateException("Qdrant gRPC unavailable"))
                .when(embeddingStore).addAll(anyList(), anyList(), anyList());

        mockMvc.perform(post("/api/admin/rag/promote/promo-fail-1")
                        .header("X-Evaluation-Secret", evaluationSecret)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"humanLabel\":\"FAIL\",\"humanReason\":\"Wrong live cover\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.indexed").value(0))
                .andExpect(jsonPath("$.failed").value(1));

        EvaluationCase reviewed = queryEvaluationCasePort.loadById("promo-fail-1");
        assertEquals(EvaluationStatus.HUMAN_REVIEWED, reviewed.getEvaluationStatus());
        assertEquals(1, queryReferenceCasePort.loadByIds(List.of("promo-fail-1")).size());

        PromotionOutboxJpaEntity failedOutbox = promotionOutboxRepository.findById("promo-fail-1").orElseThrow();
        assertEquals(PromotionOutboxJpaEntity.Status.FAILED, failedOutbox.getStatus());
        assertEquals(1, failedOutbox.getAttempts());
        assertEquals("IllegalStateException", failedOutbox.getLastFailureType());

        // Different review values on already-reviewed case must be rejected with 409 Conflict
        mockMvc.perform(post("/api/admin/rag/promote/promo-fail-1")
                        .header("X-Evaluation-Secret", evaluationSecret)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"humanLabel\":\"SUCCESS\",\"humanReason\":\"Different reason\"}"))
                .andExpect(status().isConflict());

        // Recover vector store and trigger admin retry endpoint
        doNothing().when(embeddingStore).addAll(anyList(), anyList(), anyList());

        mockMvc.perform(post("/api/admin/rag/promotion/indexing/retry")
                        .header("X-Evaluation-Secret", evaluationSecret))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.indexed").value(1))
                .andExpect(jsonPath("$.failed").value(0));

        PromotionOutboxJpaEntity recoveredOutbox = promotionOutboxRepository.findById("promo-fail-1").orElseThrow();
        assertEquals(PromotionOutboxJpaEntity.Status.INDEXED, recoveredOutbox.getStatus());
        assertNull(recoveredOutbox.getLastFailureType());

        // Subsequent retry has nothing pending
        mockMvc.perform(post("/api/admin/rag/promotion/indexing/retry")
                        .header("X-Evaluation-Secret", evaluationSecret))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.indexed").value(0))
                .andExpect(jsonPath("$.failed").value(0));

        verify(embeddingStore, times(2)).addAll(anyList(), anyList(), anyList());
    }

    @Test
    void allowsIdempotentReSubmissionWithIdenticalValuesToFinishPendingIndexing() throws Exception {
        seedAiEvaluatedCase("promo-idemp-1", "Target Idemp", "Source Idemp", EvaluationLabel.SUCCESS, 0.77);
        doThrow(new RuntimeException("temporary indexing error"))
                .when(embeddingStore).addAll(anyList(), anyList(), anyList());

        String requestBody = "{\"humanLabel\":\"SUCCESS\",\"humanReason\":\"Exact match\"}";

        mockMvc.perform(post("/api/admin/rag/promote/promo-idemp-1")
                        .header("X-Evaluation-Secret", evaluationSecret)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.indexed").value(0))
                .andExpect(jsonPath("$.failed").value(1));

        doNothing().when(embeddingStore).addAll(anyList(), anyList(), anyList());

        // Re-submitting identical label and reason completes pending indexing
        mockMvc.perform(post("/api/admin/rag/promote/promo-idemp-1")
                        .header("X-Evaluation-Secret", evaluationSecret)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.indexed").value(1))
                .andExpect(jsonPath("$.failed").value(0));

        // Re-submitting once already INDEXED is a no-op without calling embeddingStore again
        mockMvc.perform(post("/api/admin/rag/promote/promo-idemp-1")
                        .header("X-Evaluation-Secret", evaluationSecret)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.indexed").value(0))
                .andExpect(jsonPath("$.failed").value(0));

        verify(embeddingStore, times(2)).addAll(anyList(), anyList(), anyList());
    }

    @Test
    void rejectsPromotionOfDeadCaseWithoutCreatingReferenceOrOutboxRows() throws Exception {
        EvaluationCase dead = EvaluationCase.createPending("promo-dead-1", "Target Dead", "Source Dead");
        dead.handleFailure();
        dead.handleFailure();
        dead.handleFailure();
        commandEvaluationCasePort.save(dead);

        mockMvc.perform(post("/api/admin/rag/promote/promo-dead-1")
                        .header("X-Evaluation-Secret", evaluationSecret)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"humanLabel\":\"FAIL\",\"humanReason\":\"Cannot promote dead case\"}"))
                .andExpect(status().isConflict());

        assertTrue(queryReferenceCasePort.loadByIds(List.of("promo-dead-1")).isEmpty());
        assertTrue(promotionOutboxRepository.findById("promo-dead-1").isEmpty());
        verify(embeddingStore, never()).addAll(anyList(), anyList(), anyList());
    }

    private void seedAiEvaluatedCase(
            String id,
            String targetTitle,
            String sourceTitle,
            EvaluationLabel aiLabel,
            double aiConfidence
    ) {
        EvaluationCase evaluationCase = EvaluationCase.createPending(id, targetTitle, sourceTitle);
        evaluationCase.applyAiEvaluation(aiLabel, aiConfidence, List.of());
        commandEvaluationCasePort.save(evaluationCase);
    }
}
