package ir.chesselo;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.command.CommandSource;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

public class ChessElo implements ModInitializer {
    static class Player {
        String name;
        int rating = 1200, wins, losses, draws;

        Player(String name) { this.name = name; }

        Player copy() {
            Player p = new Player(name);
            p.rating = rating; p.wins = wins; p.losses = losses; p.draws = draws;
            return p;
        }

        String line() {
            return name + ": " + rating + "  (W " + wins + " / L " + losses + " / D " + draws + ")";
        }
    }

    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("chesselo.json");
    private Map<String, Player> players = new TreeMap<>();
    private Map<String, Player> beforeLast; // for /elo undo

    @Override
    public void onInitialize() {
        load();
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) -> dispatcher.register(
            literal("elo")
                .executes(c -> show(c, c.getSource().getPlayerOrThrow().getGameProfile().getName()))
                .then(literal("show").then(playerArg("player")
                    .executes(c -> show(c, StringArgumentType.getString(c, "player")))))
                .then(literal("top").executes(this::top))
                .then(literal("result").requires(s -> s.hasPermissionLevel(2))
                    .then(playerArg("white").then(playerArg("black")
                        .then(literal("white").executes(c -> result(c, 1.0)))
                        .then(literal("black").executes(c -> result(c, 0.0)))
                        .then(literal("draw").executes(c -> result(c, 0.5))))))
                .then(literal("undo").requires(s -> s.hasPermissionLevel(2)).executes(this::undo))
        ));
    }

    private RequiredArgumentBuilder<ServerCommandSource, String> playerArg(String id) {
        return argument(id, StringArgumentType.word())
            .suggests((c, b) -> CommandSource.suggestMatching(c.getSource().getServer().getPlayerNames(), b));
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    private static void reply(CommandContext<ServerCommandSource> c, String message) {
        c.getSource().sendFeedback(Text.literal(message), false);
    }

    private int show(CommandContext<ServerCommandSource> c, String name) throws CommandSyntaxException {
        Player p = players.get(key(name));
        reply(c, p == null ? name + " has no rated games yet." : p.line());
        return 1;
    }

    private int top(CommandContext<ServerCommandSource> c) {
        List<Player> list = new ArrayList<>(players.values());
        list.sort(Comparator.comparingInt((Player p) -> p.rating).reversed());
        reply(c, list.isEmpty() ? "No rated games yet." : "--- Chess Top 10 ---");
        for (int i = 0; i < Math.min(10, list.size()); i++) reply(c, (i + 1) + ". " + list.get(i).line());
        return 1;
    }

    private int result(CommandContext<ServerCommandSource> c, double score) {
        String whiteName = StringArgumentType.getString(c, "white");
        String blackName = StringArgumentType.getString(c, "black");
        if (key(whiteName).equals(key(blackName))) {
            c.getSource().sendError(Text.literal("White and black must be different players."));
            return 0;
        }
        Map<String, Player> snapshot = new TreeMap<>();
        players.forEach((k, p) -> snapshot.put(k, p.copy()));

        Player white = players.computeIfAbsent(key(whiteName), k -> new Player(whiteName));
        Player black = players.computeIfAbsent(key(blackName), k -> new Player(blackName));
        int delta = EloMath.change(white.rating, black.rating, score);
        white.rating += delta;
        black.rating -= delta;
        if (score == 1.0) { white.wins++; black.losses++; }
        else if (score == 0.0) { black.wins++; white.losses++; }
        else { white.draws++; black.draws++; }

        beforeLast = snapshot;
        save(c);
        String message = String.format("[Chess] %s %d (%+d) vs %s %d (%+d)",
            white.name, white.rating, delta, black.name, black.rating, -delta);
        c.getSource().getServer().getPlayerManager().broadcast(Text.literal(message), false);
        return 1;
    }

    private int undo(CommandContext<ServerCommandSource> c) {
        if (beforeLast == null) {
            c.getSource().sendError(Text.literal("Nothing to undo."));
            return 0;
        }
        players = beforeLast;
        beforeLast = null;
        save(c);
        reply(c, "Last result removed.");
        return 1;
    }

    private void load() {
        if (!Files.exists(file)) return;
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            Map<String, Player> data = gson.fromJson(json, new TypeToken<TreeMap<String, Player>>() {}.getType());
            if (data != null) players = data;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + file, e);
        }
    }

    private void save(CommandContext<ServerCommandSource> c) {
        try {
            Path temp = file.resolveSibling("chesselo.json.tmp");
            Files.writeString(temp, gson.toJson(players), StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            c.getSource().sendError(Text.literal("Could not save ratings: " + e.getMessage()));
        }
    }
}
