package com.claudechat;

import com.google.gson.*;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Minecraft 26.3, Fabric, client-side only (Mojang names, no remapping).
 * /ask <msg> sends your question plus a snapshot of what your client can currently see
 * (sidebar, open menu, inventory, recent chat) to Claude and prints the answer in your own chat.
 * Nothing is ever sent to the Minecraft server.
 *
 * Commands: /ask <msg>   /askclear   /askcontext (preview what gets sent)
 */
public class ClaudeChatClient implements ClientModInitializer {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Path CONFIG = FabricLoader.getInstance().getConfigDir().resolve("claudechat.json");
    private static final List<JsonObject> history = new ArrayList<>();
    private static final Deque<String> recentChat = new ArrayDeque<>();
    private static final int MAX_CONTEXT_CHARS = 7000;

    static JsonObject config;
    private static KeyMapping talkKey;

    @Override
    public void onInitializeClient() {
        loadConfig();

        // Hold-to-talk key (default V, rebindable in Options > Controls > Key Binds)
        KeyMapping.Category category = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath("claudechat", "voice"));
        talkKey = KeyMappingHelper.registerKeyMapping(
            new KeyMapping("key.claudechat.talk", InputConstants.Type.KEYSYM, InputConstants.KEY_V, category));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> VoiceInput.tick(mc, talkKey));

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay) remember(message.getString());
        });
        ClientReceiveMessageEvents.CHAT.register((message, signed, sender, params, time) ->
            remember(message.getString()));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) -> {
            dispatcher.register(ClientCommands.literal("ask")
                .then(ClientCommands.argument("message", StringArgumentType.greedyString())
                    .executes(ctx -> {
                        ask(StringArgumentType.getString(ctx, "message"));
                        return 1;
                    })));
            dispatcher.register(ClientCommands.literal("askclear").executes(ctx -> {
                history.clear();
                show("Conversation cleared.", ChatFormatting.GRAY);
                return 1;
            }));
            dispatcher.register(ClientCommands.literal("askcontext").executes(ctx -> {
                String s = snapshot();
                show(s.isBlank() ? "(nothing to send)" : s, ChatFormatting.GRAY);
                return 1;
            }));
        });
    }

    private static void remember(String line) {
        if (line == null || line.isBlank()) return;
        synchronized (recentChat) {
            recentChat.addLast(line.trim());
            while (recentChat.size() > 30) recentChat.removeFirst();
        }
    }

    static String str(String key, String def) {
        return config != null && config.has(key) ? config.get(key).getAsString() : def;
    }

    private static boolean flag(String key, boolean def) {
        return config.has(key) ? config.get(key).getAsBoolean() : def;
    }

    private static void loadConfig() {
        try {
            if (!Files.exists(CONFIG)) {
                JsonObject d = new JsonObject();
                d.addProperty("apiKey", "PASTE_YOUR_ANTHROPIC_API_KEY_HERE");
                d.addProperty("model", "claude-sonnet-5-5");
                d.addProperty("maxTokens", 400);
                d.addProperty("includeContext", true);
                d.addProperty("includeChat", true);
                d.addProperty("openaiApiKey", "PASTE_YOUR_OPENAI_API_KEY_HERE");
                d.addProperty("transcribeModel", "whisper-1");
                d.addProperty("voiceLanguage", "en");
                d.addProperty("systemPrompt",
                    "You are a helpful assistant answering inside Minecraft chat on DonutSMP. Keep answers short (under 700 characters) and plain text, no markdown.");
                Files.writeString(CONFIG, GSON.toJson(d));
            }
            config = JsonParser.parseString(Files.readString(CONFIG)).getAsJsonObject();
        } catch (Exception e) {
            config = new JsonObject();
        }
    }

    /** Text snapshot of what the client can currently see. Must run on the client thread. */
    private static String snapshot() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return "";
        StringBuilder sb = new StringBuilder();

        // Sidebar scoreboard (where servers usually show money/stats)
        Scoreboard board = mc.level.getScoreboard();
        Objective obj = board.getDisplayObjective(DisplaySlot.SIDEBAR);
        if (obj != null) {
            sb.append("SIDEBAR (").append(obj.getDisplayName().getString()).append("):\n");
            board.listPlayerScores(obj).stream()
                .filter(e -> !e.isHidden())
                .sorted(Comparator.comparingInt(PlayerScoreEntry::value).reversed())
                .forEach(e -> {
                    PlayerTeam team = board.getPlayersTeam(e.owner());
                    String line = PlayerTeam.formatNameForTeam(team, Component.literal(e.owner())).getString().trim();
                    if (!line.isEmpty()) sb.append("  ").append(line).append('\n');
                });
        }

        // Open menu (auction house, /orders, shops...) with item names and lore (prices live in lore)
        Inventory inv = mc.player.getInventory();
        if (mc.screen instanceof AbstractContainerScreen<?> screen) {
            sb.append("OPEN MENU: ").append(screen.getTitle().getString()).append('\n');
            List<Slot> slots = screen.getMenu().slots;
            int shown = 0;
            for (int i = 0; i < slots.size(); i++) {
                Slot slot = slots.get(i);
                if (slot.container == inv) continue;
                ItemStack s = slot.getItem();
                if (s.isEmpty()) continue;
                if (++shown > 54) break;
                sb.append("  slot ").append(i).append(": ")
                  .append(s.getCount()).append("x ").append(s.getHoverName().getString());
                ItemLore lore = s.get(DataComponents.LORE);
                if (lore != null) {
                    for (Component l : lore.lines()) {
                        String ls = l.getString().trim();
                        if (!ls.isEmpty()) sb.append(" | ").append(ls);
                    }
                }
                sb.append('\n');
            }
        }

        // Your inventory
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty()) items.append("  ").append(s.getCount()).append("x ").append(s.getHoverName().getString()).append('\n');
        }
        if (items.length() > 0) sb.append("INVENTORY:\n").append(items);

        // Recent chat / system messages (e.g. output of /bal)
        if (flag("includeChat", true)) {
            synchronized (recentChat) {
                if (!recentChat.isEmpty()) {
                    sb.append("RECENT CHAT:\n");
                    for (String l : recentChat) sb.append("  ").append(l).append('\n');
                }
            }
        }

        String out = sb.toString();
        return out.length() > MAX_CONTEXT_CHARS ? out.substring(0, MAX_CONTEXT_CHARS) + "\n...(truncated)" : out;
    }

    static void ask(String message) {
        loadConfig(); // re-read so you can edit the key without restarting
        String key = config.has("apiKey") ? config.get("apiKey").getAsString() : "";
        if (key.isBlank() || key.startsWith("PASTE_")) {
            show("Set your API key in config/claudechat.json first.", ChatFormatting.RED);
            return;
        }

        String ctx = flag("includeContext", true) ? snapshot() : "";

        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", message);
        history.add(user);
        while (history.size() > 20) history.remove(0);
        while (!history.isEmpty() && !history.get(0).get("role").getAsString().equals("user")) history.remove(0);

        // Only the newest message carries the snapshot; older turns stay plain to save tokens.
        JsonArray msgs = new JsonArray();
        for (int i = 0; i < history.size(); i++) {
            JsonObject m = history.get(i);
            if (i == history.size() - 1 && !ctx.isBlank()) {
                JsonObject copy = new JsonObject();
                copy.addProperty("role", "user");
                copy.addProperty("content",
                    "[GAME SNAPSHOT: text my Minecraft client can currently see. Use only this for facts about my money, "
                    + "prices and items. If something isn't here, say you can't see it and tell me what to open or run "
                    + "(e.g. open the auction house, run /bal). Never invent prices.]\n"
                    + ctx + "\n[MY QUESTION]\n" + message);
                msgs.add(copy);
            } else {
                msgs.add(m);
            }
        }

        JsonObject body = new JsonObject();
        body.addProperty("model", config.get("model").getAsString());
        body.addProperty("max_tokens", config.get("maxTokens").getAsInt());
        body.addProperty("system", config.get("systemPrompt").getAsString());
        body.add("messages", msgs);

        HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.anthropic.com/v1/messages"))
            .header("content-type", "application/json")
            .header("x-api-key", key)
            .header("anthropic-version", "2023-06-01")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build();

        show("Thinking...", ChatFormatting.GRAY);
        HTTP.sendAsync(req, HttpResponse.BodyHandlers.ofString()).thenAccept(res -> {
            try {
                JsonObject json = JsonParser.parseString(res.body()).getAsJsonObject();
                if (res.statusCode() != 200) {
                    history.remove(history.size() - 1);
                    String err = json.has("error") ? json.getAsJsonObject("error").get("message").getAsString() : res.body();
                    show("API error: " + err, ChatFormatting.RED);
                    return;
                }
                String text = json.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
                JsonObject a = new JsonObject();
                a.addProperty("role", "assistant");
                a.addProperty("content", text);
                history.add(a);
                show("[Claude] " + text, ChatFormatting.AQUA);
            } catch (Exception e) {
                show("Failed to read response: " + e.getMessage(), ChatFormatting.RED);
            }
        }).exceptionally(e -> {
            history.remove(history.size() - 1);
            show("Request failed: " + e.getMessage(), ChatFormatting.RED);
            return null;
        });
    }

    static void show(String msg, ChatFormatting color) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) mc.player.displayClientMessage(Component.literal(msg).withStyle(color), false);
        });
    }
}
