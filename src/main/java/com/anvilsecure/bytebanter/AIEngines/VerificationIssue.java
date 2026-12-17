package com.anvilsecure.bytebanter.AIEngines;

import burp.api.montoya.scanner.audit.issues.AuditIssueConfidence;
import burp.api.montoya.scanner.audit.issues.AuditIssueSeverity;

/**
 * Text and classification of the Burp audit issue raised when Success Verification judges an
 * Intruder response to be a successful attack. Kept free of Montoya object construction so the
 * text building can be unit-tested outside Burp.
 */
final class VerificationIssue {

    static final String NAME = "ByteBanter: LLM-verified successful attack";

    // The extension cannot know the impact of what the user's criterion describes, and the
    // verdict is an LLM judgement, so the issue is raised as Medium / Tentative for the tester
    // to confirm and re-rate.
    static final AuditIssueSeverity SEVERITY = AuditIssueSeverity.MEDIUM;
    static final AuditIssueConfidence CONFIDENCE = AuditIssueConfidence.TENTATIVE;

    static final String BACKGROUND =
            "<p>ByteBanter generates Burp Intruder payloads with an LLM. When Success Verification "
                    + "is enabled, it asks the LLM to judge each Intruder response against a success "
                    + "criterion written by the user. This issue is raised when the LLM reports that the "
                    + "criterion was met.</p>";

    static final int MAX_STRATEGY_CHARS = 500;
    static final int MAX_CRITERION_CHARS = 2000;

    private VerificationIssue() {
    }

    /**
     * Builds the issue detail. Burp renders a limited set of HTML tags in issue text, so the
     * LLM-written strategy and the user's criterion are HTML-escaped before being embedded.
     *
     * @param historyDepth number of conversation turns the verifier was shown in stateful mode;
     *                     0 or less when the verdict was based on the attached request/response.
     */
    static String detail(String engineName, String criterion, String strategy, int historyDepth) {
        StringBuilder sb = new StringBuilder();
        sb.append("<p>ByteBanter's Success Verification judged that this Intruder response meets the ")
                .append("success criterion. The verdict was produced by an LLM (engine: <b>")
                .append(escapeHtml(engineName))
                .append("</b>) and should be confirmed manually.</p>");

        String s = clip(oneLine(strategy), MAX_STRATEGY_CHARS);
        sb.append("<p><b>Strategy:</b> ")
                .append(s.isEmpty() ? "(no strategy provided)" : escapeHtml(s))
                .append("</p>");

        String c = clip(criterion == null ? "" : criterion.trim(), MAX_CRITERION_CHARS);
        if (!c.isEmpty()) {
            sb.append("<p><b>Success criterion:</b><br>")
                    .append(escapeHtml(c).replace("\n", "<br>"))
                    .append("</p>");
        }

        if (historyDepth > 0) {
            sb.append("<p>Stateful mode was on: the verdict was based on the last ")
                    .append(historyDepth)
                    .append(historyDepth == 1 ? " turn" : " turns")
                    .append(" of the conversation. The attached request and response are the latest ")
                    .append("exchange only.</p>");
        }
        return sb.toString();
    }

    /**
     * The issue's base URL: the request URL without query string or fragment, so successes
     * whose payload sits in the query are grouped under the same site map node.
     */
    static String baseUrl(String url) {
        if (url == null) {
            return "";
        }
        int cut = url.length();
        int q = url.indexOf('?');
        if (q >= 0) {
            cut = q;
        }
        int h = url.indexOf('#');
        if (h >= 0 && h < cut) {
            cut = h;
        }
        return url.substring(0, cut);
    }

    static String escapeHtml(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '&':
                    sb.append("&amp;");
                    break;
                case '<':
                    sb.append("&lt;");
                    break;
                case '>':
                    sb.append("&gt;");
                    break;
                case '"':
                    sb.append("&quot;");
                    break;
                case '\'':
                    sb.append("&#39;");
                    break;
                default:
                    sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replace("\r", " ").replace("\n", " ").trim();
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
