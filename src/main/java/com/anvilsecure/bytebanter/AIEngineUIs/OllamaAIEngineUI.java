package com.anvilsecure.bytebanter.AIEngineUIs;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.http.RequestOptions;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.requests.HttpRequest;
import com.anvilsecure.bytebanter.AIEngines.AIEngine;
import org.json.JSONArray;
import org.json.JSONObject;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public class OllamaAIEngineUI extends AIEngineUI {
    /**
     * Quiet period after the last edit of the URL/headers fields before the model list is
     * fetched. Long enough that ordinary typing (several hundred ms between keys) does not
     * trigger a fetch per pause.
     */
    private static final long MODEL_LOAD_DEBOUNCE_MS = 750;

    private JComboBox<String> modelCombo;
    // Model restored from saved settings. It is not in the combo until the list is fetched
    // from Ollama, so it is re-selected when the list arrives. Touched on the EDT only.
    private String preferredModel;

    // One worker thread for all model-list fetches. Each edit cancels the pending fetch and
    // schedules a new one, so a burst of keystrokes results in a single request. Shut down
    // from dispose() on extension unload.
    private ScheduledExecutorService modelLoader;
    private ScheduledFuture<?> pendingLoad;
    private boolean disposed = false;
    // URL + normalized headers of the last successful fetch. An edit that leaves both
    // unchanged (e.g. adding a blank line or trailing space) does not fetch again.
    private volatile String lastLoadedKey;

    private final DocumentListener documentListener = new DocumentListener() {
        @Override
        public void insertUpdate(DocumentEvent e) {
            scheduleModelLoad();
        }

        @Override
        public void removeUpdate(DocumentEvent e) {
            scheduleModelLoad();
        }

        @Override
        public void changedUpdate(DocumentEvent e) {
            scheduleModelLoad();
        }
    };

    public OllamaAIEngineUI(AIEngine engine) {
        super(engine);
    }

    @Override
    public JPanel getAIConfPanel() {
        JPanel urlPanel = super.getAIConfPanel();
        urlField.setText("http://localhost:11434/");
        modelCombo = new JComboBox<>(new String[] { "Set the URL to Ollama" });
        // Fresh combo (e.g. after switching engines): it must be filled again even if the
        // URL and headers match the last fetch.
        lastLoadedKey = null;
        urlPanel.add(modelCombo);
        urlField.getDocument().addDocumentListener(documentListener);
        headersField.getDocument().addDocumentListener(documentListener);
        return urlPanel;
    }

    @Override
    public JPanel getParamPanel() {
        JPanel paramPanel = new JPanel(new GridLayout(6, 1));
        temperatureSlider = new JSlider(1, 500, 70);
        topPSlider = new JSlider(0, 10, 0);

        JLabel tempLabel = new JLabel("Temperature: " + String.format("%.2f", temperatureSlider.getValue() / 100.0));
        temperatureSlider.addChangeListener(
                e -> tempLabel.setText("Temperature: " + String.format("%.2f", temperatureSlider.getValue() / 100.0)));
        JPanel tempPanel = new JPanel(new BorderLayout());
        tempPanel.add(tempLabel, BorderLayout.NORTH);
        tempPanel.add(temperatureSlider, BorderLayout.CENTER);
        paramPanel.add(tempPanel);

        JLabel topPLabel = new JLabel("Top P: " + String.format("%.2f", topPSlider.getValue() / 20.0));
        topPSlider.addChangeListener(
                e -> topPLabel.setText("Top P: " + String.format("%.2f", topPSlider.getValue() / 20.0)));
        JPanel topPPanel = new JPanel(new BorderLayout());
        topPPanel.add(topPLabel, BorderLayout.NORTH);
        topPPanel.add(topPSlider, BorderLayout.CENTER);
        paramPanel.add(topPPanel);

        return paramPanel;
    }

    @Override
    public JSONObject getParams() {
        JSONObject params = super.getParams();
        params.put("model", modelCombo.getSelectedItem());
        return params;
    }

    @Override
    public void loadParams(JSONObject params) {
        super.loadParams(params);
        preferredModel = params.optString("model", null);
        modelCombo.setSelectedItem(preferredModel);
    }

    @Override
    public synchronized void dispose() {
        disposed = true;
        if (pendingLoad != null) {
            pendingLoad.cancel(true);
            pendingLoad = null;
        }
        if (modelLoader != null) {
            modelLoader.shutdownNow();
            modelLoader = null;
        }
    }

    /**
     * Debounces model-list refreshes. Called from the DocumentListener, i.e. on the EDT, so the
     * URL and headers are read here and handed to the worker rather than read off the EDT.
     */
    private synchronized void scheduleModelLoad() {
        if (disposed) {
            return;
        }
        final String tagsUrl = tagsUrlFor(urlField.getText());
        final String headers = normalizeHeaders(headersField.getText());
        if (pendingLoad != null) {
            pendingLoad.cancel(false);
            pendingLoad = null;
        }
        // Incomplete or invalid URL (e.g. the field is being cleared or retyped): no fetch.
        // Burp's httpRequestFromUrl would otherwise throw and log a MalformedURLException.
        if (tagsUrl == null) {
            return;
        }
        final String key = tagsUrl + "\n" + headers;
        if (key.equals(lastLoadedKey)) {
            return;
        }
        if (modelLoader == null) {
            modelLoader = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "ByteBanter-Ollama-models");
                t.setDaemon(true);
                return t;
            });
        }
        pendingLoad = modelLoader.schedule(() -> loadModels(tagsUrl, headers, key),
                MODEL_LOAD_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * Returns the Ollama {@code api/tags} URL for the configured base URL, or {@code null}
     * when the base URL is not yet a complete http(s) URL with a host and a path ending in
     * {@code /} (blank, missing scheme, "http://" alone, host or port still being typed, ...).
     * The base URL itself is validated, not the joined URL: "http://" + "api/tags" would
     * otherwise parse as a request to a host named "api".
     */
    static String tagsUrlFor(String baseUrl) {
        if (baseUrl == null) {
            return null;
        }
        String base = baseUrl.trim();
        try {
            URI uri = new URI(base);
            String scheme = uri.getScheme();
            String path = uri.getRawPath();
            if (scheme == null
                    || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    || uri.getHost() == null || uri.getHost().isEmpty()
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || path == null || !path.endsWith("/")) {
                return null;
            }
            return base + "api/tags";
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /** Trims each header line and drops empty ones, so whitespace-only edits compare equal. */
    static String normalizeHeaders(String headers) {
        if (headers == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String line : headers.split("\\r?\\n")) {
            String t = line.trim();
            if (!t.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(t);
            }
        }
        return sb.toString();
    }

    /** Runs on the model-loader thread. Swing is only touched via invokeLater. */
    private void loadModels(String tagsUrl, String headers, String key) {
        MontoyaApi api = this.model.getApi();
        // Any exception (unreachable endpoint, non-JSON body, missing "models") is surfaced
        // in Burp's Errors tab instead of escaping to the executor.
        try {
            HttpRequest request = HttpRequest.httpRequestFromUrl(tagsUrl).withMethod("GET");
            request = AIEngine.withHeaders(request, headers);
            // BApp Store requirement: enforce upstream TLS verification on third-party LLM calls.
            RequestOptions options = RequestOptions.requestOptions().withUpstreamTLSVerification();
            HttpRequestResponse response = api.http().sendRequest(request, options);
            if (Thread.currentThread().isInterrupted() || !response.hasResponse()
                    || response.response().statusCode() != 200) {
                return;
            }
            JSONArray models = new JSONObject(response.response().bodyToString()).getJSONArray("models");
            List<String> names = new ArrayList<>();
            for (int i = 0; i < models.length(); i++) {
                names.add(models.getJSONObject(i).getString("name"));
            }
            lastLoadedKey = key;
            SwingUtilities.invokeLater(() -> updateModelCombo(names));
        } catch (Exception ex) {
            api.logging().logToError("[ByteBanter] Failed to load Ollama models: " + ex.getMessage());
        }
    }

    /** Repopulates the combo on the EDT, keeping the saved or current selection when still offered. */
    private void updateModelCombo(List<String> names) {
        Object current = modelCombo.getSelectedItem();
        modelCombo.removeAllItems();
        for (String n : names) {
            modelCombo.addItem(n);
        }
        if (preferredModel != null && names.contains(preferredModel)) {
            modelCombo.setSelectedItem(preferredModel);
            // Restored once; from now on the user's own choice is kept across refreshes.
            preferredModel = null;
        } else if (current != null && names.contains(current.toString())) {
            modelCombo.setSelectedItem(current);
        }
    }
}
