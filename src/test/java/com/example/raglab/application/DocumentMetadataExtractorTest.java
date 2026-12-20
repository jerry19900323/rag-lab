package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.raglab.domain.DocumentChunk;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

@ExtendWith(OutputCaptureExtension.class)
class DocumentMetadataExtractorTest {
    private final ModelSelectionResolver models = mock(ModelSelectionResolver.class);
    private final ChatCompletionClient completion = mock(ChatCompletionClient.class);
    private final DocumentMetadataExtractor extractor = new DocumentMetadataExtractor(models, completion);
    private final ResolvedModel model = new ResolvedModel(ModelPurpose.DOCUMENT_SUMMARY,
            ModelProvider.CLOUDFLARE, "summary-model", "secret", "account", null);

    @Test
    void keepsOnlyEntitiesWhoseNameRoleAndEvidenceAreSupportedByTheDocument() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "title", "Operations policy",
                "title_source", "ORIGINAL",
                "topics", List.of("records management"),
                "keywords", List.of("archive"),
                "attributes", Map.of("policy_code", "POL-17"),
                "entities", List.of(
                        Map.of("name", "Jane Doe", "type", "person", "role", "Records Officer",
                                "evidence", "Jane Doe is the Records Officer responsible for archive retention."),
                        Map.of("name", "Archive System", "type", "system", "role", "stores records",
                                "evidence", "The Archive System stores records for seven years."),
                        Map.of("name", "Made Up", "type", "person", "role", "Director",
                                "evidence", "Made Up is the Director."))));
        DocumentProcessingResult document = document("Operations policy. Jane Doe is the Records Officer responsible for archive retention. "
                + "The Archive System stores records for seven years. The policy code is POL-17.");

        DocumentMetadata metadata = extractor.extract(document);

        assertThat(metadata.title()).isEqualTo("Operations policy");
        assertThat(metadata.entities()).extracting(DocumentEntity::name)
                .containsExactly("Jane Doe", "Archive System");
        assertThat(metadata.entities().get(0).chunkIndex()).isZero();
        assertThat(metadata.attributes()).containsEntry("policy_code", "POL-17");
    }

    @Test
    void keepsEntityAndSubjectWhenRoleEvidenceIsInDifferentChunks(CapturedOutput output) {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        String entityName = "Cinder Relay";
        String role = "Reliability Coordinator";
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(Map.of("name", entityName, "type", "SYSTEM", "role", role)),
                "document_subject", List.of(entityName)));
        DocumentProcessingResult document = documentWithChunks(
                entityName + " is the subject of this operations note.",
                "The operating role is " + role + ".",
                role + " maintains service availability.");
        assertThat(document.chunks()).filteredOn(chunk -> chunk.content().contains(entityName))
                .extracting(DocumentChunk::index).containsExactly(0);
        assertThat(document.chunks()).filteredOn(chunk -> chunk.content().contains(role))
                .extracting(DocumentChunk::index).containsExactly(1, 2);
        assertThat(document.chunks()).noneMatch(chunk -> chunk.content().contains(entityName)
                && chunk.content().contains(role));

        DocumentMetadata metadata = extractor.extract(document);

        assertThat(metadata.entities()).hasSize(1);
        assertThat(metadata.entities().get(0).name()).isEqualTo(entityName);
        assertThat(metadata.entities().get(0).role()).isNull();
        assertThat(metadata.entities().get(0).chunkIndex()).isZero();
        assertThat(metadata.documentSubjects()).containsExactly(entityName);
        assertThat(metadata.coverageStatus()).isEqualTo("COMPLETE");
        assertThat(output.getAll()).contains("roleRetained=false", "ROLE_TEXT_PRESENT_BUT_NO_EXPLICIT_LINK",
                        "acceptedEntityMatchCount=1")
                .doesNotContain(entityName, role, "is the subject of this operations note");
    }

    @Test
    void preservesRoleWhenNameAndRoleHaveEvidenceInTheSameChunk() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(Map.of("name", "Cinder Relay", "type", "SYSTEM",
                        "role", "Reliability Coordinator")),
                "document_subject", List.of("Cinder Relay")));

        DocumentMetadata metadata = extractor.extract(document(
                "Cinder Relay serves as the Reliability Coordinator."));

        assertThat(metadata.entities()).singleElement().satisfies(entity -> {
            assertThat(entity.name()).isEqualTo("Cinder Relay");
            assertThat(entity.role()).isEqualTo("Reliability Coordinator");
        });
        assertThat(metadata.documentSubjects()).containsExactly("Cinder Relay");
    }

    @Test
    void keepsExplicitRoleRelationshipAcrossChunkBoundariesAndPersistsItsSource() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        String name = "Amber Relay";
        String role = "Control System";
        String source = name + " serves as the " + role + " for the monitoring network.";
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(Map.of("name", name, "type", "SYSTEM", "role", role)),
                "document_subject", List.of(name)));

        DocumentProcessingResult nameBoundary = documentSplitAt(source, name.length());
        DocumentProcessingResult roleBoundary = documentSplitAt(source, (name + " serves as the ").length());
        for (DocumentProcessingResult splitDocument : List.of(nameBoundary, roleBoundary)) {
            assertThat(splitDocument.chunks()).noneMatch(chunk -> chunk.content().contains(name)
                    && chunk.content().contains(role));
        }
        DocumentMetadata afterNameCut = extractor.extract(nameBoundary);
        DocumentMetadata beforeRoleCut = extractor.extract(roleBoundary);

        for (DocumentMetadata metadata : List.of(afterNameCut, beforeRoleCut)) {
            assertThat(metadata.entities()).singleElement().satisfies(entity -> {
                assertThat(entity.name()).isEqualTo(name);
                assertThat(entity.role()).isEqualTo(role);
                assertThat(entity.evidence()).contains(name, role, "serves as");
            });
            assertThat(metadata.documentSubjects()).containsExactly(name);
        }
    }

    @Test
    void doesNotInferRoleFromCoOccurrenceInSameChunkOrAdjacentChunks(CapturedOutput output) {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(Map.of("name", "Cinder Relay", "type", "SYSTEM",
                        "role", "Reliability Coordinator")),
                "document_subject", List.of("Cinder Relay")));

        DocumentMetadata sameChunk = extractor.extract(document(
                "Cinder Relay is mentioned beside a Reliability Coordinator in this note."));
        DocumentMetadata adjacentChunks = extractor.extract(documentWithChunks(
                "Cinder Relay is mentioned in the first record.",
                "Reliability Coordinator is mentioned in a separate record."));

        assertThat(sameChunk.entities()).singleElement().satisfies(entity ->
                assertThat(entity.role()).isNull());
        assertThat(adjacentChunks.entities()).singleElement().satisfies(entity ->
                assertThat(entity.role()).isNull());
        assertThat(sameChunk.documentSubjects()).containsExactly("Cinder Relay");
        assertThat(adjacentChunks.documentSubjects()).containsExactly("Cinder Relay");
        assertThat(output.getAll()).contains("ROLE_TEXT_PRESENT_BUT_NO_EXPLICIT_LINK");
    }

    @Test
    void dropsIntentOnlyRoleWithoutAffectingVerifiedEntityOrSubject() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(Map.of("name", "Nacre Unit", "type", "PRODUCT",
                        "role", "Incident Coordinator")),
                "document_subject", List.of("Nacre Unit")));

        DocumentMetadata metadata = extractor.extract(document(
                "Nacre Unit seeks the role of Incident Coordinator for a future deployment."));

        assertThat(metadata.entities()).singleElement().satisfies(entity -> {
            assertThat(entity.name()).isEqualTo("Nacre Unit");
            assertThat(entity.role()).isNull();
        });
        assertThat(metadata.documentSubjects()).containsExactly("Nacre Unit");
    }

    @Test
    void keepsAnExplicitStructuredEntityRoleRecord() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(Map.of("name", "Aster Console", "type", "SYSTEM",
                        "role", "Alert Dispatcher")),
                "document_subject", List.of("Aster Console")));

        DocumentMetadata metadata = extractor.extract(document(
                "Entity: Aster Console; Role: Alert Dispatcher."));

        assertThat(metadata.entities()).singleElement().satisfies(entity ->
                assertThat(entity.role()).isEqualTo("Alert Dispatcher"));
        assertThat(metadata.documentSubjects()).containsExactly("Aster Console");
    }

    @Test
    void marksCoPresentRoleAsAmbiguousWhenMultipleEntitiesCouldOwnIt(CapturedOutput output) {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(
                        Map.of("name", "Aster Unit", "type", "SYSTEM", "role", "service operator"),
                        Map.of("name", "Boreal Unit", "type", "SYSTEM", "role", "service operator")),
                "document_subject", List.of("Aster Unit")));

        DocumentMetadata metadata = extractor.extract(document(
                "Aster Unit and Boreal Unit are mentioned as service operators in this note."));

        assertThat(metadata.entities()).hasSize(2).allSatisfy(entity -> assertThat(entity.role()).isNull());
        assertThat(metadata.documentSubjects()).containsExactly("Aster Unit");
        assertThat(output.getAll()).contains("ROLE_RELATION_AMBIGUOUS");
    }

    @Test
    void countsOverlappingCopiesOfOneRoleRelationOnlyOnce(CapturedOutput output) {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        String source = "Cinder Relay serves as Reliability Coordinator for the service.";
        int overlapStart = source.indexOf("serves");
        DocumentProcessingResult document = new DocumentProcessingResult("policy.txt", "TEXT",
                source.length(), 2, 800, 100, List.of(
                        new DocumentChunk(0, 0, overlapStart + 12, overlapStart + 12,
                                source.substring(0, overlapStart + 12)),
                        new DocumentChunk(1, overlapStart, source.length(), source.length() - overlapStart,
                                source.substring(overlapStart))));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(Map.of("name", "Cinder Relay", "type", "SYSTEM",
                        "role", "Reliability Coordinator")),
                "document_subject", List.of("Cinder Relay")));

        DocumentMetadata metadata = extractor.extract(document);

        assertThat(metadata.entities()).singleElement().satisfies(entity -> {
            assertThat(entity.role()).isEqualTo("Reliability Coordinator");
            assertThat(entity.evidence()).contains("Cinder Relay", "Reliability Coordinator");
        });
        assertThat(metadata.documentSubjects()).containsExactly("Cinder Relay");
        assertThat(output.getAll()).contains("roleEvidenceMatchCount=1", "roleEvidenceChunkIndices=[0, 1]");
    }

    @Test
    void doesNotAttachRoleFoundWithAnotherEntity() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(
                        Map.of("name", "Luma Sensor", "type", "PRODUCT", "role", "alert router"),
                        Map.of("name", "Orion Gateway", "type", "SYSTEM", "role", "alert router"))));

        DocumentMetadata metadata = extractor.extract(document(
                "Luma Sensor appears in the note, while Orion Gateway is the alert router."));

        assertThat(metadata.entities()).filteredOn(entity -> entity.name().equals("Luma Sensor"))
                .singleElement().satisfies(entity -> assertThat(entity.role()).isNull());
        assertThat(metadata.entities()).filteredOn(entity -> entity.name().equals("Orion Gateway"))
                .singleElement().satisfies(entity -> assertThat(entity.role()).isEqualTo("alert router"));
    }

    @Test
    void rejectsEntityWhenNameHasNoSourceEvidenceEvenIfRoleAppears() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(Map.of("name", "Phantom Device", "type", "PRODUCT",
                        "role", "Operations Lead")),
                "document_subject", List.of("Phantom Device")));

        DocumentMetadata metadata = extractor.extract(document("Operations Lead handles service escalations."));

        assertThat(metadata.entities()).isEmpty();
        assertThat(metadata.documentSubjects()).isEmpty();
        assertThat(metadata.coverageStatus()).isEqualTo("PARTIAL");
    }

    @Test
    void dropsRoleWithNoSourceEvidenceButKeepsNameAndSubject(CapturedOutput output) {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(Map.of("name", "Aster Console", "type", "SYSTEM",
                        "role", "Unavailable Function")),
                "document_subject", List.of("Aster Console")));

        DocumentMetadata metadata = extractor.extract(document("Aster Console manages device status."));

        assertThat(metadata.entities()).singleElement().satisfies(entity -> {
            assertThat(entity.name()).isEqualTo("Aster Console");
            assertThat(entity.role()).isNull();
        });
        assertThat(metadata.documentSubjects()).containsExactly("Aster Console");
        assertThat(output.getAll()).contains("ROLE_NOT_VERIFIED_IN_SOURCE");
    }

    @Test
    void preservesSameNameAmbiguityWhenUnverifiedRolesWouldOtherwiseCollapse() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        String sameName = "Shared Name";
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(
                        Map.of("name", sameName, "type", "OTHER", "role", "author"),
                        Map.of("name", sameName, "type", "OTHER", "role", "reviewer")),
                "document_subject", List.of(sameName)));
        DocumentProcessingResult document = documentWithChunks(
                sameName + " occurs in the report.", "The author prepared one section.",
                "The reviewer evaluated another section.");

        DocumentMetadata metadata = extractor.extract(document);

        assertThat(metadata.entities()).hasSize(2).allSatisfy(entity -> {
            assertThat(entity.name()).isEqualTo(sameName);
            assertThat(entity.role()).isNull();
        });
        assertThat(metadata.documentSubjects()).isEmpty();
    }

    @Test
    void examinesAllDocumentChunksInBoundedWindowsAndMergesVerifiedEntities() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        String first = "a".repeat(7000);
        String second = "b".repeat(7000) + " The Aurora Platform is operated by Acme Group.";
        when(completion.extractDocumentMetadata(eq(model), anyString()))
                .thenReturn(Map.of("entities", List.of()))
                .thenReturn(Map.of("entities", List.of(Map.of("name", "Aurora Platform", "type", "system",
                        "role", "is operated by Acme Group", "evidence",
                        "The Aurora Platform is operated by Acme Group."))));
        DocumentProcessingResult document = new DocumentProcessingResult("design.txt", "TEXT",
                first.length() + second.length(), 2, 800, 100, List.of(
                        new DocumentChunk(0, 0, first.length(), first.length(), first),
                        new DocumentChunk(1, first.length(), first.length() + second.length(),
                                second.length(), second)));

        DocumentMetadata metadata = extractor.extract(document);

        verify(completion, times(2)).extractDocumentMetadata(eq(model), anyString());
        assertThat(metadata.entities()).extracting(DocumentEntity::name).containsExactly("Aurora Platform");
        assertThat(metadata.entities().get(0).chunkIndex()).isEqualTo(1);
    }

    @Test
    void keepsVerifiedEntityWhenOptionalFieldsAreMissing() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(Map.of("name", "Aurora Platform"))));
        DocumentProcessingResult document = document("Aurora Platform handles event processing.");

        DocumentMetadata metadata = extractor.extract(document);

        assertThat(metadata.entities()).containsExactly(
                new DocumentEntity("Aurora Platform", null, null, null, 0));
        assertThat(metadata.toMap()).containsKey("entities");
        assertThat(metadata.inheritedValues(new MetadataFieldRegistry(""))).doesNotContainKey("documentEntities");
        assertThat(metadata.chunkValues("Aurora Platform handles event processing.", List.of()))
                .containsEntry("chunkEntities", List.of(Map.of("name", "Aurora Platform")))
                .containsKey("contextPrefix");
    }

    @Test
    void extractsGenericTypesSubjectsDatesAndExplicitApplicability() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "title", "Records retention and archive policy",
                "title_source", "GENERATED",
                "document_type", "POLICY",
                "languages", List.of("en", "bad language"),
                "topics", List.of("records retention", "made up topic"),
                "keywords", List.of("archive"),
                "entities", List.of(Map.of("name", "Records Office", "type", "ORGANIZATION",
                        "role", "publishes this policy", "aliases", List.of("Records Office"))),
                "document_subject", List.of("Records Office", "Missing Entity"),
                "time_references", List.of(
                        Map.of("type", "EFFECTIVE_FROM", "raw_text", "Effective from 2024",
                                "normalized_start", "2024", "precision", "YEAR"),
                        Map.of("type", "EVENT_DATE", "raw_text", "some date", "normalized_start", "2099",
                                "precision", "YEAR")),
                "applicability", Map.of("dimensions", List.of(Map.of("dimension", "DEPARTMENT",
                        "values", List.of("Finance", "Unknown Department"))),
                        "conditions", List.of("Applies to all Finance staff", "invented condition"))));
        DocumentProcessingResult document = document("Records retention and archive policy. "
                + "The Records Office (Records Office) publishes this policy. Effective from 2024. "
                + "Applies to all Finance staff.");

        DocumentMetadata metadata = extractor.extract(document);

        assertThat(metadata.titleSource()).isEqualTo("GENERATED");
        assertThat(metadata.documentType()).isEqualTo("POLICY");
        assertThat(metadata.languages()).containsExactly("en");
        assertThat(metadata.topics()).containsExactly("records retention");
        assertThat(metadata.documentSubjects()).containsExactly("Records Office");
        assertThat(metadata.timeReferences()).containsExactly(new DocumentMetadata.TimeReference(
                "EFFECTIVE_FROM", "Effective from 2024", "2024", null, "YEAR"));
        assertThat(metadata.applicabilityDimensions()).containsExactly(new DocumentMetadata.ApplicabilityDimension(
                "DEPARTMENT", List.of("Finance")));
        assertThat(metadata.applicabilityConditions()).containsExactly("Applies to all Finance staff");
    }

    @Test
    void isolatesMalformedApplicabilityAndNormalizesScalarDocumentSubject() {
        when(models.resolve(ModelPurpose.INFORMATION_EXTRACTION)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "title", "李二龙的工作经历",
                "title_source", "GENERATED",
                "document_type", "RESUME",
                "topics", List.of("Java开发", "数据库优化", "宠物照护"),
                "keywords", List.of("Java", "支付系统", "虚构工具"),
                "entities", List.of(Map.of("name", "李二龙", "type", "PERSON")),
                "document_subject", "李二龙",
                "applicability", List.of("not a dimension", Map.of("scope", "Finance"))));
        DocumentProcessingResult document = document("李二龙具有Java开发经验，负责支付系统，并进行了数据库性能优化。");

        DocumentMetadata metadata = extractor.extract(document);

        assertThat(metadata.title()).isEqualTo("李二龙的工作经历");
        assertThat(metadata.documentSubjects()).containsExactly("李二龙");
        assertThat(metadata.entities()).extracting(DocumentEntity::name).containsExactly("李二龙");
        assertThat(metadata.topics()).containsExactly("Java开发", "数据库优化");
        assertThat(metadata.keywords()).containsExactly("Java", "支付系统");
        assertThat(metadata.applicabilityDimensions()).isEmpty();
        assertThat(metadata.applicabilityConditions()).isEmpty();
        assertThat(metadata.coverageStatus()).isEqualTo("COMPLETE");
    }

    @Test
    void fallsBackToFilenameWhenNoModelIsConfigured() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.CHAT)).thenReturn(Optional.empty());

        DocumentMetadata metadata = extractor.extract(document("An ordinary note without a title."));

        assertThat(metadata.title()).isEqualTo("policy.txt");
        assertThat(metadata.titleSource()).isEqualTo("FILE_NAME");
        assertThat(metadata.documentType()).isEqualTo("UNKNOWN");
        assertThat(metadata.coverageStatus()).isEqualTo("PARTIAL");
    }

    @Test
    void usesAnswerModelWhenInformationExtractionAndSummaryModelsAreNotConfigured() {
        ResolvedModel answerModel = new ResolvedModel(ModelPurpose.ANSWER,
                ModelProvider.CLOUDFLARE, "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.INFORMATION_EXTRACTION)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(answerModel));
        when(completion.extractDocumentMetadata(eq(answerModel), anyString())).thenReturn(Map.of(
                "title", "Aurora Platform",
                "title_source", "ORIGINAL",
                "document_type", "TECHNICAL_DOCUMENT",
                "topics", List.of("event processing"),
                "keywords", List.of("Aurora Platform"),
                "entities", List.of(Map.of("name", "Aurora Platform", "type", "SYSTEM")),
                "document_subject", List.of("Aurora Platform")));
        DocumentProcessingResult document = document("Aurora Platform handles event processing.");

        DocumentMetadata metadata = extractor.extract(document);

        assertThat(metadata.title()).isEqualTo("Aurora Platform");
        assertThat(metadata.documentType()).isEqualTo("TECHNICAL_DOCUMENT");
        assertThat(metadata.topics()).containsExactly("event processing");
        assertThat(metadata.entities()).extracting(DocumentEntity::name).containsExactly("Aurora Platform");
        assertThat(metadata.coverageStatus()).isEqualTo("COMPLETE");
        verify(completion).extractDocumentMetadata(eq(answerModel), anyString());
    }

    @Test
    void selectedDocumentSummaryFallbackUsesMetadataSubjectReferencePrompt() {
        when(models.resolve(ModelPurpose.INFORMATION_EXTRACTION)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.cloudflare.com/client/v4/accounts/account/ai/v1/chat/completions"))
                .andExpect(jsonPath("$.model").value("summary-model"))
                .andExpect(jsonPath("$.messages[0].content").value(
                        org.hamcrest.Matchers.containsString("逐字复制同一响应 entities 中对应实体的正式 name")))
                .andExpect(jsonPath("$.messages[0].content").value(
                        org.hamcrest.Matchers.containsString("在最多 30 项的建议预算中优先保留该实体")))
                .andRespond(withSuccess("{\"choices\":[{\"message\":{\"content\":\"{}\"},"
                        + "\"finish_reason\":\"stop\"}]}", MediaType.APPLICATION_JSON));

        DocumentMetadata metadata = new DocumentMetadataExtractor(models,
                new ChatCompletionClient(builder.build())).extract(document("Generic technical document."));

        assertThat(metadata.documentSubjects()).isEmpty();
        server.verify();
    }

    @Test
    void recordsPartialMetadataWhenModelResolutionFails() {
        when(models.resolve(ModelPurpose.INFORMATION_EXTRACTION))
                .thenThrow(new IllegalStateException("assignment store unavailable"));

        DocumentMetadata metadata = extractor.extract(document("A technical note with useful content."));

        assertThat(metadata.title()).isEqualTo("policy.txt");
        assertThat(metadata.coverageStatus()).isEqualTo("PARTIAL");
    }

    @Test
    void recordsPartialCoverageWhenMetadataModelFailsForAWindow() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString()))
                .thenThrow(new ChatCompletionException("provider unavailable"));

        DocumentMetadata metadata = extractor.extract(document("A technical note."));

        assertThat(metadata.coverageStatus()).isEqualTo("PARTIAL");
        assertThat(metadata.title()).isEqualTo("policy.txt");
        assertThat(metadata.toMap()).containsEntry("coverage_status", "PARTIAL");
    }

    @Test
    void logsCandidateStagesWithoutWritingDocumentValues(CapturedOutput output) {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        String entitySentinel = "PRIVATE_ENTITY_SENTINEL_8F31";
        String subjectSentinel = "PRIVATE_SUBJECT_SENTINEL_9A42";
        String keywordPrefix = "PRIVATE_KEYWORD_SENTINEL_";
        StringBuilder source = new StringBuilder("Generic article about ").append(entitySentinel).append(". ");
        List<String> keywords = new java.util.ArrayList<>();
        keywords.add(keywordPrefix + "01");
        keywords.add(keywordPrefix + "01");
        keywords.add("UNSUPPORTED_KEYWORD_SENTINEL");
        for (int index = 2; index <= 17; index++) keywords.add(keywordPrefix + String.format("%02d", index));
        for (int index = 1; index <= 17; index++) source.append(keywordPrefix)
                .append(String.format("%02d", index)).append(' ');
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "keywords", keywords,
                "entities", List.of(Map.of("name", entitySentinel, "type", "OTHER")),
                "document_subject", List.of(subjectSentinel)));

        DocumentMetadata metadata = extractor.extract(document(source.toString()));

        assertThat(metadata.entities()).extracting(DocumentEntity::name).containsExactly(entitySentinel);
        assertThat(metadata.keywords()).hasSize(15);
        assertThat(metadata.documentSubjects()).isEmpty();
        assertThat(output.getAll())
                .contains("fieldPath=document_subject", "unmatchedCount=1", "finalRetainedCount=0")
                .contains("fieldPath=keywords", "inputCount=19", "addedCount=18",
                        "duplicateOrMergedCount=1", "candidateCount=18", "evidenceRejectedCount=1",
                        "overBudgetCount=2", "acceptedCount=15")
                .doesNotContain(entitySentinel, subjectSentinel, keywordPrefix, "UNSUPPORTED_KEYWORD_SENTINEL");
    }

    @Test
    void matchesSubjectReferencesUsingNfcWhilePreservingStrictBoundaries(CapturedOutput output) {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        String source = "Generic dossier mentions Atlas, Acme, Café, North Star, ＡＢＣ, ABC, "
                + "ACME, Inc., International Business Machines, IBM, Unlisted Organization, and Shared Name. "
                + "The shared name appears as author and reviewer.";
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(
                        Map.of("name", "Atlas", "type", "OTHER"),
                        Map.of("name", "Acme", "type", "ORGANIZATION"),
                        Map.of("name", "Café", "type", "OTHER"),
                        Map.of("name", "North Star", "type", "OTHER"),
                        Map.of("name", "ABC", "type", "OTHER"),
                        Map.of("name", "ACME, Inc.", "type", "ORGANIZATION"),
                        Map.of("name", "International Business Machines", "type", "ORGANIZATION",
                                "aliases", List.of("IBM")),
                        Map.of("name", "Shared Name", "type", "OTHER", "role", "author"),
                        Map.of("name", "Shared Name", "type", "OTHER", "role", "reviewer")),
                "document_subject", List.of("Atlas", "acme", "Cafe\u0301", " North Star ",
                        "North\u00a0Star", "ＡＢＣ", "ACME Inc.", "IBM", "Unlisted Organization", "Shared Name")));

        DocumentMetadata metadata = extractor.extract(document(source));

        // NFC 等价写法现在可以引用实体，但输出仍保留实体在原文中的显示名称。
        assertThat(metadata.documentSubjects()).containsExactly("Atlas", "Acme", "Café", "North Star");
        assertThat(metadata.entities()).filteredOn(entity -> entity.name().equals("Shared Name")).hasSize(2);
        assertThat(output.getAll())
                .contains("fieldPath=document_subject", "acceptedEntityCount=9", "matchLevel=FORMAL_NAME",
                        "matchedMultipleCount=1", "unmatchedCount=5", "finalRetainedCount=4",
                        "reasonCode=AMBIGUOUS_FORMAL_NAME");
    }

    @Test
    void doesNotUseAliasesWithoutEvidenceThatTheyBelongToTheirEntity(CapturedOutput output) {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(
                        Map.of("name", "Alpha", "type", "OTHER", "aliases", List.of("SharedRef", "SharedRef")),
                        Map.of("name", "Beta", "type", "OTHER", "aliases", List.of("SharedRef", "MissingRef"))),
                "document_subject", List.of("SharedRef", "MissingRef")));

        DocumentMetadata metadata = extractor.extract(document("Generic note mentions Alpha, Beta, and SharedRef."));

        assertThat(metadata.documentSubjects()).isEmpty();
        assertThat(metadata.entities()).extracting(DocumentEntity::aliases)
                .containsExactly(List.of("SharedRef"), List.of("SharedRef"));
        assertThat(output.getAll()).contains("aliasLookup=SKIPPED_NO_OWNERSHIP_EVIDENCE",
                "aliasMatchedEntityCount=0", "unmatchedCount=2", "reasonCode=REFERENCE_UNMATCHED");
    }

    @Test
    void formalNameMatchTakesPrecedenceOverAnotherEntityAlias(CapturedOutput output) {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(Map.of(
                "entities", List.of(
                        Map.of("name", "Atlas", "type", "SYSTEM"),
                        Map.of("name", "Boreal", "type", "SYSTEM", "aliases", List.of("Atlas"))),
                "document_subject", List.of("Atlas")));

        DocumentMetadata metadata = extractor.extract(document("Atlas and Boreal are systems in this note."));

        assertThat(metadata.documentSubjects()).containsExactly("Atlas");
        assertThat(output.getAll()).contains("matchLevel=FORMAL_NAME",
                "aliasLookup=SKIPPED_NO_OWNERSHIP_EVIDENCE", "matchedEntityCount=1");
    }

    @Test
    void sameFormalNameCollisionRemainsAmbiguousRegardlessOfEntityOrder(CapturedOutput output) {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        Map<String, Object> author = Map.of("name", "Shared Name", "type", "OTHER", "role", "author");
        Map<String, Object> reviewer = Map.of("name", "Shared Name", "type", "OTHER", "role", "reviewer");
        when(completion.extractDocumentMetadata(eq(model), anyString()))
                .thenReturn(Map.of("entities", List.of(author, reviewer), "document_subject", List.of("Shared Name"),
                        "topics", List.of("event processing"), "keywords", List.of("technical note")))
                .thenReturn(Map.of("entities", List.of(reviewer, author), "document_subject", List.of("Shared Name"),
                        "topics", List.of("event processing"), "keywords", List.of("technical note")));
        DocumentProcessingResult document = document("Generic technical note about event processing. "
                + "Shared Name is both an author and reviewer in this note.");

        DocumentMetadata firstOrder = extractor.extract(document);
        DocumentMetadata reversedOrder = extractor.extract(document);

        assertThat(firstOrder.documentSubjects()).isEmpty();
        assertThat(reversedOrder.documentSubjects()).isEmpty();
        assertThat(firstOrder.topics()).containsExactly("event processing");
        assertThat(firstOrder.keywords()).containsExactly("technical note");
        assertThat(firstOrder.coverageStatus()).isEqualTo("COMPLETE");
        assertThat(output.getAll()).contains("reasonCode=AMBIGUOUS_FORMAL_NAME");
    }

    @Test
    void keywordBudgetKeepsFirstSupportedCandidatesAndDependsOnInputOrder() {
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        List<String> ordered = new java.util.ArrayList<>();
        StringBuilder source = new StringBuilder("Generic technical note covering ");
        for (int index = 1; index <= 17; index++) {
            String term = String.format("term%02d", index);
            ordered.add(term);
            source.append(term).append(' ');
        }
        String importantLast = "importantLateCandidate";
        ordered.add(importantLast);
        source.append(importantLast);
        List<String> shuffled = new java.util.ArrayList<>(ordered);
        shuffled.remove(importantLast);
        shuffled.add(0, importantLast);
        when(completion.extractDocumentMetadata(eq(model), anyString()))
                .thenReturn(Map.of("keywords", ordered))
                .thenReturn(Map.of("keywords", shuffled));
        DocumentProcessingResult document = document(source.toString());

        DocumentMetadata originalOrder = extractor.extract(document);
        DocumentMetadata reordered = extractor.extract(document);

        assertThat(originalOrder.keywords()).hasSize(15).doesNotContain(importantLast);
        assertThat(reordered.keywords()).hasSize(15).contains(importantLast);
    }

    @Test
    void overlapDeduplicationRemovesOnlyOffsetVerifiedDuplicateTextAndPreservesMetadata() {
        String source = "设备说明 Atlas\nSection: Runtime\nAtlas uses Quartz Index and 湖泊处理器. Unicode: 领域🙂。"
                + " 后续章节包含唯一术语和实体，确保末尾短片段也被完整保留。";
        DocumentProcessingResult document = overlappingDocument(source, 32, 8);
        DocumentMetadataExtractor.MetadataSampleSet legacy = extractor.buildMetadataSamples(document, false);
        DocumentMetadataExtractor.MetadataSampleSet deduplicated = extractor.buildMetadataSamples(document, true);

        assertThat(deduplicated.windows()).hasSize(1);
        assertThat(stripChunkHeaders(deduplicated.windows())).isEqualTo(source);
        assertThat(stripChunkHeaders(legacy.windows())).isEqualTo(
                document.chunks().stream().map(DocumentChunk::content).collect(java.util.stream.Collectors.joining()));
        assertThat(deduplicated.overlapCharactersRemoved()).isEqualTo(8 * (document.chunks().size() - 1));
        assertThat(legacy.legacySampleCharacters() - deduplicated.sampleCharacters())
                .isEqualTo(deduplicated.overlapCharactersRemoved());
        assertThat(deduplicated.fallbackReason()).isEqualTo("NONE");

        when(models.resolve(ModelPurpose.INFORMATION_EXTRACTION)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        Map<String, Object> response = Map.of(
                "title", "Atlas", "title_source", "ORIGINAL", "document_type", "TECHNICAL_DOCUMENT",
                "topics", List.of("Atlas"), "keywords", List.of("Quartz Index", "湖泊处理器"),
                "entities", List.of(Map.of("name", "Atlas", "type", "SYSTEM")),
                "document_subject", List.of("Atlas"));
        when(completion.extractDocumentMetadata(eq(model), anyString())).thenReturn(response);
        DocumentMetadata oldMetadata = new DocumentMetadataExtractor(models, completion, false).extract(document);
        DocumentMetadata newMetadata = new DocumentMetadataExtractor(models, completion, true).extract(document);

        assertThat(newMetadata).isEqualTo(oldMetadata);
        assertThat(newMetadata.entities()).extracting(DocumentEntity::name).containsExactly("Atlas");
        assertThat(newMetadata.topics()).containsExactly("Atlas");
        assertThat(newMetadata.keywords()).containsExactly("Quartz Index", "湖泊处理器");
        assertThat(newMetadata.documentSubjects()).containsExactly("Atlas");
    }

    private DocumentProcessingResult overlappingDocument(String content, int chunkSize, int overlap) {
        List<DocumentChunk> chunks = new java.util.ArrayList<>();
        int start = 0;
        int index = 0;
        while (start < content.length()) {
            int end = Math.min(content.length(), start + chunkSize);
            String part = content.substring(start, end);
            chunks.add(new DocumentChunk(index++, start, end, part.length(), part));
            if (end == content.length()) break;
            start = end - overlap;
        }
        return new DocumentProcessingResult("policy.txt", "TEXT", content.length(), chunks.size(), chunkSize,
                overlap, chunks);
    }

    private String stripChunkHeaders(List<String> windows) {
        return windows.stream().map(window -> window.replaceAll("\\n?\\[Chunk \\d+\\]\\n", ""))
                .collect(java.util.stream.Collectors.joining());
    }

    private DocumentProcessingResult document(String content) {
        return new DocumentProcessingResult("policy.txt", "TEXT", content.length(), 1, 800, 100,
                List.of(new DocumentChunk(0, 0, content.length(), content.length(), content)));
    }

    private DocumentProcessingResult documentSplitAt(String content, int splitOffset) {
        return new DocumentProcessingResult("policy.txt", "TEXT", content.length(), 2, 800, 100, List.of(
                new DocumentChunk(0, 0, splitOffset, splitOffset, content.substring(0, splitOffset)),
                new DocumentChunk(1, splitOffset, content.length(), content.length() - splitOffset,
                        content.substring(splitOffset))));
    }

    private DocumentProcessingResult documentWithChunks(String... contents) {
        List<DocumentChunk> chunks = new java.util.ArrayList<>();
        int offset = 0;
        for (int index = 0; index < contents.length; index++) {
            String content = contents[index];
            chunks.add(new DocumentChunk(index, offset, offset + content.length(), content.length(), content));
            offset += content.length() + 1;
        }
        return new DocumentProcessingResult("policy.txt", "TEXT", offset, chunks.size(), 800, 100, chunks);
    }
}
