package evaluation.evaluationService.integration;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import evaluation.evaluationService.evaluation.application.port.out.CommandEvaluationCasePort;
import evaluation.evaluationService.evaluation.application.port.out.CommandReferenceCasePort;
import evaluation.evaluationService.evaluation.application.port.out.QueryEvaluationCasePort;
import evaluation.evaluationService.evaluation.domain.model.EvaluationCase;
import evaluation.evaluationService.evaluation.domain.model.ReferenceCase;
import evaluation.evaluationService.evaluation.domain.model.enums.EvaluationLabel;
import evaluation.evaluationService.evaluation.domain.model.enums.EvaluationStatus;
import evaluation.evaluationService.integration.support.IntegrationTestSupport;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Tag("integration")
@DisplayName("Kafka -> MySQL Inbox -> RAG 평가 -> DLQ 전체 평가 파이프라인 통합 테스트")
class EvaluationPipelineIntegrationTest extends IntegrationTestSupport {

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    @Value("${app.kafka.topic.recovery-evaluation}")
    private String recoveryTopic;

    @Value("${app.kafka.topic.evaluation-dlq}")
    private String dlqTopic;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private CommandReferenceCasePort commandReferenceCasePort;

    @Autowired
    private CommandEvaluationCasePort commandEvaluationCasePort;

    @Autowired
    private QueryEvaluationCasePort queryEvaluationCasePort;

    @Test
    void consumesKafkaEventsDeduplicatesEvaluatesWithRagAndExposesPendingReviews() throws Exception {
        ReferenceCase referenceCase = ReferenceCase.create(
                "ref-e2e-1",
                "IU - Good Day (Deleted)",
                "IU - Good Day (Official Audio)",
                EvaluationLabel.SUCCESS,
                "Same artist and official audio"
        );
        commandReferenceCasePort.saveAll(List.of(referenceCase));

        TextSegment matchedSegment = TextSegment.from(
                "Target: IU - Good Day (Deleted)\nSource: IU - Good Day (Official Audio)\n",
                Metadata.from("referenceCaseId", "ref-e2e-1")
        );
        when(embeddingStore.search(any(EmbeddingSearchRequest.class)))
                .thenReturn(new EmbeddingSearchResult<>(List.of(
                        new EmbeddingMatch<>(0.91, "point-ref-e2e-1", null, matchedSegment)
                )));

        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(ChatResponse.builder()
                        .aiMessage(AiMessage.from("{\"label\":\"SUCCESS\",\"confidence\":0.92}"))
                        .build());

        String eventId = "evt-e2e-" + UUID.randomUUID();
        String validPayload = """
                {"eventId":"%s","targetTitle":"IU - Good Day (Deleted)","sourceTitle":"IU - Good Day (Official Audio)","extraField":"ignored"}
                """.formatted(eventId).trim();
        String duplicatePayload = """
                {"eventId":"%s","targetTitle":"Different Target","sourceTitle":"Different Source"}
                """.formatted(eventId).trim();

        publishRecoveryEvent(validPayload);
        publishRecoveryEvent(duplicatePayload);

        mockMvc.perform(post("/api/admin/rag/evaluate/pending")
                        .header("X-Evaluation-Secret", evaluationSecret))
                .andExpect(status().isOk());

        EvaluationCase evaluated = queryEvaluationCasePort.loadById(eventId);
        assertEquals(EvaluationStatus.AI_EVALUATED, evaluated.getEvaluationStatus());
        assertEquals(EvaluationLabel.SUCCESS, evaluated.getAiLabel());
        assertEquals(0.92, evaluated.getAiConfidence());
        assertEquals("IU - Good Day (Deleted)", evaluated.getTargetTitle());
        assertNotNull(evaluated.getEvaluatedAt());
        assertEquals(1, evaluated.getRetrievedInfo().size());
        assertEquals("ref-e2e-1", evaluated.getRetrievedInfo().get(0).referenceCaseId());
        assertEquals(0.91, evaluated.getRetrievedInfo().get(0).similarityScore());

        mockMvc.perform(get("/api/admin/rag/review/pending")
                        .header("X-Evaluation-Secret", evaluationSecret))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].evaluationCaseId").value(eventId))
                .andExpect(jsonPath("$[0].aiLabel").value("SUCCESS"))
                .andExpect(jsonPath("$[0].aiConfidence").value(0.92));

        // Second invocation must neither re-consume committed offsets nor re-evaluate AI_EVALUATED cases
        mockMvc.perform(post("/api/admin/rag/evaluate/pending")
                        .header("X-Evaluation-Secret", evaluationSecret))
                .andExpect(status().isOk());

        verify(chatModel, times(1)).chat(any(ChatRequest.class));
    }

    @Test
    void routesMalformedAndInvalidKafkaEventsVerbatimToDlqWhileProcessingValidEvents() throws Exception {
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(ChatResponse.builder()
                        .aiMessage(AiMessage.from("{\"label\":\"FAIL\",\"confidence\":0.61}"))
                        .build());

        String marker = UUID.randomUUID().toString();
        String malformedRaw = "{malformed-json-" + marker;
        String blankTitleRaw = "{\"eventId\":\"evt-blank-" + marker + "\",\"targetTitle\":\"   \",\"sourceTitle\":\"Source\"}";
        String validEventId = "evt-valid-" + marker;
        String validRaw = "{\"eventId\":\"" + validEventId + "\",\"targetTitle\":\"Target OK\",\"sourceTitle\":\"Source OK\"}";

        publishRecoveryEvent(malformedRaw);
        publishRecoveryEvent(blankTitleRaw);
        publishRecoveryEvent(validRaw);

        mockMvc.perform(post("/api/admin/rag/evaluate/pending")
                        .header("X-Evaluation-Secret", evaluationSecret))
                .andExpect(status().isOk());

        EvaluationCase evaluated = queryEvaluationCasePort.loadById(validEventId);
        assertEquals(EvaluationStatus.AI_EVALUATED, evaluated.getEvaluationStatus());
        assertEquals(EvaluationLabel.FAIL, evaluated.getAiLabel());

        List<String> dlqMessages = consumeDlqMessagesContaining(marker, 2);
        assertTrue(dlqMessages.contains(malformedRaw), "Expected malformed raw payload in DLQ: " + dlqMessages);
        assertTrue(dlqMessages.contains(blankTitleRaw), "Expected invalid event payload in DLQ: " + dlqMessages);
    }

    @Test
    void isolatesSingleCaseEvaluationFailureAndTransitionsThirdFailureToDead() throws Exception {
        EvaluationCase healthyCase = EvaluationCase.createPending("iso-ok", "Healthy Target", "Healthy Source");
        EvaluationCase firstFailCase = EvaluationCase.createPending("iso-fail-1", "Failing Target One", "Failing Source One");

        EvaluationCase thirdFailCase = EvaluationCase.createPending("iso-dead-3", "Failing Target Dead", "Failing Source Dead");
        thirdFailCase.handleFailure();
        thirdFailCase.handleFailure(); // retryCount == 2, next failure transitions to DEAD

        commandEvaluationCasePort.save(healthyCase);
        commandEvaluationCasePort.save(firstFailCase);
        commandEvaluationCasePort.save(thirdFailCase);

        when(chatModel.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
            ChatRequest request = invocation.getArgument(0, ChatRequest.class);
            String prompt = extractUserText(request);
            if (prompt.contains("Failing Target")) {
                throw new IllegalStateException("Simulated Gemini failure");
            }
            return ChatResponse.builder()
                    .aiMessage(AiMessage.from("{\"label\":\"SUCCESS\",\"confidence\":0.95}"))
                    .build();
        });

        mockMvc.perform(post("/api/admin/rag/evaluate/pending")
                        .header("X-Evaluation-Secret", evaluationSecret))
                .andExpect(status().isOk());

        EvaluationCase reloadedHealthy = queryEvaluationCasePort.loadById("iso-ok");
        assertEquals(EvaluationStatus.AI_EVALUATED, reloadedHealthy.getEvaluationStatus());
        assertEquals(EvaluationLabel.SUCCESS, reloadedHealthy.getAiLabel());

        EvaluationCase reloadedFailed = queryEvaluationCasePort.loadById("iso-fail-1");
        assertEquals(EvaluationStatus.FAILED, reloadedFailed.getEvaluationStatus());
        assertEquals(1, reloadedFailed.getRetryCount());

        EvaluationCase reloadedDead = queryEvaluationCasePort.loadById("iso-dead-3");
        assertEquals(EvaluationStatus.DEAD, reloadedDead.getEvaluationStatus());
        assertEquals(2, reloadedDead.getRetryCount());

        // Subsequent evaluation run excludes DEAD permanently and only retries FAILED
        reset(chatModel);
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(ChatResponse.builder()
                        .aiMessage(AiMessage.from("{\"label\":\"FAIL\",\"confidence\":0.70}"))
                        .build());

        mockMvc.perform(post("/api/admin/rag/evaluate/pending")
                        .header("X-Evaluation-Secret", evaluationSecret))
                .andExpect(status().isOk());

        assertEquals(EvaluationStatus.AI_EVALUATED, queryEvaluationCasePort.loadById("iso-fail-1").getEvaluationStatus());
        assertEquals(EvaluationStatus.DEAD, queryEvaluationCasePort.loadById("iso-dead-3").getEvaluationStatus());
        verify(chatModel, times(1)).chat(any(ChatRequest.class));
    }

    private void publishRecoveryEvent(String payload) throws Exception {
        kafkaTemplate.send(recoveryTopic, payload).get(10, TimeUnit.SECONDS);
    }

    private List<String> consumeDlqMessagesContaining(String marker, int expectedCount) {
        Map<String, Object> props = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                ConsumerConfig.GROUP_ID_CONFIG, "dlq-verifier-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class
        );

        List<String> matched = new ArrayList<>();

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(dlqTopic));
            long deadline = System.currentTimeMillis() + 10_000L;

            while (System.currentTimeMillis() < deadline && matched.size() < expectedCount) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(300));
                for (ConsumerRecord<String, String> record : records) {
                    if (record.value() != null && record.value().contains(marker)) {
                        matched.add(record.value());
                    }
                }
            }
        }
        return matched;
    }

    private String extractUserText(ChatRequest request) {
        return request.messages().stream()
                .filter(UserMessage.class::isInstance)
                .map(ChatMessage.class::cast)
                .map(msg -> ((UserMessage) msg).contents().stream()
                        .filter(TextContent.class::isInstance)
                        .map(content -> ((TextContent) content).text())
                        .collect(Collectors.joining("\n")))
                .collect(Collectors.joining("\n"));
    }
}
