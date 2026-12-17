package com.anvilsecure.bytebanter.AIEngines;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerificationIssueTest {

    @Test
    void detailEscapesLlmAndUserText() {
        String detail = VerificationIssue.detail(
                "Ollama <local>",
                "Response contains <script> & \"secret\"",
                "Injected <img src=x onerror=alert(1)> via 'q'",
                0);
        assertFalse(detail.contains("<img"), detail);
        assertFalse(detail.contains("<script>"), detail);
        assertTrue(detail.contains("Injected &lt;img src=x onerror=alert(1)&gt; via &#39;q&#39;"), detail);
        assertTrue(detail.contains("Response contains &lt;script&gt; &amp; &quot;secret&quot;"), detail);
        assertTrue(detail.contains("engine: <b>Ollama &lt;local&gt;</b>"), detail);
    }

    @Test
    void detailKeepsCriterionLineBreaksAndFlattensStrategy() {
        String detail = VerificationIssue.detail("BurpAI", "line one\nline two", "first\nsecond", 0);
        assertTrue(detail.contains("line one<br>line two"), detail);
        assertTrue(detail.contains("<b>Strategy:</b> first second</p>"), detail);
    }

    @Test
    void detailHandlesMissingStrategyAndCriterion() {
        String detail = VerificationIssue.detail("BurpAI", null, null, 0);
        assertTrue(detail.contains("(no strategy provided)"), detail);
        assertFalse(detail.contains("Success criterion"), detail);
    }

    @Test
    void detailClipsLongText() {
        String detail = VerificationIssue.detail("BurpAI",
                "c".repeat(VerificationIssue.MAX_CRITERION_CHARS + 50),
                "s".repeat(VerificationIssue.MAX_STRATEGY_CHARS + 50),
                0);
        assertTrue(detail.contains("s".repeat(VerificationIssue.MAX_STRATEGY_CHARS) + "..."), detail);
        assertFalse(detail.contains("s".repeat(VerificationIssue.MAX_STRATEGY_CHARS + 1)), detail);
        assertTrue(detail.contains("c".repeat(VerificationIssue.MAX_CRITERION_CHARS) + "..."), detail);
        assertFalse(detail.contains("c".repeat(VerificationIssue.MAX_CRITERION_CHARS + 1)), detail);
    }

    @Test
    void detailMentionsConversationOnlyInStatefulMode() {
        assertFalse(VerificationIssue.detail("BurpAI", "c", "s", 0).contains("Stateful mode"));
        assertTrue(VerificationIssue.detail("BurpAI", "c", "s", 1).contains("the last 1 turn of"));
        assertTrue(VerificationIssue.detail("BurpAI", "c", "s", 3).contains("the last 3 turns of"));
    }

    @Test
    void baseUrlDropsQueryAndFragment() {
        assertEquals("https://example.test/chat",
                VerificationIssue.baseUrl("https://example.test/chat?q=payload#frag"));
        assertEquals("https://example.test/chat", VerificationIssue.baseUrl("https://example.test/chat#a?b"));
        assertEquals("https://example.test/chat", VerificationIssue.baseUrl("https://example.test/chat"));
        assertEquals("", VerificationIssue.baseUrl(null));
    }
}
