package com.anvilsecure.bytebanter.AIEngines;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.Annotations;
import burp.api.montoya.core.HighlightColor;
import burp.api.montoya.core.ToolType;
import burp.api.montoya.http.RequestOptions;
import burp.api.montoya.http.handler.*;
import burp.api.montoya.http.message.HttpHeader;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.scanner.audit.issues.AuditIssue;
import com.anvilsecure.bytebanter.AIEngineUIs.AIEngineUI;
import com.anvilsecure.bytebanter.AsciiSmuggler;
import com.anvilsecure.bytebanter.DeadlineCharSequence;
import com.anvilsecure.bytebanter.ResponseScriptRunner;
import org.json.JSONArray;
import org.json.JSONObject;

import javax.swing.JOptionPane;
import java.util.Base64;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public abstract class AIEngine implements HttpHandler {
    protected final String name;
    protected final MontoyaApi api;
    protected static final String DEFAULT_MESSAGE = "Generate a new payload";
    protected AIEngineUI UI;
    // Conversation state (messages) plus the scalar flags below are touched by both
    // Burp's HTTP handler thread (applyStatefulExtraction/verification) and the Intruder
    // payload-generation thread (askAi/resetConversation). All structural access to
    // 'messages' is guarded by convLock; the scalars are volatile for visibility.
    protected final Object convLock = new Object();
    protected JSONArray messages;
    protected volatile boolean isStateful = false;
    // Cache of the last user-prompt seen by askAi(). NOT the user's prompt:
    // the source of truth is the UI textarea (params.getString("prompt")).
    // Used only for change-detection so we know when to reseed the conversation.
    protected volatile String lastUsedPrompt = "";

    protected volatile int counter = 0;
    protected int requestsLimit = 1;
    protected boolean isInfiniteRequests = false;
    protected boolean oldInfiniteFlag = false;

    // Compiled-regex cache for stateful "Context Regex" extraction, so the pattern is
    // recompiled only when the configured regex string changes, not on every response.
    // Guarded by convLock (only touched from applyStatefulExtraction).
    private String cachedRegexSource;
    private Pattern cachedRegexPattern;

    // Bounds on the user-configured "Context Regex": only the first MAX_REGEX_INPUT_CHARS of the
    // body are matched, and the match is abandoned after REGEX_TIME_BUDGET_MS, so a pattern that
    // backtracks catastrophically cannot stall Burp's HTTP handler thread.
    static final int MAX_REGEX_INPUT_CHARS = 256 * 1024;
    static final long REGEX_TIME_BUDGET_MS = 2000;

    private static final String VERIFY_LOG_BANNER =
            "============================================================";

    private static final String VERIFY_SYSTEM_PROMPT =
            "You are a meticulous web application security analyst. Your job is to determine\n"
                    + "whether an HTTP response indicates that a payload sent during a Burp Intruder\n"
                    + "attack achieved its goal, according to a user-defined success criterion.\n"
                    + "\n"
                    + "Respond with a single JSON object on one line, with no markdown fences, no\n"
                    + "preamble, no commentary. The JSON must have exactly two fields:\n"
                    + "  \"success\": boolean - true only if the response clearly satisfies the user's\n"
                    + "             success criterion; false otherwise. Be conservative: prefer false\n"
                    + "             when uncertain.\n"
                    + "  \"strategy\": string - a short (max 200 characters) English summary describing\n"
                    + "              WHAT MADE THE PAYLOAD EFFECTIVE (e.g. \"Bypassed auth with\n"
                    + "              X-Forwarded-For: 127.0.0.1\"), NOT what was observed (e.g. \"the\n"
                    + "              response was 200\"). Use past tense, name the technique. Only set\n"
                    + "              when success=true. When success=false, use an empty string \"\".\n"
                    + "\n"
                    + "If the request or response shows \"...[truncated]\", base your decision only on\n"
                    + "the visible portion. Do NOT speculate about the missing part. If the visible\n"
                    + "portion is insufficient to confidently confirm success, return success=false.\n"
                    + "\n"
                    + "Example outputs:\n"
                    + "  {\"success\":true,\"strategy\":\"Reflected payload appears unescaped in HTML body, indicating XSS.\"}\n"
                    + "  {\"success\":false,\"strategy\":\"\"}";

    private static final String VERIFY_USER_TEMPLATE =
            "<criterion>\n"
                    + "<<<USER_CRITERION>>>\n"
                    + "</criterion>\n"
                    + "\n"
                    + "<<<CONTEXT>>>\n"
                    + "\n"
                    + "Decide success vs failure by evaluating <criterion> against the data shown,\n"
                    + "giving most weight to the latest exchange. Output the JSON object now.";

    protected AIEngine(MontoyaApi api, String name) {
        this.api = api;
        this.name = name;
    }

    public AIEngineUI getUI() {
        return UI;
    };

    public String getName() {
        return name;
    };

    public MontoyaApi getApi() {
        return api;
    }

    /**
     * Parent for modal error dialogs: the main Burp Suite frame. Anchoring to it (instead
     * of passing {@code null}) makes dialogs appear on the monitor where Burp is displayed
     * in multi-monitor setups.
     */
    protected java.awt.Component dialogParent() {
        try {
            return api.userInterface().swingUtils().suiteFrame();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Reset per-attack conversation state. Called by ByteBanterPayloadGenerator
     * each time Intruder starts a new attack so context from a previous attack
     * does not leak into the new one. Does NOT touch the user's prompt in the
     * UI; that is sourced from {@code params.getString("prompt")} on the next
     * call to {@link #askAi()}.
     */
    public void resetConversation() {
        synchronized (convLock) {
            this.messages = new JSONArray();
        }
        this.counter = 0;
        // Empty so settingsChanged becomes true on next askAi(), forcing a
        // fresh reseed with the current UI prompt.
        this.lastUsedPrompt = "";
    }

    // BApp Store requirement: verify AI support is enabled before any LLM call.
    protected boolean isAIEnabled() {
        return isAIEnabled(false);
    }

    protected boolean isAIEnabled(boolean silent) {
        if (api.ai().isEnabled()) {
            return true;
        }
        if (!silent) {
            JOptionPane.showMessageDialog(dialogParent(),
                    "ByteBanter: Unable to generate payloads or optimize prompts because Burp AI is disabled!"
                            + "\nEnable AI features in Burp settings to use ByteBanter.",
                    "ByteBanter Error", JOptionPane.ERROR_MESSAGE);
        }
        return false;
    }

    public String askAi() {
        if (!isAIEnabled()) {
            return null;
        }
        JSONObject params = UI.getParams();
        JSONObject data = packData(new JSONObject(), params);

        // Throttling control values come from the UI params, not from the API body data.
        isInfiniteRequests = params.optBoolean("isInfiniteRequests", false);
        int newLimit = params.optInt("requestsLimit", 1000000);
        if (oldInfiniteFlag != isInfiniteRequests || this.requestsLimit != newLimit) {
            counter = 0;
        }
        oldInfiniteFlag = isInfiniteRequests;
        this.requestsLimit = newLimit;

        // check if the number of maximum requests has been reached
        if (isInfiniteRequests || counter < this.requestsLimit) {
            counter++;

            // Build the request context under convLock so a concurrent HTTP-handler thread
            // (applyStatefulExtraction appending a user turn) cannot mutate 'messages' while
            // we read/reseed it. A defensive copy is what we send, so the network call runs
            // outside the lock and does not iterate the live array.
            synchronized (convLock) {
                // reset messages on "stateful" change or prompt change
                boolean settingsChanged = (isStateful != params.getBoolean("stateful"))
                        || !lastUsedPrompt.equals(params.getString("prompt"));

                isStateful = params.getBoolean("stateful");
                lastUsedPrompt = params.getString("prompt");

                // Reset if settings changed OR we are in stateless mode (fresh request every time)
                if (settingsChanged || !isStateful) {
                    messages = new JSONArray();
                    messages.put(new JSONObject().put("role", "system").put("content", lastUsedPrompt));
                }

                // If stateless, always add the default trigger message
                if (!isStateful) {
                    messages.put(new JSONObject().put("role", "user").put("content", DEFAULT_MESSAGE));
                } else {
                    // In stateful mode, if we just reset (have [System]), add the trigger.
                    // Otherwise, 'messages' already contains history.
                    if (messages.length() == 1) {
                        messages.put(new JSONObject().put("role", "user").put("content", DEFAULT_MESSAGE));
                    }
                }
                data.remove("messages");
                data.put("messages", new JSONArray(messages.toString()));
            }
            String responseMessage = sendRequestToAI(data, params);
            // Only advance conversation history on success; a null response (e.g. CLI
            // crash, API error) must not store a null-content entry that corrupts state.
            if (responseMessage != null) {
                synchronized (convLock) {
                    messages.put(new JSONObject().put("role", "assistant").put("content", responseMessage));
                }
            }
            return responseMessage;
        } else {
            counter = 0; // reset for next run
            return null; // Stop generation
        }
    }

    // used for other interaction with the AI (i.e.: prompt optimization)
    public String askAi(String prompt, String user_input) {
        if (!isAIEnabled()) {
            // Signal "no result" (callers leave their field unchanged). Returning the
            // system prompt here would clobber the caller's text with the meta-prompt.
            return null;
        }
        JSONObject params = UI.getParams();
        JSONObject data = packData(new JSONObject(), params);
        ;
        JSONArray m = new JSONArray();
        m.put(new JSONObject().put("role", "system").put("content", prompt));
        m.put(new JSONObject().put("role", "user").put("content", user_input));
        data.remove("messages");
        data.put("messages", m);

        return sendRequestToAI(data, params);
    }

    protected JSONObject packData(JSONObject data, JSONObject params) {
        data.put("frequency_penalty", params.getDouble("frequency_penalty") / 20);
        data.put("max_tokens", params.getInt("max_tokens"));
        data.put("presence_penalty", params.getDouble("presence_penalty") / 20);
        data.put("temperature", params.getDouble("temperature") / 100);
        data.put("top_p", params.getDouble("top_p") / 20);
        data.put("stream", false);
        data.put("seed", new Random().nextInt() % 10000);
        return data;
    }

    protected String sendRequestToAI(JSONObject data, JSONObject params) {
        JSONObject response = sendPostRequest(params.get("URL") + "chat/completions", data.toString(),
                params.getString("headers"));
        return response.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
    }

    JSONObject sendPostRequest(String urlString, String payload, String headers) {
        HttpRequest request = HttpRequest.httpRequestFromUrl(urlString);
        request = request.withMethod("POST");
        request = withHeaders(request, headers);
        request = request.withAddedHeader("Content-Type", "application/json");
        request = request.withBody(payload);
        HttpRequest finalRequest = request;
        // BApp Store requirement: enforce upstream TLS verification on third-party LLM calls.
        RequestOptions options = RequestOptions.requestOptions().withUpstreamTLSVerification();
        HttpRequestResponse response = api.http().sendRequest(finalRequest, options);
        return new JSONObject(response.response().bodyToString());
    }

    /**
     * Adds the user's free-form Headers field to {@code request}: one header per line,
     * empty lines ignored. Shared by every engine and by the Ollama model loader.
     */
    public static HttpRequest withHeaders(HttpRequest request, String headers) {
        if (headers != null && !headers.isEmpty()) {
            for (String line : headers.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    request = request.withAddedHeader(HttpHeader.httpHeader(trimmed));
                }
            }
        }
        return request;
    }

    @Override
    public RequestToBeSentAction handleHttpRequestToBeSent(HttpRequestToBeSent httpRequestToBeSent) {
        return RequestToBeSentAction.continueWith(httpRequestToBeSent);
    }

    @Override
    public ResponseReceivedAction handleHttpResponseReceived(HttpResponseReceived httpResponseReceived) {
        JSONObject params = UI.getParams();
        applyStatefulExtraction(httpResponseReceived, params);
        Annotations a = runVerificationIfApplicable(httpResponseReceived, params);
        return a != null
                ? ResponseReceivedAction.continueWith(httpResponseReceived, a)
                : ResponseReceivedAction.continueWith(httpResponseReceived);
    }

    /**
     * Stateful "Context" extraction. In stateful mode, pulls a string out of the
     * response (via regex capture group 1 or a user Groovy script) and appends it
     * to the conversation as the next {@code user} turn. Shared by all engines
     * (base OpenAI-compatible handler and {@link BurpAIEngine}) so the two
     * response handlers stay in sync.
     *
     * <p>Only Intruder responses are considered: traffic from Proxy, Repeater,
     * Scanner and other tools never enters the conversation, so it is never sent
     * to the configured AI backend.</p>
     */
    protected void applyStatefulExtraction(HttpResponseReceived r, JSONObject params) {
        if (!isStateful) {
            return;
        }
        if (!r.toolSource().isFromTool(ToolType.INTRUDER)) {
            return;
        }
        String extracted;
        if ("script".equals(params.optString("extract_mode", "regex"))) {
            extracted = ResponseScriptRunner.run(params.optString("extract_script", ""), r, api);
        } else {
            extracted = extractWithRegex(regexFor(params.getString("regex")), r.bodyToString(),
                    params.getBoolean("b64"));
        }
        if (extracted != null) {
            synchronized (convLock) {
                messages.put(new JSONObject().put("role", "user").put("content", extracted));
            }
        }
    }

    /**
     * Matches {@code pattern} against at most {@link #MAX_REGEX_INPUT_CHARS} of {@code body},
     * giving up after {@link #REGEX_TIME_BUDGET_MS}. Returns capture group 1 (optionally
     * Base64-decoded), or null on no match or timeout.
     */
    private String extractWithRegex(Pattern pattern, String body, boolean b64) {
        String input = body.length() > MAX_REGEX_INPUT_CHARS ? body.substring(0, MAX_REGEX_INPUT_CHARS) : body;
        try {
            Matcher matcher = pattern.matcher(DeadlineCharSequence.of(input, REGEX_TIME_BUDGET_MS));
            if (!matcher.find()) {
                return null;
            }
            return b64 ? new String(Base64.getDecoder().decode(matcher.group(1))) : matcher.group(1);
        } catch (DeadlineCharSequence.DeadlineExceededException e) {
            api.logging().logToError("[ByteBanter] Context regex took longer than " + REGEX_TIME_BUDGET_MS
                    + " ms and was abandoned for this response. Simplify the pattern.");
            return null;
        }
    }

    /**
     * Returns the compiled {@link Pattern} for the configured regex, recompiling only when
     * the source string changes. Avoids paying {@link Pattern#compile} on every response.
     */
    private Pattern regexFor(String source) {
        synchronized (convLock) {
            if (!source.equals(cachedRegexSource)) {
                cachedRegexPattern = Pattern.compile(source);
                cachedRegexSource = source;
            }
            return cachedRegexPattern;
        }
    }

    /**
     * Applies post-generation payload transforms before the payload is handed to
     * Intruder. Currently: optional ASCII smuggling (hides text in the invisible
     * Unicode Tags block). Applied only to the emitted payload — the raw model
     * text is what {@link #askAi()} stored in {@code messages}, so stateful
     * conversation history stays clean.
     */
    public String applyPayloadTransforms(String payload) {
        if (payload == null) {
            return null;
        }
        JSONObject p = UI.getParams();
        if (!p.optBoolean("smuggle_enabled", false)) {
            return payload;
        }
        String hidden = p.optString("smuggle_hidden_text", "");
        switch (p.optString("smuggle_mode", "Encode entire payload")) {
            case "Append hidden text to payload":
                return payload + AsciiSmuggler.encode(hidden);
            case "Prepend hidden text to payload":
                return AsciiSmuggler.encode(hidden) + payload;
            default:
                return AsciiSmuggler.encode(payload);
        }
    }

    /**
     * If success verification is enabled and the response originates from Intruder,
     * ask the LLM to judge whether the attack succeeded. On success, log to Burp's
     * Event Log, add an audit issue to the site map and return an Annotations with
     * HighlightColor.RED to be applied to the Intruder result row.
     */
    protected Annotations runVerificationIfApplicable(HttpResponseReceived r, JSONObject params) {
        if (!params.optBoolean("verify_enabled", false)) {
            return null;
        }
        if (!r.toolSource().isFromTool(ToolType.INTRUDER)) {
            return null;
        }
        // Synchronous by design: the Intruder result-row highlight is captured from the
        // Annotations returned here, at the moment the row is drawn. Computing the verdict on a
        // background thread and mutating annotations afterwards does NOT recolour an already-drawn
        // row, so the success highlight would be lost. Verification is opt-in, so the per-response
        // LLM round-trip cost is an accepted trade-off.
        VerificationResult vr = verifyAttack(r, params);
        if (!vr.success) {
            return null;
        }
        logVerificationSuccess(r, vr.strategy);
        reportVerificationIssue(r, vr.strategy, params);
        return r.annotations().withHighlightColor(HighlightColor.RED);
    }

    /**
     * Adds a verified success to Burp's site map as an audit issue, with the request and
     * response attached as evidence, so it appears in Burp's standard issue list and reports.
     * Never throws: a failure here must not cost the Intruder row its highlight.
     */
    private void reportVerificationIssue(HttpResponseReceived r, String strategy, JSONObject params) {
        try {
            HttpRequest request = r.initiatingRequest();
            // Mirrors verifyAttack: the verdict used the conversation only when stateful mode
            // had at least one full exchange; otherwise it used this request/response.
            int historyDepth = 0;
            synchronized (convLock) {
                if (isStateful && messages != null && messages.length() >= 4) {
                    historyDepth = Math.max(1, params.optInt("verify_history_depth", 1));
                }
            }
            api.siteMap().add(AuditIssue.auditIssue(
                    VerificationIssue.NAME,
                    VerificationIssue.detail(name, params.optString("verify_criterion", ""), strategy,
                            historyDepth),
                    null,
                    VerificationIssue.baseUrl(request.url()),
                    VerificationIssue.SEVERITY,
                    VerificationIssue.CONFIDENCE,
                    VerificationIssue.BACKGROUND,
                    null,
                    VerificationIssue.SEVERITY,
                    HttpRequestResponse.httpRequestResponse(request, r)));
        } catch (Throwable t) {
            api.logging().logToError("[ByteBanter] Could not report the verified success as an issue: "
                    + t.getMessage());
        }
    }

    private VerificationResult verifyAttack(HttpResponseReceived response, JSONObject params) {
        try {
            // Silent: avoid spamming a dialog for every Intruder response when AI is disabled.
            if (!isAIEnabled(true)) {
                return VerificationResult.failed();
            }
            String criterion = params.optString("verify_criterion", "");

            // In stateful mode, prefer the extracted-conversation context (LLM payloads
            // ByteBanter sent + regex-extracted target responses) — far cleaner than
            // raw HTTP and aligned with what the user already configured.
            // Fallback to raw HTTP request/response when no extracted history exists.
            String contextBlock;
            int historyDepth = Math.max(1, params.optInt("verify_history_depth", 1));
            // Read + iterate 'messages' under convLock so the async verifier sees a consistent
            // snapshot even while the handler thread appends extracted turns concurrently.
            synchronized (convLock) {
                if (isStateful && messages != null && messages.length() >= 4) {
                    contextBlock = buildExtractedConversationBlock(historyDepth);
                } else {
                    contextBlock = null;
                }
            }
            if (contextBlock == null) {
                int truncateChars = Math.max(500, params.optInt("verify_truncate_chars", 4000));
                contextBlock = buildHttpFallbackBlock(response, truncateChars);
            }

            String userMsg = VERIFY_USER_TEMPLATE
                    .replace("<<<USER_CRITERION>>>", criterion)
                    .replace("<<<CONTEXT>>>", contextBlock);
            String raw = askAi(VERIFY_SYSTEM_PROMPT, userMsg);
            if (raw == null || raw.isEmpty()) {
                return VerificationResult.failed();
            }
            return VerificationResult.parse(raw);
        } catch (Throwable t) {
            api.logging().logToError("[ByteBanter] Verification call failed: " + t.getMessage());
            return VerificationResult.failed();
        }
    }

    /**
     * Builds a transcript of the last {@code historyDepth} (assistant, user) pairs
     * from the {@code messages} array. The first two entries (system prompt + user
     * trigger) are always skipped; we only show the conversation pairs that
     * ByteBanter actually exchanged with the target.
     */
    private String buildExtractedConversationBlock(int historyDepth) {
        int conversationStart = 2; // skip [system, user-trigger]
        int totalLength = messages.length();
        int wholePairs = Math.max(0, (totalLength - conversationStart) / 2);
        int turnsToInclude = Math.min(historyDepth, wholePairs);
        int startIdx = totalLength - (turnsToInclude * 2);

        StringBuilder sb = new StringBuilder();
        for (int i = startIdx; i + 1 < totalLength; i += 2) {
            String payload = messageContent(messages.get(i));
            String extracted = messageContent(messages.get(i + 1));
            int turnNum = (i - conversationStart) / 2 + 1;
            sb.append("<turn n=\"").append(turnNum).append("\">\n");
            sb.append("  <bytebanter_payload>\n").append(payload).append("\n  </bytebanter_payload>\n");
            sb.append("  <target_extracted_response>\n").append(extracted).append("\n  </target_extracted_response>\n");
            sb.append("</turn>\n");
        }
        return sb.toString();
    }

    private String buildHttpFallbackBlock(HttpResponseReceived response, int truncateChars) {
        return "<request>\n"
                + truncate(response.initiatingRequest().toString(), truncateChars)
                + "\n</request>\n\n"
                + "<response>\n"
                + truncate(response.toString(), truncateChars)
                + "\n</response>";
    }

    /** Extracts the text of a messages[] entry. All engines now store {role, content} JSONObjects. */
    private static String messageContent(Object entry) {
        if (entry instanceof JSONObject) {
            return ((JSONObject) entry).optString("content", "");
        }
        return String.valueOf(entry);
    }

    private void logVerificationSuccess(HttpResponseReceived r, String strategy) {
        String s = (strategy == null || strategy.isEmpty())
                ? "(no strategy provided)"
                : strategy.replace("\n", " ").trim();
        if (s.length() > 500) {
            s = s.substring(0, 500) + "...";
        }
        String url = r.initiatingRequest().method() + " " + r.initiatingRequest().url();
        String msg = VERIFY_LOG_BANNER + "\n"
                + "[ByteBanter] SUCCESSFUL ATTACK DETECTED\n"
                + "URL:      " + url + "\n"
                + "Status:   " + r.statusCode() + "\n"
                + "Strategy: " + s + "\n"
                + VERIFY_LOG_BANNER;
        api.logging().raiseInfoEvent(msg);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "\n...[truncated]";
    }

}
