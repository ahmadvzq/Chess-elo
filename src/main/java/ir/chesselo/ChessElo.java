package ir.chesselo;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.command.CommandSource;
import net.minecraft.entity.Entity;
import net.minecraft.entity.decoration.ArmorStandEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.packet.s2c.play.ScoreboardDisplayS2CPacket;
import net.minecraft.scoreboard.AbstractTeam;
import net.minecraft.network.packet.s2c.play.ScoreboardObjectiveUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.ScoreboardPlayerUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.SubtitleS2CPacket;
import net.minecraft.network.packet.s2c.play.TitleFadeS2CPacket;
import net.minecraft.network.packet.s2c.play.TitleS2CPacket;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.scoreboard.ScoreboardCriterion;
import net.minecraft.scoreboard.ScoreboardObjective;
import net.minecraft.scoreboard.ServerScoreboard;
import net.minecraft.scoreboard.Team;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.stat.Stats;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

public class ChessElo implements ModInitializer {
    static class Player {
        String name;
        int rating = 1200, wins, losses, draws;

        Player(String name) { this.name = name; }

        MutableText line(Formatting nameColor) {
            return text(name, nameColor, Formatting.BOLD)
                .append(text("  " + rating, Formatting.YELLOW, Formatting.BOLD))
                .append(text("  W " + wins, Formatting.GREEN))
                .append(text("  L " + losses, Formatting.RED))
                .append(text("  D " + draws, Formatting.GRAY));
        }
    }

    /** One rated game, as stored in the history file. score: 1 = white won, 0 = black won, 0.5 = draw. */
    static class Game {
        long time;
        String white, black;
        double score;
        int delta; // rating change for white

        String winnerText() {
            return score == 1.0 ? white + " won" : score == 0.0 ? black + " won" : "draw";
        }
    }

    private static final DateTimeFormatter DATE =
        DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.of("Asia/Tehran"));
    private final Path historyFile = FabricLoader.getInstance().getConfigDir().resolve("chesselo-history.json");
    private List<Game> history = new ArrayList<>();
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("chesselo.json");
    private Map<String, Player> players = new TreeMap<>();

    // sidebar: lines currently shown to each player, and players who hid it
    private final Map<UUID, List<String>> shown = new HashMap<>();
    private final Set<UUID> hidden = new HashSet<>();
    private final ScoreboardObjective board = new ScoreboardObjective(new Scoreboard(), "chesselo_side",
        ScoreboardCriterion.DUMMY, Text.literal("\u265a CHESS CLUB \u2654").formatted(Formatting.GOLD, Formatting.BOLD),
        ScoreboardCriterion.RenderType.INTEGER);
    private int ticks;

    // hall of fame: floating text made of invisible armor stands
    private static final String WALL_TAG = "chesselo_wall";
    private static final int WALL_LINES = 11; // title + top 10
    private final Set<ArmorStandEntity> wall = new HashSet<>();

    @Override
    public void onInitialize() {
        load();
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticks % 20 != 0) return;
            server.getPlayerManager().getPlayerList().forEach(this::updateBoard);
            updateWall(server);
        });
        ServerEntityEvents.ENTITY_LOAD.register((entity, world) -> {
            if (entity instanceof ArmorStandEntity stand && stand.getScoreboardTags().contains(WALL_TAG)) {
                wall.add(stand);
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> shown.remove(handler.player.getUuid()));
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) -> dispatcher.register(
            literal("elo")
                .executes(c -> show(c, c.getSource().getPlayerOrThrow().getGameProfile().getName()))
                .then(literal("show").then(playerArg("player")
                    .executes(c -> show(c, StringArgumentType.getString(c, "player")))))
                .then(literal("top").executes(this::top))
                .then(literal("board").executes(this::toggleBoard))
                .then(literal("wall").requires(s -> s.hasPermissionLevel(2))
                    .executes(this::placeWall)
                    .then(literal("remove").executes(this::removeWall)))
                .then(literal("result").requires(s -> s.hasPermissionLevel(2))
                    .then(playerArg("white").then(playerArg("black")
                        .then(literal("white").executes(c -> result(c, 1.0)))
                        .then(literal("black").executes(c -> result(c, 0.0)))
                        .then(literal("draw").executes(c -> result(c, 0.5))))))
                .then(literal("undo").requires(s -> s.hasPermissionLevel(2)).executes(this::undo))
                .then(literal("history")
                    .executes(c -> showHistory(c, c.getSource().getPlayerOrThrow().getGameProfile().getName()))
                    .then(playerArg("player")
                        .executes(c -> showHistory(c, StringArgumentType.getString(c, "player")))))
                .then(literal("set").requires(s -> s.hasPermissionLevel(2))
                    .then(playerArg("player").then(argument("rating", IntegerArgumentType.integer(100, 4000))
                        .executes(this::setRating))))
                .then(literal("reset").requires(s -> s.hasPermissionLevel(2))
                    .executes(this::resetWarning)
                    .then(literal("confirm").executes(this::reset)))
        ));
    }

    private RequiredArgumentBuilder<ServerCommandSource, String> playerArg(String id) {
        return argument(id, StringArgumentType.word())
            .suggests((c, b) -> CommandSource.suggestMatching(c.getSource().getServer().getPlayerNames(), b));
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    private static MutableText text(String message, Formatting... style) {
        return Text.literal(message).formatted(style);
    }

    private static void reply(CommandContext<ServerCommandSource> c, Text message) {
        c.getSource().sendFeedback(message, false);
    }

    /** One side of a result message: score 1 = won, 0 = lost, 0.5 = draw. */
    private static MutableText side(Player p, int delta, double score) {
        Formatting color = score == 1.0 ? Formatting.GREEN : score == 0.0 ? Formatting.RED : Formatting.GRAY;
        String label = score == 1.0 ? "WIN " : score == 0.0 ? "LOSE " : "DRAW ";
        String change = delta > 0 ? "+" + delta : String.valueOf(delta);
        return text(label + p.name + " " + p.rating + " (" + change + ")", color, Formatting.BOLD);
    }

    private int show(CommandContext<ServerCommandSource> c, String name) throws CommandSyntaxException {
        Player p = players.get(key(name));
        reply(c, p == null ? text(name + " has no rated games yet.", Formatting.GRAY) : p.line(Formatting.AQUA));
        return 1;
    }

    private int top(CommandContext<ServerCommandSource> c) {
        List<Player> list = new ArrayList<>(players.values());
        list.sort(Comparator.comparingInt((Player p) -> p.rating).reversed());
        if (list.isEmpty()) {
            reply(c, text("No rated games yet.", Formatting.GRAY));
            return 1;
        }
        reply(c, text("★ ♔ CHESS TOP 10 ♚ ★", Formatting.GOLD, Formatting.BOLD));
        Formatting[] podium = {Formatting.GOLD, Formatting.AQUA, Formatting.LIGHT_PURPLE};
        for (int i = 0; i < Math.min(10, list.size()); i++) {
            Formatting color = i < 3 ? podium[i] : Formatting.WHITE;
            reply(c, text("#" + (i + 1) + " ", color, Formatting.BOLD).append(list.get(i).line(color)));
        }
        return 1;
    }

    private List<String> boardLines(ServerPlayerEntity player) {
        String name = player.getGameProfile().getName();
        Player p = players.get(key(name));
        int rating = p == null ? 1200 : p.rating;
        String rank = p == null ? "-" : "#" + (1 + players.values().stream().filter(o -> o.rating > p.rating).count());
        int seconds = player.getStatHandler().getStat(Stats.CUSTOM.getOrCreateStat(Stats.PLAY_TIME)) / 20;
        String time = seconds / 3600 + "h " + seconds % 3600 / 60 + "m";

        // every line must be different, so the blank ones use different color codes (15 lines max)
        return List.of(
            "\u00a78\u00a7m------------------",
            "\u00a7e\u00a7lName:",
            " \u00a7f\u00a7l" + name,
            "\u00a71",
            "\u00a7d\u00a7lRank:",
            " " + title(player.getScoreboardTeam()),
            "\u00a72",
            "\u00a7b\u00a7lElo: \u00a7a\u00a7l" + rating + " \u00a77(" + rank + ")",
            "\u00a7a\u00a7lW " + (p == null ? 0 : p.wins) + "  \u00a7c\u00a7lL " + (p == null ? 0 : p.losses)
                + "  \u00a77\u00a7lD " + (p == null ? 0 : p.draws),
            "\u00a73",
            "\u00a76\u00a7lPlay Time:",
            " \u00a7f" + time,
            "\u00a78\u00a7m------------------\u00a7r");
    }

    /**
     * The rank comes from the player's vanilla /team. GM, IM, FM, CM or VIP may appear anywhere
     * as a separate word in the team's id, display name or prefix.
     */
    private static String title(AbstractTeam team) {
        if (team == null) return "\u00a77Player";
        String names = team.getName();
        if (team instanceof Team t) {
            names += " " + t.getDisplayName().getString() + " " + t.getPrefix().getString();
        }
        List<String> words = List.of(names.replaceAll("\u00a7.", " ").toUpperCase(Locale.ROOT).split("[^A-Z]+"));
        if (words.contains("GM")) return "\u00a76\u00a7l\u265a GM";   // gold
        if (words.contains("IM")) return "\u00a7a\u00a7l\u265b IM";   // bright green
        if (words.contains("FM")) return "\u00a79\u00a7l\u265c FM";   // blue
        if (words.contains("CM")) return "\u00a7c\u00a7l\u265d CM";   // red
        if (words.contains("VIP")) return "\u00a7b\u00a7l\u2666 VIP"; // diamond aqua
        return "\u00a7f\u00a7l" + team.getName();
    }

    private void updateBoard(ServerPlayerEntity player) {
        UUID id = player.getUuid();
        if (hidden.contains(id)) return;
        List<String> lines = boardLines(player);
        List<String> old = shown.get(id);
        if (lines.equals(old)) return;
        if (old == null) {
            player.networkHandler.sendPacket(new ScoreboardObjectiveUpdateS2CPacket(board, 0));
            player.networkHandler.sendPacket(new ScoreboardDisplayS2CPacket(1, board)); // 1 = sidebar
        } else {
            for (String line : old) {
                player.networkHandler.sendPacket(new ScoreboardPlayerUpdateS2CPacket(
                    ServerScoreboard.UpdateMode.REMOVE, board.getName(), line, 0));
            }
        }
        for (int i = 0; i < lines.size(); i++) {
            player.networkHandler.sendPacket(new ScoreboardPlayerUpdateS2CPacket(
                ServerScoreboard.UpdateMode.CHANGE, board.getName(), lines.get(i), lines.size() - i));
        }
        shown.put(id, lines);
    }

    private int toggleBoard(CommandContext<ServerCommandSource> c) throws CommandSyntaxException {
        ServerPlayerEntity player = c.getSource().getPlayerOrThrow();
        UUID id = player.getUuid();
        if (hidden.remove(id)) {
            updateBoard(player);
            reply(c, text("Board shown.", Formatting.GREEN));
        } else {
            hidden.add(id);
            if (shown.remove(id) != null) {
                player.networkHandler.sendPacket(new ScoreboardObjectiveUpdateS2CPacket(board, 1));
            }
            reply(c, text("Board hidden.", Formatting.YELLOW));
        }
        return 1;
    }

    private void updateWall(MinecraftServer server) {
        wall.removeIf(Entity::isRemoved);
        if (wall.isEmpty()) return;
        List<Player> list = new ArrayList<>(players.values());
        list.sort(Comparator.comparingInt((Player p) -> p.rating).reversed());
        for (ArmorStandEntity stand : wall) {
            for (int i = 0; i < WALL_LINES; i++) {
                if (stand.getScoreboardTags().contains(WALL_TAG + "_" + i)) {
                    stand.setCustomName(wallLine(server, list, i));
                }
            }
        }
    }

    private static Text wallLine(MinecraftServer server, List<Player> list, int line) {
        if (line == 0) return text("\u265a HALL OF FAME \u2654", Formatting.GOLD, Formatting.BOLD);
        Formatting color = line == 1 ? Formatting.GOLD : line == 2 ? Formatting.AQUA
            : line == 3 ? Formatting.LIGHT_PURPLE : Formatting.WHITE;
        if (line > list.size()) return text("#" + line + "  ---", Formatting.DARK_GRAY);
        Player p = list.get(line - 1);
        MutableText result = text("#" + line + "  ", color, Formatting.BOLD);
        AbstractTeam team = server.getScoreboard().getPlayerTeam(p.name);
        if (team != null) result.append(text(title(team) + " "));
        return result.append(text(p.name, color, Formatting.BOLD))
            .append(text("  " + p.rating, Formatting.GREEN, Formatting.BOLD));
    }

    private int placeWall(CommandContext<ServerCommandSource> c) throws CommandSyntaxException {
        ServerPlayerEntity player = c.getSource().getPlayerOrThrow();
        ServerWorld world = c.getSource().getWorld();
        discardWall();
        for (int i = 0; i < WALL_LINES; i++) {
            ArmorStandEntity stand = new ArmorStandEntity(world,
                player.getX(), player.getY() + 3.0 - i * 0.3, player.getZ());
            NbtCompound nbt = stand.writeNbt(new NbtCompound());
            nbt.putBoolean("Marker", true);
            stand.readNbt(nbt);
            stand.setInvisible(true);
            stand.setNoGravity(true);
            stand.setInvulnerable(true);
            stand.setCustomNameVisible(true);
            stand.addScoreboardTag(WALL_TAG);
            stand.addScoreboardTag(WALL_TAG + "_" + i);
            world.spawnEntity(stand);
            wall.add(stand);
        }
        updateWall(c.getSource().getServer());
        reply(c, text("Hall of fame placed here.", Formatting.GREEN));
        return 1;
    }

    private void discardWall() {
        wall.forEach(Entity::discard);
        wall.clear();
    }

    private int removeWall(CommandContext<ServerCommandSource> c) {
        discardWall();
        reply(c, text("Hall of fame removed.", Formatting.YELLOW));
        return 1;
    }

    private int result(CommandContext<ServerCommandSource> c, double score) {
        String whiteName = StringArgumentType.getString(c, "white");
        String blackName = StringArgumentType.getString(c, "black");
        if (key(whiteName).equals(key(blackName))) {
            c.getSource().sendError(Text.literal("White and black must be different players."));
            return 0;
        }
        Player white = players.computeIfAbsent(key(whiteName), k -> new Player(whiteName));
        Player black = players.computeIfAbsent(key(blackName), k -> new Player(blackName));
        int delta = EloMath.change(white.rating, black.rating, score);
        white.rating += delta;
        black.rating -= delta;
        if (score == 1.0) { white.wins++; black.losses++; }
        else if (score == 0.0) { black.wins++; white.losses++; }
        else { white.draws++; black.draws++; }

        Game game = new Game();
        game.time = System.currentTimeMillis();
        game.white = white.name;
        game.black = black.name;
        game.score = score;
        game.delta = delta;
        history.add(game);
        save(c);
        MutableText message = text("♚ CHESS  ", Formatting.GOLD, Formatting.BOLD)
            .append(side(white, delta, score))
            .append(text("  vs  ", Formatting.WHITE))
            .append(side(black, -delta, 1.0 - score));
        c.getSource().getServer().getPlayerManager().broadcast(message, false);
        celebrate(c.getSource().getServer(), white, black, score);
        return 1;
    }

    /** Big title and sound for everyone, harmless particles around the winner. */
    private static void celebrate(MinecraftServer server, Player white, Player black, double score) {
        Player winner = score == 1.0 ? white : score == 0.0 ? black : null;
        Text title = winner == null
            ? text("DRAW", Formatting.GRAY, Formatting.BOLD)
            : text("\u265a " + winner.name + " \u265a", Formatting.GOLD, Formatting.BOLD);
        Text subtitle = winner == null
            ? text(white.name + "  =  " + black.name, Formatting.WHITE)
            : text("WINS!  " + winner.rating + " Elo", Formatting.GREEN, Formatting.BOLD);

        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            player.networkHandler.sendPacket(new TitleFadeS2CPacket(10, 70, 20)); // ticks
            player.networkHandler.sendPacket(new SubtitleS2CPacket(subtitle));
            player.networkHandler.sendPacket(new TitleS2CPacket(title));
            player.playSound(winner == null ? SoundEvents.ENTITY_PLAYER_LEVELUP
                : SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, SoundCategory.MASTER, 1.0f, 1.0f);
        }

        if (winner == null) return;
        ServerPlayerEntity player = server.getPlayerManager().getPlayer(winner.name);
        if (player == null) return; // winner is offline
        ServerWorld world = (ServerWorld) player.world;
        double x = player.getX(), y = player.getY(), z = player.getZ();
        world.spawnParticles(ParticleTypes.TOTEM_OF_UNDYING, x, y + 1.0, z, 150, 0.5, 0.8, 0.5, 0.4);
        world.spawnParticles(ParticleTypes.FIREWORK, x, y + 2.0, z, 80, 0.3, 0.3, 0.3, 0.15);
        world.playSound(null, player.getBlockPos(), SoundEvents.ENTITY_FIREWORK_ROCKET_BLAST,
            SoundCategory.PLAYERS, 1.5f, 1.0f);
        world.playSound(null, player.getBlockPos(), SoundEvents.ENTITY_FIREWORK_ROCKET_TWINKLE,
            SoundCategory.PLAYERS, 1.5f, 1.0f);
    }

    private int undo(CommandContext<ServerCommandSource> c) {
        if (history.isEmpty()) {
            c.getSource().sendError(Text.literal("Nothing to undo."));
            return 0;
        }
        Game game = history.remove(history.size() - 1);
        Player white = players.get(key(game.white));
        Player black = players.get(key(game.black));
        if (white != null) {
            white.rating -= game.delta;
            if (game.score == 1.0) white.wins--;
            else if (game.score == 0.0) white.losses--;
            else white.draws--;
        }
        if (black != null) {
            black.rating += game.delta;
            if (game.score == 0.0) black.wins--;
            else if (game.score == 1.0) black.losses--;
            else black.draws--;
        }
        players.values().removeIf(p -> p.rating == 1200 && p.wins + p.losses + p.draws == 0);
        save(c);
        reply(c, text("Removed: " + game.white + " vs " + game.black + " (" + game.winnerText() + ")",
            Formatting.YELLOW, Formatting.BOLD));
        return 1;
    }

    private int showHistory(CommandContext<ServerCommandSource> c, String name) {
        String wanted = key(name);
        reply(c, text("\u265a Last games of " + name, Formatting.GOLD, Formatting.BOLD));
        int count = 0;
        for (int i = history.size() - 1; i >= 0 && count < 10; i--) {
            Game game = history.get(i);
            boolean isWhite = key(game.white).equals(wanted);
            if (!isWhite && !key(game.black).equals(wanted)) continue;
            double score = isWhite ? game.score : 1.0 - game.score;
            int delta = isWhite ? game.delta : -game.delta;
            Formatting color = score == 1.0 ? Formatting.GREEN : score == 0.0 ? Formatting.RED : Formatting.GRAY;
            String label = score == 1.0 ? "WIN " : score == 0.0 ? "LOSE" : "DRAW";
            reply(c, text(DATE.format(Instant.ofEpochMilli(game.time)) + "  ", Formatting.DARK_GRAY)
                .append(text(label, color, Formatting.BOLD))
                .append(text("  vs " + (isWhite ? game.black : game.white), Formatting.WHITE))
                .append(text(isWhite ? "  (white)  " : "  (black)  ", Formatting.GRAY))
                .append(text(delta > 0 ? "+" + delta : String.valueOf(delta), color)));
            count++;
        }
        if (count == 0) reply(c, text("No games recorded.", Formatting.GRAY));
        return 1;
    }

    private int setRating(CommandContext<ServerCommandSource> c) {
        String name = StringArgumentType.getString(c, "player");
        Player p = players.computeIfAbsent(key(name), k -> new Player(name));
        p.rating = IntegerArgumentType.getInteger(c, "rating");
        save(c);
        reply(c, text(p.name + " is now " + p.rating + " Elo.", Formatting.GREEN, Formatting.BOLD));
        return 1;
    }

    private int resetWarning(CommandContext<ServerCommandSource> c) {
        reply(c, text("This erases ALL ratings and history. Type /elo reset confirm",
            Formatting.RED, Formatting.BOLD));
        return 1;
    }

    private int reset(CommandContext<ServerCommandSource> c) {
        String stamp = String.valueOf(System.currentTimeMillis());
        try {
            if (Files.exists(file)) Files.copy(file, file.resolveSibling("chesselo-backup-" + stamp + ".json"));
            if (Files.exists(historyFile)) {
                Files.copy(historyFile, file.resolveSibling("chesselo-history-backup-" + stamp + ".json"));
            }
        } catch (IOException e) {
            c.getSource().sendError(Text.literal("Backup failed, nothing was reset: " + e.getMessage()));
            return 0;
        }
        players.clear();
        history.clear();
        save(c);
        reply(c, text("All ratings reset. A backup is in the config folder.", Formatting.YELLOW, Formatting.BOLD));
        return 1;
    }

    private void load() {
        try {
            if (Files.exists(file)) {
                String json = Files.readString(file, StandardCharsets.UTF_8);
                Map<String, Player> data = gson.fromJson(json, new TypeToken<TreeMap<String, Player>>() {}.getType());
                if (data != null) players = data;
            }
            if (Files.exists(historyFile)) {
                String json = Files.readString(historyFile, StandardCharsets.UTF_8);
                List<Game> data = gson.fromJson(json, new TypeToken<ArrayList<Game>>() {}.getType());
                if (data != null) history = data;
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read the chess data", e);
        }
    }

    private void write(Path target, Object data) throws IOException {
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(temp, gson.toJson(data), StandardCharsets.UTF_8);
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    private void save(CommandContext<ServerCommandSource> c) {
        try {
            write(file, players);
            write(historyFile, history);
        } catch (IOException e) {
            c.getSource().sendError(Text.literal("Could not save ratings: " + e.getMessage()));
        }
    }
}
