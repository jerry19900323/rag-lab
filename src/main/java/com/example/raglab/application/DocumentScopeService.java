package com.example.raglab.application;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import org.springframework.stereotype.Service;

/** Resolves explicit document and knowledge-base selectors before search. */
@Service
public class DocumentScopeService {
    private final KnowledgeBaseService bases;
    private final DocumentMetadataQuery documents;
    private final AccessPolicyService access;

    public DocumentScopeService(KnowledgeBaseService bases, DocumentMetadataQuery documents) {
        this.bases = bases;
        this.documents = documents;
        this.access = null;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DocumentScopeService(KnowledgeBaseService bases, DocumentMetadataQuery documents,
            AccessPolicyService access) {
        this.bases = bases;
        this.documents = documents;
        this.access = access;
    }

    /** Production entry point: a missing selector still means only currently authorized documents. */
    public List<String> resolve(long userId, String knowledgeBaseId, String documentId,
            List<String> documentIds) {
        if (access == null) return resolve(knowledgeBaseId, documentId, documentIds);
        List<String> allowed;
        if (knowledgeBaseId == null) allowed = access.readableDocumentIds(userId);
        else {
            access.requireReadBase(userId, knowledgeBaseId);
            allowed = bases.documentIds(knowledgeBaseId);
        }
        if (documentId != null && documentIds != null && !documentIds.contains(documentId))
            throw new IllegalArgumentException("documentId must also appear in documentIds");
        List<String> requested = documentIds == null ? null : new ArrayList<>(new LinkedHashSet<>(documentIds));
        if (documentId != null && requested == null) requested = List.of(documentId);
        if (requested == null) return allowed;
        for (String id : requested) {
            access.requireReadDocument(userId, id);
            if (knowledgeBaseId != null && !allowed.contains(id))
                throw new IllegalArgumentException("document scope is outside the selected knowledge base");
        }
        return List.copyOf(requested);
    }

    public boolean canReadDocument(long userId, String documentId) {
        if (access == null) return documents.findDocument(documentId).isPresent();
        try {
            access.requireReadDocument(userId, documentId);
            return true;
        } catch (AccessDeniedException | DocumentNotFoundException | KnowledgeBaseNotFoundException denied) {
            return false;
        }
    }

    public boolean canReuseTurn(long userId, ConversationHistoryService.Turn turn) {
        return Boolean.TRUE.equals(turn.provenanceKnown()) && turn.sources().stream().allMatch(citation ->
                citation.available() && citation.source() != null
                && canReadDocument(userId, citation.source().documentId()));
    }

    /** null means unrestricted; an empty list means an explicitly empty scope. */
    public List<String> resolve(String knowledgeBaseId, String documentId, List<String> documentIds) {
        List<String> baseIds = knowledgeBaseId == null ? null : bases.documentIds(knowledgeBaseId);
        if (documentId != null && documentIds != null && !documentIds.contains(documentId))
            throw new IllegalArgumentException("documentId must also appear in documentIds");
        List<String> requested = documentIds == null ? null : new ArrayList<>(new LinkedHashSet<>(documentIds));
        if (documentId != null && requested == null) requested = List.of(documentId);
        if (requested == null) return baseIds;
        for (String id : requested) {
            if (documents.findDocument(id).isEmpty()) throw new DocumentNotFoundException(id);
        }
        if (baseIds == null) return List.copyOf(requested);
        if (!baseIds.containsAll(requested))
            throw new IllegalArgumentException("document scope is outside the selected knowledge base");
        return List.copyOf(requested);
    }
}
