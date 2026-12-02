package com.company.chatbot.rag;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * Ingests the knowledge base after all beans exist but BEFORE the embedded web server starts accepting requests,
 * so no request can ever see an empty vector index. Calls through the Spring proxy so @Transactional applies.
 */
@Component
public class KnowledgeBaseInitializer implements SmartInitializingSingleton {

    private final KnowledgeBaseService knowledgeBase;

    public KnowledgeBaseInitializer(KnowledgeBaseService knowledgeBase) {
        this.knowledgeBase = knowledgeBase;
    }

    @Override
    public void afterSingletonsInstantiated() {
        knowledgeBase.initialise();
    }
}
