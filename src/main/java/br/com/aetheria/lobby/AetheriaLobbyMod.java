package br.com.aetheria.lobby;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.mojang.brigadier.CommandDispatcher;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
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
import java.util.Set;
import java.util.Map;
import java.util.HashMap;
import java.util.Iterator;
import java.lang.reflect.Method;
import java.util.UUID;

import static net.minecraft.server.command.CommandManager.literal;

public final class AetheriaLobbyMod implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("AetheriaLobby");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String LOBBY_ID = "aetheria:lobby";
    private static final String RPG_ID = "minecraft:overworld";

    // Acompanhamento temporario de jogadores ate o DirectAuth autenticar.
    // O Map so e acessado na thread principal do servidor.
    private static final Map<UUID, PendingAuth> AUTH_PENDING = new HashMap<>();
    private static final int POST_AUTH_DELAY_TICKS = 60; // 3 segundos apos detectar autenticacao

    private static final class PendingAuth {
        int ticks;
        int authDetectedTick = -1;
    }
    private static Method authGetManager;
    private static Method authIsAuthenticated;
    private static boolean authReflectionFailed;

    private record Position(String world, double x, double y, double z, float yaw, float pitch) { }

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register(this::registerCommands);
        ServerTickEvents.END_SERVER_TICK.register(AetheriaLobbyMod::checkCompletedAuthentication);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
            server.execute(() -> AUTH_PENDING.remove(handler.player.getUuid())));
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            // Agendar na thread do servidor, depois que a conexao estiver pronta.
            // Nao chamar /lobby: esse comando salvaria o spawn de autenticacao
            // como se fosse a ultima posicao valida do jogador no RPG.
            server.execute(() -> {
                ServerPlayerEntity joined = handler.player;
                AUTH_PENDING.put(joined.getUuid(), new PendingAuth());
                // Evita teleportar uma conexao antiga depois de uma reconexao rapida.
                if (server.getPlayerManager().getPlayer(joined.getUuid()) != joined) return;
                Position lobby = readPosition(server, "points/lobby.json");
                if (lobby == null || !LOBBY_ID.equals(lobby.world())) {
                    LOG.warn("Entrada no lobby ignorada: configure /aetheria setlobby na dimensao {}.", LOBBY_ID);
                    return;
                }
                Identifier worldId = Identifier.tryParse(lobby.world());
                if (worldId == null) return;
                RegistryKey<net.minecraft.world.World> key = RegistryKey.of(RegistryKeys.WORLD, worldId);
                ServerWorld world = server.getWorld(key);
                if (world == null) {
                    LOG.error("Entrada no lobby falhou: dimensao {} nao carregada.", LOBBY_ID);
                    return;
                }
                try {
                    boolean ok = joined.teleport(world, lobby.x(), lobby.y(), lobby.z(),
                            Set.of(), lobby.yaw(), lobby.pitch());
                    if (ok) {
                        // O DirectAuth pode ter fixado o jogador no spawn antigo antes deste teleporte.
                        // Remove apenas a ancora de movimento; NAO autentica nem libera comandos.
                        // No proximo tick o DirectAuth recriara a ancora na posicao atual do lobby.
                        resetDirectAuthAnchor(joined);
                        LOG.info("Jogador {} direcionado ao lobby na conexao (antes do /register ou /login).",
                                joined.getName().getString());
                    } else {
                        LOG.warn("Teleporte de entrada para {} rejeitado.", joined.getName().getString());
                    }
                } catch (Exception e) {
                    LOG.error("Falha ao enviar {} ao lobby na conexao.", joined.getName().getString(), e);
                }
            });
        });
        LOG.info("Aetheria Lobby: teleporte automatico na entrada ativado; autenticacao continua a cargo do DirectAuth.");
    }

    /**
     * Integracao opcional com DirectAuth 1.3.2.
     * Esse mod expoe removeAnchor(ServerPlayerEntity), que apenas limpa a
     * posicao usada pelo bloqueio de movimento enquanto o jogador nao autentica.
     * Usamos reflexao para nao tornar o DirectAuth uma dependencia obrigatoria.
     */
    private static void resetDirectAuthAnchor(ServerPlayerEntity player) {
        try {
            Class<?> restrictions = Class.forName("com.marcp.directauth.events.PlayerRestrictionHandler");
            restrictions.getMethod("removeAnchor", ServerPlayerEntity.class).invoke(null, player);
            LOG.info("Ancora do DirectAuth limpa para {}; sera recriada no lobby.",
                    player.getName().getString());
        } catch (ClassNotFoundException e) {
            LOG.debug("DirectAuth nao instalado; nenhuma ancora a limpar.");
        } catch (ReflectiveOperationException | LinkageError e) {
            LOG.warn("Nao foi possivel limpar a ancora do DirectAuth para {}.",
                    player.getName().getString(), e);
        }
    }

    /**
     * DirectAuth pode marcar o jogador como autenticado ANTES de completar
     * restorePosition(), que restaura a posicao antiga do Overworld.
     * Aguardar 60 ticks apos a transicao evita remover o acompanhamento cedo demais.
     * O teleporte ocorre apenas uma vez por conexao e nunca salva retorno RPG.
     */
    private static void checkCompletedAuthentication(MinecraftServer server) {
        Iterator<Map.Entry<UUID, PendingAuth>> it = AUTH_PENDING.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, PendingAuth> entry = it.next();
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(entry.getKey());
            PendingAuth state = entry.getValue();
            state.ticks++;
            if (player == null || state.ticks > 20 * 300) {
                it.remove();
                continue;
            }

            Boolean authenticated = isDirectAuthAuthenticated(player);
            if (authenticated == null) {
                LOG.warn("Pos-autenticacao: nao foi possivel verificar DirectAuth para {}.", player.getName().getString());
                it.remove();
                continue;
            }
            if (!authenticated) {
                state.authDetectedTick = -1;
                continue;
            }
            if (state.authDetectedTick == -1) {
                state.authDetectedTick = state.ticks;
                LOG.info("Pos-autenticacao: {} autenticado; aguardando {} ticks para DirectAuth restaurar a posicao.",
                        player.getName().getString(), POST_AUTH_DELAY_TICKS);
            }
            if (state.ticks - state.authDetectedTick < POST_AUTH_DELAY_TICKS) continue;

            Position lobby = readPosition(server, "points/lobby.json");
            if (lobby == null || !LOBBY_ID.equals(lobby.world())) {
                LOG.warn("Pos-autenticacao: ponto do lobby ausente ou invalido para {}.", player.getName().getString());
                it.remove();
                continue;
            }
            if (!LOBBY_ID.equals(from(player).world())) {
                Identifier id = Identifier.tryParse(lobby.world());
                ServerWorld world = id == null ? null : server.getWorld(RegistryKey.of(RegistryKeys.WORLD, id));
                if (world == null) {
                    LOG.error("Pos-autenticacao: dimensao {} indisponivel.", LOBBY_ID);
                    it.remove();
                    continue;
                }
                try {
                    boolean moved = player.teleport(world, lobby.x(), lobby.y(), lobby.z(),
                            Set.of(), lobby.yaw(), lobby.pitch());
                    if (!moved) {
                        LOG.warn("Pos-autenticacao: teleporte rejeitado para {}.", player.getName().getString());
                    } else {
                        LOG.info("Pos-autenticacao: {} enviado ao lobby depois da restauracao do DirectAuth.",
                                player.getName().getString());
                    }
                } catch (Exception ex) {
                    LOG.error("Pos-autenticacao: erro ao teleportar {}.", player.getName().getString(), ex);
                }
            } else {
                LOG.info("Pos-autenticacao: {} permaneceu no lobby.", player.getName().getString());
            }
            it.remove();
        }
    }

    private static Boolean isDirectAuthAuthenticated(ServerPlayerEntity player) {
        try {
            if (authReflectionFailed) return null;
            if (authGetManager == null || authIsAuthenticated == null) {
                Class<?> main = Class.forName("com.marcp.directauth.DirectAuth");
                Class<?> loginManager = Class.forName("com.marcp.directauth.auth.LoginManager");
                authGetManager = main.getMethod("getLoginManager");
                authIsAuthenticated = loginManager.getMethod("isAuthenticated", ServerPlayerEntity.class);
            }
            Object manager = authGetManager.invoke(null);
            if (manager == null) return false;
            return (Boolean) authIsAuthenticated.invoke(manager, player);
        } catch (ReflectiveOperationException | LinkageError | ClassCastException ex) {
            authReflectionFailed = true;
            LOG.error("Integracao DirectAuth indisponivel: verificacao de autenticacao falhou.", ex);
            return null;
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
            .then(literal("setrpg").executes(ctx -> setPoint(ctx.getSource(), "rpg"))));
    }

    private int setPoint(ServerCommandSource src, String point) {
        ServerPlayerEntity player;
        try { player = src.getPlayerOrThrow(); }
        catch (Exception e) { src.sendError(Text.literal("Execute este comando no jogo com uma conta OP.")); return 0; }
        Position pos = from(player);
        if (!pos.world().equals(point.equals("lobby") ? LOBBY_ID : RPG_ID)) {
            src.sendError(Text.literal("Voce esta na dimensao errada para definir este ponto.")); return 0;
        }
        try {
            writeJson(src.getServer(), "points/" + point + ".json", GSON.toJsonTree(pos).getAsJsonObject());
            src.sendFeedback(() -> Text.literal("Ponto " + point + " definido com sucesso."), false);
            return 1;
        } catch (Exception e) { LOG.error("Erro ao salvar ponto", e); src.sendError(Text.literal("Nao foi possivel salvar o ponto.")); return 0; }
    }

    private int toLobby(ServerCommandSource src) {
        ServerPlayerEntity player = player(src);
        if (player == null) return 0;
        MinecraftServer server = src.getServer();
        Position lobby = readPosition(server, "points/lobby.json");
        if (lobby == null) { src.sendError(Text.literal("Lobby nao configurado. Um OP deve usar /aetheria setlobby no spawn seguro.")); return 0; }
        if (from(player).world().equals(LOBBY_ID)) {
            src.sendError(Text.literal("Voce ja esta no lobby.")); return 0;
        }
        // Somente armazenar retorno se estiver no RPG. Nunca substituir um retorno valido por outra dimensao.
        if (from(player).world().equals(RPG_ID)) {
            try {
                writeJson(server, "players/" + player.getUuid() + ".json", GSON.toJsonTree(from(player)).getAsJsonObject());
            } catch (Exception e) { LOG.error("Falha ao salvar retorno de " + player.getName().getString(), e);
                src.sendError(Text.literal("Falha ao salvar local da aventura. Teleporte cancelado.")); return 0; }
        } else {
            src.sendError(Text.literal("Use /lobby a partir do mundo RPG para preservar sua localizacao.")); return 0;
        }
        return teleport(src, player, lobby);
    }

    private int toAdventure(ServerCommandSource src) {
        ServerPlayerEntity player = player(src);
        if (player == null) return 0;
        if (!from(player).world().equals(LOBBY_ID)) {
            src.sendError(Text.literal("O comando /aventura so funciona dentro do lobby.")); return 0;
        }
        Position target = readPosition(src.getServer(), "players/" + player.getUuid() + ".json");
        if (target == null) target = readPosition(src.getServer(), "points/rpg.json");
        if (target == null || !target.world().equals(RPG_ID)) {
            src.sendError(Text.literal("RPG nao configurado. Um OP deve executar /aetheria setrpg em uma area segura.")); return 0;
        }
        return teleport(src, player, target);
    }

    private int teleport(ServerCommandSource src, ServerPlayerEntity player, Position pos) {
        Identifier worldId = Identifier.tryParse(pos.world());
        if (worldId == null) { src.sendError(Text.literal("Dimensao invalida na configuracao.")); return 0; }
        RegistryKey<net.minecraft.world.World> key = RegistryKey.of(RegistryKeys.WORLD, worldId);
        ServerWorld world = src.getServer().getWorld(key);
        if (world == null) { src.sendError(Text.literal("Dimensao nao carregada: " + pos.world())); return 0; }
        boolean ok = player.teleport(world, pos.x(), pos.y(), pos.z(), Set.of(), pos.yaw(), pos.pitch());
        if (!ok) { src.sendError(Text.literal("Teleporte rejeitado pelo servidor.")); return 0; }
        src.sendFeedback(() -> Text.literal("Teleporte realizado para " + pos.world()), false);
        return 1;
    }

    private ServerPlayerEntity player(ServerCommandSource src) {
        try { return src.getPlayerOrThrow(); }
        catch (Exception e) { src.sendError(Text.literal("Este comando e somente para jogadores autenticados.")); return null; }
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
