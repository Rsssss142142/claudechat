package com.claudechat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

import javax.sound.sampled.*;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;

/**
 * Hold-to-talk. While the key is held, records your microphone (16 kHz mono WAV in memory).
 * On release, the audio is sent to OpenAI's speech-to-text API, and the text is then passed
 * to /ask exactly as if you had typed it. Audio is only recorded while the key is held.
 */
final class VoiceInput {
    private static final AudioFormat FORMAT = new AudioFormat(16000f, 16, 1, true, false);
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final int MAX_MS = 30_000;
    private static final int MIN_BYTES = 16000; // ~0.5 s of audio

    private static volatile boolean recording = false;
    private static TargetDataLine line;
    private static ByteArrayOutputStream pcm;
    private static Thread thread;
    private static long startMs;

    private VoiceInput() {}

    static void tick(Minecraft mc, KeyMapping key) {
        if (mc.player == null) return;
        boolean down = key.isDown();
        if (down && !recording) start();
        else if (!down && recording) stopAndSend();
    }

    private static void start() {
        try {
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, FORMAT);
            if (!AudioSystem.isLineSupported(info)) {
                ClaudeChatClient.show("No microphone found (or access is blocked by your OS).", ChatFormatting.RED);
                return;
            }
            line = (TargetDataLine) AudioSystem.getLine(info);
            line.open(FORMAT);
            line.start();
            pcm = new ByteArrayOutputStream();
            startMs = System.currentTimeMillis();
            recording = true;
            ClaudeChatClient.show("Listening... release the key to send.", ChatFormatting.GREEN);

            final TargetDataLine l = line;
            final ByteArrayOutputStream out = pcm;
            thread = new Thread(() -> {
                byte[] buf = new byte[4096];
                while (recording && System.currentTimeMillis() - startMs < MAX_MS) {
                    int n = l.read(buf, 0, buf.length);
                    if (n > 0) synchronized (out) { out.write(buf, 0, n); }
                }
            }, "claudechat-mic");
            thread.setDaemon(true);
            thread.start();
        } catch (Exception e) {
            recording = false;
            ClaudeChatClient.show("Microphone error: " + e.getMessage(), ChatFormatting.RED);
        }
    }

    private static void stopAndSend() {
        recording = false;
        byte[] data;
        try {
            line.stop();
            thread.join(500);
            line.close();
        } catch (Exception ignored) {}
        synchronized (pcm) { data = pcm.toByteArray(); }

        if (data.length < MIN_BYTES) {
            ClaudeChatClient.show("Too short. Hold the key while you talk.", ChatFormatting.GRAY);
            return;
        }
        String key = ClaudeChatClient.str("openaiApiKey", "");
        if (key.isBlank() || key.startsWith("PASTE_")) {
            ClaudeChatClient.show("Set openaiApiKey in config/claudechat.json for voice input.", ChatFormatting.RED);
            return;
        }
        String model = ClaudeChatClient.str("transcribeModel", "whisper-1");
        String lang = ClaudeChatClient.str("voiceLanguage", "en");

        ClaudeChatClient.show("Transcribing...", ChatFormatting.GRAY);
        CompletableFuture.supplyAsync(() -> {
            try {
                return transcribe(toWav(data), key, model, lang);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }).thenAccept(text -> {
            if (text == null || text.isBlank()) {
                ClaudeChatClient.show("Didn't catch that.", ChatFormatting.GRAY);
                return;
            }
            ClaudeChatClient.show("You: " + text, ChatFormatting.YELLOW);
            // ask() reads the game state, so it must run on the client thread
            Minecraft.getInstance().execute(() -> ClaudeChatClient.ask(text));
        }).exceptionally(e -> {
            ClaudeChatClient.show("Transcription failed: " + e.getMessage(), ChatFormatting.RED);
            return null;
        });
    }

    private static byte[] toWav(byte[] pcmData) throws Exception {
        AudioInputStream ais = new AudioInputStream(
            new ByteArrayInputStream(pcmData), FORMAT, pcmData.length / FORMAT.getFrameSize());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        AudioSystem.write(ais, AudioFileFormat.Type.WAVE, out);
        return out.toByteArray();
    }

    private static void field(ByteArrayOutputStream b, String boundary, String name, String value) throws Exception {
        b.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
            + value + "\r\n").getBytes(StandardCharsets.UTF_8));
    }

    private static String transcribe(byte[] wav, String apiKey, String model, String lang) throws Exception {
        String boundary = "----claudechat" + System.nanoTime();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        field(body, boundary, "model", model);
        if (!lang.isBlank()) field(body, boundary, "language", lang);
        field(body, boundary, "prompt", "Minecraft, DonutSMP, spawner, auction house, totem, elytra, shards, /orders");
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n"
            + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(wav);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/audio/transcriptions"))
            .header("Authorization", "Bearer " + apiKey)
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
            .build();
        HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        JsonObject json = JsonParser.parseString(res.body()).getAsJsonObject();
        if (res.statusCode() != 200) {
            String err = json.has("error") ? json.getAsJsonObject("error").get("message").getAsString() : res.body();
            throw new RuntimeException(err);
        }
        return json.get("text").getAsString().trim();
    }
}
