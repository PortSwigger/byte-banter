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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public class OllamaAIEngineUI extends AIEngineUI {
    /** Quiet period after the last edit of the URL/headers fields before the model list is fetched. */
    private static final long MODEL_LOAD_DEBOUNCE_MS = 400;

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
        final String url = urlField.getText();
        final String headers = headersField.getText();
        if (modelLoader == null) {
            modelLoader = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "ByteBanter-Ollama-models");
                t.setDaemon(true);
                return t;
            });
        }
        if (pendingLoad != null) {
            pendingLoad.cancel(false);
        }
        pendingLoad = modelLoader.schedule(() -> loadModels(url, headers),
                MODEL_LOAD_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
    }

    /** Runs on the model-loader thread. Swing is only touched via invokeLater. */
    private void loadModels(String baseUrl, String headers) {
        MontoyaApi api = this.model.getApi();
        // Any exception (unreachable endpoint, non-JSON body, missing "models") is surfaced
        // in Burp's Errors tab instead of escaping to the executor.
        try {
            HttpRequest request = HttpRequest.httpRequestFromUrl(baseUrl + "api/tags").withMethod("GET");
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
