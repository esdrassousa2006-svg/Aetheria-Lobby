package br.com.aetheria.lobby;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.command.CommandRegistryAccess;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/**
 * Aetheria Lobby Alpha 0.5 - server-side, Minecraft 1.21.1 Fabric.
 *
 * O evento JOIN do Fabric nao e um evento de autenticacao do DirectAuth.
 * A entrada automatica e experimental: testar /login e /register antes de abrir ao publico.
 */
public final class AetheriaLobbyMod implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("AetheriaLobby");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String LOBBY_ID = "aetheria:lobby";
    private static final String RPG_ID = "minecraft:overworld";
    private static final int AUTO_DELAY_TICKS = 60; // 3 segundos; nao comprova autenticacao.
    private final Map<UUID, Integer> pendingJoin = new HashMap<>();

    private record Position(String world, double x, double y, double z, float yaw, float pitch) { }

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register(this::registerCommands);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            pendingJoin.put(handler.getPlayer().getUuid(), AUTO_DELAY_TICKS);
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            pendingJoin.remove(handler.getPlayer().getUuid());
        });
        ServerTickEvents.END_SERVER_TICK.register(this::onServerTick);
        LOG.info("Aetheria Lobby Alpha 0.5: entrada automatica experimental ativa (testar DirectAuth).");
    }

    private void onServerTick(MinecraftServer server) {
        Iterator<Map.Entry<UUID, Integer>> it = pendingJoin.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Integer> entry = it.next();
            int left = entry.getValue() - 1;
            if (left > 0) {
                entry.setValue(left);
                continue;
            }
            it.remove();
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(entry.getKey());
            if (player == null) continue;
            Position lobby = readPosition(server, "points/lobby.json");
            if (lobby == null || !LOBBY_ID.equals(lobby.world())) {
                LOG.warn("Entrada automatica ignorada: use /aetheria setlobby no lobby.");
                continue;
            }
            if (LOBBY_ID.equals(from(player).world())) continue;
            // IMPORTANTE: nao salva a posicao de JOIN como ultimo local no RPG.
            if (teleport(server, player, lobby)) {
                LOG.info("Enviando {} ao lobby ao conectar (DirectAuth ainda precisa ser validado).", player.getName().getString());
            }
        }
    }

    private void registerCommands(CommandDispatcher<ServerCommandSource> dispatcher,
                                  CommandRegistryAccess access,
                                  net.minecraft.server.command.CommandManager.RegistrationEnvironment environment) {
        dispatcher.register(literal("lobby").executes(ctx -> toLobby(ctx.getSource())));
        dispatcher.register(literal("aventura").executes(ctx -> toAdventure(ctx.getSource())));
        dispatcher.register(literal("aetheria")
            .requires(src -> src.hasPermissionLevel(2))
            .then(literal("setlobby").executes(ctx -> setPoint(ctx.getSource(), "lobby")))
            .then(literal("setrpg").executes(ctx -> setPoint(ctx.getSource(), "rpg")))
            .then(literal("resetretorno")
                .then(argument("jogador", StringArgumentType.word())
                    .executes(ctx -> resetReturn(ctx.getSource(), StringArgumentType.getString(ctx, "jogador"))))));
    }

    private int resetReturn(ServerCommandSource src, String nickname) {
        ServerPlayerEntity p = src.getServer().getPlayerManager().getPlayer(nickname);
        if (p == null) {
            src.sendError(Text.literal("Jogador precisa estar online: " + nickname));
            return 0;
        }
        // Nao remove progresso de outros mods: so reseta os dados de navegacao Aetheria.
        try {
            Path file = root(src.getServer()).resolve("players/" + p.getUuid() + ".json");
            Files.deleteIfExists(file);
            Files.deleteIfExists(root(src.getServer()).resolve("started/" + p.getUuid() + ".json"));
            src.sendFeedback(() -> Text.literal("Retorno de " + nickname + " redefinido. Proxima /aventura ira para o inicio da Vila Aurora."), false);
            return 1;
        } catch (Exception e) {
            LOG.error("Falha ao redefinir retorno", e);
            src.sendError(Text.literal("Falha ao redefinir retorno."));
            return 0;
        }
    }

    private int setPoint(ServerCommandSource src, String point) {
        ServerPlayerEntity p = player(src);
        if (p == null) return 0;
        Position pos = from(p);
        if (!pos.world().equals(point.equals("lobby") ? LOBBY_ID : RPG_ID)) {
            src.sendError(Text.literal("Voce esta na dimensao errada para definir este ponto."));
            return 0;
        }
        try {
            writeJson(src.getServer(), "points/" + point + ".json", GSON.toJsonTree(pos).getAsJsonObject());
            src.sendFeedback(() -> Text.literal("Ponto " + point + " definido com sucesso."), false);
            return 1;
        } catch (Exception e) {
            LOG.error("Erro ao salvar ponto", e);
            src.sendError(Text.literal("Nao foi possivel salvar o ponto."));
            return 0;
        }
    }

    private int toLobby(ServerCommandSource src) {
        ServerPlayerEntity p = player(src);
        if (p == null) return 0;
        MinecraftServer server = src.getServer();
        Position lobby = readPosition(server, "points/lobby.json");
        if (lobby == null) {
            src.sendError(Text.literal("Lobby nao configurado. Um OP deve usar /aetheria setlobby."));
            return 0;
        }
        Position current = from(p);
        if (LOBBY_ID.equals(current.world())) {
            src.sendError(Text.literal("Voce ja esta no lobby."));
            return 0;
        }
        if (!RPG_ID.equals(current.world())) {
            src.sendError(Text.literal("Use /lobby a partir do mundo RPG."));
            return 0;
        }
        // Nunca gravar o spawn aleatorio de um jogador que ainda nao iniciou /aventura.
        if (hasStarted(server, p.getUuid())) {
            try {
                writeJson(server, "players/" + p.getUuid() + ".json", GSON.toJsonTree(current).getAsJsonObject());
            } catch (Exception e) {
                LOG.error("Falha ao salvar posicao RPG de {}", p.getName().getString(), e);
                src.sendError(Text.literal("Falha ao salvar local da aventura. Teleporte cancelado."));
                return 0;
            }
        }
        return teleportWithFeedback(src, p, lobby);
    }

    private int toAdventure(ServerCommandSource src) {
        ServerPlayerEntity p = player(src);
        if (p == null) return 0;
        if (!LOBBY_ID.equals(from(p).world())) {
            src.sendError(Text.literal("/aventura so funciona dentro do lobby."));
            return 0;
        }
        MinecraftServer server = src.getServer();
        boolean started = hasStarted(server, p.getUuid());
        Position target = started ? readPosition(server, "players/" + p.getUuid() + ".json") : null;
        if (target == null) target = readPosition(server, "points/rpg.json");
        if (target == null || !RPG_ID.equals(target.world())) {
            src.sendError(Text.literal("RPG nao configurado. Um OP deve usar /aetheria setrpg na Vila Aurora."));
            return 0;
        }
        int result = teleportWithFeedback(src, p, target);
        if (result == 1 && !started) {
            try {
                JsonObject marker = new JsonObject();
                marker.addProperty("started", true);
                writeJson(server, "started/" + p.getUuid() + ".json", marker);
            } catch (Exception e) {
                LOG.error("Nao foi possivel salvar primeira aventura de {}", p.getName().getString(), e);
                src.sendError(Text.literal("Aviso: progresso de navegacao nao foi salvo. Informe a administracao."));
            }
        }
        return result;
    }

    private static boolean hasStarted(MinecraftServer server, UUID uuid) {
        // Migracao cuidadosa: arquivos antigos ja existentes sao considerados jogadores antigos.
        // Caso um desses arquivos contenha spawn errado, admin usa /aetheria resetretorno Nick.
        return Files.isRegularFile(root(server).resolve("started/" + uuid + ".json"))
            || Files.isRegularFile(root(server).resolve("players/" + uuid + ".json"));
    }

    private int teleportWithFeedback(ServerCommandSource src, ServerPlayerEntity p, Position pos) {
        if (!teleport(src.getServer(), p, pos)) {
            src.sendError(Text.literal("Nao foi possivel realizar teleporte. Confira dimensao e local."));
            return 0;
        }
        src.sendFeedback(() -> Text.literal("Teleporte realizado para " + pos.world()), false);
        return 1;
    }

    private static boolean teleport(MinecraftServer server, ServerPlayerEntity p, Position pos) {
        Identifier worldId = Identifier.tryParse(pos.world());
        if (worldId == null) return false;
        RegistryKey<net.minecraft.world.World> key = RegistryKey.of(RegistryKeys.WORLD, worldId);
        ServerWorld world = server.getWorld(key);
        if (world == null) return false;
        return p.teleport(world, pos.x(), pos.y(), pos.z(), Set.of(), pos.yaw(), pos.pitch());
    }

    private ServerPlayerEntity player(ServerCommandSource src) {
        try { return src.getPlayerOrThrow(); }
        catch (Exception e) {
            src.sendError(Text.literal("Este comando e somente para jogadores."));
            return null;
        }
    }

    private static Position from(ServerPlayerEntity p) {
        return new Position(p.getServerWorld().getRegistryKey().getValue().toString(),
            p.getX(), p.getY(), p.getZ(), p.getYaw(), p.getPitch());
    }

    private static Path root(MinecraftServer server) {
        return server.getSavePath(WorldSavePath.ROOT).resolve("aetheria_lobby_data");
    }

    private static Position readPosition(MinecraftServer server, String relative) {
        Path file = root(server).resolve(relative);
        if (!Files.isRegularFile(file)) return null;
        try (Reader reader = Files.newBufferedReader(file)) {
            Position pos = GSON.fromJson(reader, Position.class);
            if (pos == null || pos.world() == null || !Double.isFinite(pos.x()) ||
                !Double.isFinite(pos.y()) || !Double.isFinite(pos.z())) return null;
            return pos;
        } catch (Exception e) { LOG.error("Falha ao ler {}", file, e); return null; }
    }

    private static void writeJson(MinecraftServer server, String relative, JsonObject object) throws Exception {
        Path file = root(server).resolve(relative);
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
        try (Writer writer = Files.newBufferedWriter(tmp)) { GSON.toJson(object, writer); }
        try { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
