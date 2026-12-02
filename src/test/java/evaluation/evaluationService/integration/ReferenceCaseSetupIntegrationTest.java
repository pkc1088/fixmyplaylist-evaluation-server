package evaluation.evaluationService.integration;

import evaluation.evaluationService.evaluation.application.port.out.QueryReferenceCasePort;
import evaluation.evaluationService.evaluation.domain.model.ReferenceCase;
import evaluation.evaluationService.evaluation.domain.model.enums.EvaluationLabel;
import evaluation.evaluationService.integration.support.IntegrationTestSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Tag("integration")
@DisplayName("참고 사례 CSV 초기 적재 및 MySQL 기반 전체 재색인 통합 테스트")
class ReferenceCaseSetupIntegrationTest extends IntegrationTestSupport {

    private static final String INLINE_REFERENCE_CSV = """
            id,source_video_title,target_video_title,human_label,human_reason
            ref-csv-1,IU - Good Day (Official Audio),IU - Good Day (Deleted MV),SUCCESS,Same artist and track with official audio replacement
            ref-csv-2,Random Piano Cover,BTS - Dynamite Official MV,FAIL,Cover version does not match original official track
            ref-csv-3,NewJeans - Hype Boy Audio,NewJeans - Hype Boy (Unavailable),SUCCESS,Exact song match from official channel
            """;

    @TempDir
    Path tempClasspathDir;

    @Value("${app.csv.path}")
    protected String csvPath;

    @Autowired
    private QueryReferenceCasePort queryReferenceCasePort;

    @Test
    @SuppressWarnings("unchecked")
    void initialSetupLoadsInlineCsvIntoMysqlAndIndexesWithDeterministicIdsIdempotently() throws Exception {
        runWithInlineClasspathCsv(INLINE_REFERENCE_CSV, () -> {
            mockMvc.perform(post("/api/admin/rag/setup/initial")
                            .header("X-Evaluation-Secret", evaluationSecret))
                    .andExpect(status().isOk())
                    .andExpect(content().string("CSV 데이터 기반 초기 세팅 완료"));

            mockMvc.perform(post("/api/admin/rag/setup/initial")
                            .header("X-Evaluation-Secret", evaluationSecret))
                    .andExpect(status().isOk())
                    .andExpect(content().string("CSV 데이터 기반 초기 세팅 완료"));
        });

        List<ReferenceCase> savedCases = queryReferenceCasePort.loadAll();
        assertEquals(3, savedCases.size());

        Map<String, ReferenceCase> byId = savedCases.stream()
                .collect(Collectors.toMap(ReferenceCase::getReferenceCaseId, Function.identity()));

        ReferenceCase first = byId.get("ref-csv-1");
        assertNotNull(first);
        assertEquals("IU - Good Day (Deleted MV)", first.getTargetTitle());
        assertEquals("IU - Good Day (Official Audio)", first.getSourceTitle());
        assertEquals(EvaluationLabel.SUCCESS, first.getHumanLabel());

        ReferenceCase second = byId.get("ref-csv-2");
        assertNotNull(second);
        assertEquals("BTS - Dynamite Official MV", second.getTargetTitle());
        assertEquals("Random Piano Cover", second.getSourceTitle());
        assertEquals(EvaluationLabel.FAIL, second.getHumanLabel());

        ArgumentCaptor<List<String>> idCaptor = ArgumentCaptor.forClass(List.class);
        verify(embeddingStore, times(2)).addAll(idCaptor.capture(), anyList(), anyList());

        Set<String> expectedPointIds = Set.of(
                deterministicPointId("ref-csv-1"),
                deterministicPointId("ref-csv-2"),
                deterministicPointId("ref-csv-3")
        );
        assertEquals(expectedPointIds, Set.copyOf(idCaptor.getAllValues().get(0)));
        assertEquals(expectedPointIds, Set.copyOf(idCaptor.getAllValues().get(1)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void reindexLoadsAllMysqlReferenceCasesAndIndexesIntoEmbeddingStore() throws Exception {
        runWithInlineClasspathCsv(INLINE_REFERENCE_CSV, () ->
                mockMvc.perform(post("/api/admin/rag/setup/initial")
                                .header("X-Evaluation-Secret", evaluationSecret))
                        .andExpect(status().isOk())
        );

        clearInvocations(embeddingStore);

        mockMvc.perform(post("/api/admin/rag/setup/reindex")
                        .header("X-Evaluation-Secret", evaluationSecret))
                .andExpect(status().isOk())
                .andExpect(content().string("Qdrant 전체 재색인 완료"));

        ArgumentCaptor<List<String>> idCaptor = ArgumentCaptor.forClass(List.class);
        verify(embeddingStore, times(1)).addAll(idCaptor.capture(), anyList(), anyList());
        assertEquals(
                Set.of(
                        deterministicPointId("ref-csv-1"),
                        deterministicPointId("ref-csv-2"),
                        deterministicPointId("ref-csv-3")
                ),
                Set.copyOf(idCaptor.getValue())
        );
    }

    private void runWithInlineClasspathCsv(String csvContent, ThrowingRunnable action) throws Exception {
        Path csvFile = tempClasspathDir.resolve(csvPath);
        if (csvFile.getParent() != null) {
            Files.createDirectories(csvFile.getParent());
        }
        Files.writeString(csvFile, csvContent, StandardCharsets.UTF_8);

        ClassLoader originalClassLoader = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader testClassLoader = new URLClassLoader(
                new URL[]{tempClasspathDir.toUri().toURL()}, originalClassLoader)) {
            Thread.currentThread().setContextClassLoader(testClassLoader);
            action.run();
        } finally {
            Thread.currentThread().setContextClassLoader(originalClassLoader);
        }
    }

    private String deterministicPointId(String referenceCaseId) {
        return UUID.nameUUIDFromBytes(referenceCaseId.getBytes(StandardCharsets.UTF_8)).toString();
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
