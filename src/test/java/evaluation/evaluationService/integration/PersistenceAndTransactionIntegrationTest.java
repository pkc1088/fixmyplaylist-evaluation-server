package evaluation.evaluationService.integration;

import evaluation.evaluationService.evaluation.adapter.out.persistence.PromotionOutboxJpaEntity;
import evaluation.evaluationService.evaluation.adapter.out.persistence.PromotionOutboxSdjRepository;
import evaluation.evaluationService.evaluation.application.port.out.CommandEvaluationCasePort;
import evaluation.evaluationService.evaluation.application.port.out.CommandReferenceCasePort;
import evaluation.evaluationService.evaluation.application.port.out.PromotionOutboxPort;
import evaluation.evaluationService.evaluation.application.port.out.QueryEvaluationCasePort;
import evaluation.evaluationService.evaluation.application.port.out.QueryReferenceCasePort;
import evaluation.evaluationService.evaluation.application.port.out.dto.RecoveryCompletedEvent;
import evaluation.evaluationService.evaluation.application.service.EvaluationCaseInboxService;
import evaluation.evaluationService.evaluation.domain.model.EvaluationCase;
import evaluation.evaluationService.evaluation.domain.model.ReferenceCase;
import evaluation.evaluationService.evaluation.domain.model.enums.EvaluationLabel;
import evaluation.evaluationService.evaluation.domain.model.enums.EvaluationStatus;
import evaluation.evaluationService.evaluation.domain.model.vo.ReferenceTrace;
import evaluation.evaluationService.integration.support.IntegrationTestSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
@DisplayName("MySQL JPA 영속성·JSON 컬럼·Persistable·트랜잭션 경계 통합 테스트")
class PersistenceAndTransactionIntegrationTest extends IntegrationTestSupport {

    @Autowired
    private EvaluationCaseInboxService inboxService;

    @Autowired
    private CommandEvaluationCasePort commandEvaluationCasePort;

    @Autowired
    private QueryEvaluationCasePort queryEvaluationCasePort;

    @Autowired
    private CommandReferenceCasePort commandReferenceCasePort;

    @Autowired
    private QueryReferenceCasePort queryReferenceCasePort;

    @Autowired
    private PromotionOutboxPort promotionOutboxPort;

    @Autowired
    private PromotionOutboxSdjRepository promotionOutboxRepository;

    @Test
    void inboxSaveIsIdempotentOnRealMysqlPrimaryKeyConflictWithoutOverwritingExistingRow() {
        RecoveryCompletedEvent original = new RecoveryCompletedEvent("event-dup-1", "Original Target", "Original Source");
        RecoveryCompletedEvent duplicate = new RecoveryCompletedEvent("event-dup-1", "Overwritten Target", "Overwritten Source");

        assertTrue(inboxService.saveToInboxIdempotent(original));
        assertFalse(inboxService.saveToInboxIdempotent(duplicate));

        EvaluationCase loaded = queryEvaluationCasePort.loadById("event-dup-1");
        assertEquals("Original Target", loaded.getTargetTitle());
        assertEquals("Original Source", loaded.getSourceTitle());
        assertEquals(EvaluationStatus.PENDING, loaded.getEvaluationStatus());
        assertEquals(0, loaded.getRetryCount());
    }

    @Test
    void updatesEvaluationCaseWithMysqlJsonRetrievedInfoAndFiltersPendingAndReviewQueries() {
        EvaluationCase pending = EvaluationCase.createPending("case-pending", "T-pending", "S-pending");
        EvaluationCase failed = EvaluationCase.createPending("case-failed", "T-failed", "S-failed");
        failed.handleFailure();

        EvaluationCase dead = EvaluationCase.createPending("case-dead", "T-dead", "S-dead");
        dead.handleFailure();
        dead.handleFailure();
        dead.handleFailure();

        EvaluationCase lowConf = EvaluationCase.createPending("case-low", "T-low", "S-low");
        EvaluationCase highConf = EvaluationCase.createPending("case-high", "T-high", "S-high");
        EvaluationCase reviewed = EvaluationCase.createPending("case-reviewed", "T-rev", "S-rev");

        commandEvaluationCasePort.save(pending);
        commandEvaluationCasePort.save(failed);
        commandEvaluationCasePort.save(dead);
        commandEvaluationCasePort.save(lowConf);
        commandEvaluationCasePort.save(highConf);
        commandEvaluationCasePort.save(reviewed);

        List<ReferenceTrace> traces = List.of(
                new ReferenceTrace("ref-1", 0.9123),
                new ReferenceTrace("ref-2", 0.7654)
        );
        lowConf.applyAiEvaluation(EvaluationLabel.FAIL, 0.42, traces);
        highConf.applyAiEvaluation(EvaluationLabel.SUCCESS, 0.98, List.of());
        reviewed.applyAiEvaluation(EvaluationLabel.SUCCESS, 0.85, List.of());
        reviewed.applyHumanReview(EvaluationLabel.SUCCESS, "Confirmed by reviewer");

        inboxService.updateEvaluationResult(lowConf);
        inboxService.updateEvaluationResult(highConf);
        inboxService.updateEvaluationResult(reviewed);

        EvaluationCase reloadedLow = queryEvaluationCasePort.loadById("case-low");
        assertEquals(EvaluationStatus.AI_EVALUATED, reloadedLow.getEvaluationStatus());
        assertEquals(EvaluationLabel.FAIL, reloadedLow.getAiLabel());
        assertEquals(0.42, reloadedLow.getAiConfidence());
        assertNotNull(reloadedLow.getEvaluatedAt());
        assertEquals(traces, reloadedLow.getRetrievedInfo());

        List<String> pendingEvalIds = queryEvaluationCasePort.loadPendingEvaluation().stream()
                .map(EvaluationCase::getEvaluationCaseId)
                .toList();
        assertEquals(2, pendingEvalIds.size());
        assertTrue(pendingEvalIds.containsAll(List.of("case-pending", "case-failed")));

        List<String> pendingReviewIds = queryEvaluationCasePort.loadPendingReview().stream()
                .map(EvaluationCase::getEvaluationCaseId)
                .toList();
        assertEquals(List.of("case-low", "case-high"), pendingReviewIds);
    }

    @Test
    void referenceCaseSaveAllUpsertsExistingAndInsertsNewWithoutPrimaryKeyConflict() {
        ReferenceCase ref1 = ReferenceCase.create("ref-1", "Target 1", "Source 1", EvaluationLabel.SUCCESS, "Initial reason 1");
        ReferenceCase ref2 = ReferenceCase.create("ref-2", "Target 2", "Source 2", EvaluationLabel.FAIL, "Initial reason 2");
        commandReferenceCasePort.saveAll(List.of(ref1, ref2));

        ReferenceCase ref1Updated = ReferenceCase.create("ref-1", "Target 1 Updated", "Source 1", EvaluationLabel.FAIL, "Updated reason 1");
        ReferenceCase ref3New = ReferenceCase.create("ref-3", "Target 3", "Source 3", EvaluationLabel.SUCCESS, "Initial reason 3");
        commandReferenceCasePort.saveAll(List.of(ref1Updated, ref3New));

        List<ReferenceCase> all = queryReferenceCasePort.loadAll();
        assertEquals(3, all.size());

        ReferenceCase reloadedRef1 = queryReferenceCasePort.loadByIds(List.of("ref-1")).get(0);
        assertEquals("Target 1 Updated", reloadedRef1.getTargetTitle());
        assertEquals(EvaluationLabel.FAIL, reloadedRef1.getHumanLabel());
        assertEquals("Updated reason 1", reloadedRef1.getHumanReason());
    }

    @Test
    void promotionOutboxPersistsStateTransitionsAndOrdersPendingEntriesByCreatedAt() throws InterruptedException {
        promotionOutboxPort.enqueue("outbox-1");
        Thread.sleep(15);
        promotionOutboxPort.enqueue("outbox-2");
        Thread.sleep(15);
        promotionOutboxPort.enqueue("outbox-3");

        assertTrue(promotionOutboxPort.needsIndexing("outbox-1"));
        assertEquals(List.of("outbox-1", "outbox-2", "outbox-3"), promotionOutboxPort.loadPendingReferenceCaseIds());

        promotionOutboxPort.markFailed("outbox-1", "QdrantTimeoutException");
        PromotionOutboxJpaEntity failedEntity = promotionOutboxRepository.findById("outbox-1").orElseThrow();
        assertEquals(PromotionOutboxJpaEntity.Status.FAILED, failedEntity.getStatus());
        assertEquals(1, failedEntity.getAttempts());
        assertEquals("QdrantTimeoutException", failedEntity.getLastFailureType());
        assertTrue(promotionOutboxPort.needsIndexing("outbox-1"));

        promotionOutboxPort.markIndexed("outbox-2");
        promotionOutboxPort.markFailed("outbox-2", "IgnoredAfterIndexed");

        PromotionOutboxJpaEntity indexedEntity = promotionOutboxRepository.findById("outbox-2").orElseThrow();
        assertEquals(PromotionOutboxJpaEntity.Status.INDEXED, indexedEntity.getStatus());
        assertNull(indexedEntity.getLastFailureType());
        assertFalse(promotionOutboxPort.needsIndexing("outbox-2"));

        assertEquals(List.of("outbox-1", "outbox-3"), promotionOutboxPort.loadPendingReferenceCaseIds());
    }
}
