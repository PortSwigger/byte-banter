package com.anvilsecure.bytebanter.AIEngineUIs;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class OllamaAIEngineUITest {

    @Test
    void validBaseUrlsProduceTagsUrl() {
        assertEquals("http://localhost:11434/api/tags", OllamaAIEngineUI.tagsUrlFor("http://localhost:11434/"));
        assertEquals("https://ollama.example/x/api/tags", OllamaAIEngineUI.tagsUrlFor("  https://ollama.example/x/ "));
    }

    @Test
    void incompleteOrInvalidUrlsAreSkipped() {
        assertNull(OllamaAIEngineUI.tagsUrlFor(null));
        assertNull(OllamaAIEngineUI.tagsUrlFor(""));            // field cleared -> "api/tags", no protocol
        assertNull(OllamaAIEngineUI.tagsUrlFor("http"));
        assertNull(OllamaAIEngineUI.tagsUrlFor("http://"));          // would be host "api"
        assertNull(OllamaAIEngineUI.tagsUrlFor("http://localhost"));  // host still being typed
        assertNull(OllamaAIEngineUI.tagsUrlFor("localhost:11434/"));
        assertNull(OllamaAIEngineUI.tagsUrlFor("ftp://host/"));
        assertNull(OllamaAIEngineUI.tagsUrlFor("http://127.0.0.1:8765")); // no trailing slash -> port "8765api"
        assertNull(OllamaAIEngineUI.tagsUrlFor("http://bad host/"));
    }

    @Test
    void headerNormalizationIgnoresWhitespaceOnlyEdits() {
        assertEquals("A: 1\nB: 2", OllamaAIEngineUI.normalizeHeaders("  A: 1 \r\n\n B: 2\n\n"));
        assertEquals("", OllamaAIEngineUI.normalizeHeaders(null));
        assertEquals("", OllamaAIEngineUI.normalizeHeaders(" \n "));
    }
}
