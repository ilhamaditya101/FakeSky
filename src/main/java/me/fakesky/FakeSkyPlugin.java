package me.fakesky;

import io.netty.buffer.Unpooled;
import io.papermc.paper.event.packet.PlayerChunkLoadEvent;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetExperiencePacket;
import net.minecraft.network.protocol.game.ClientboundUpdateMobEffectPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.WeatherType;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.v1_20_R1.CraftWorld;
import org.bukkit.craftbukkit.v1_20_R1.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class FakeSkyPlugin extends JavaPlugin implements Listener {

    private static final List<String> OPTIONS = List.of("wastes", "crimson", "valley", "end", "off");
    private static final ResourceKey<DimensionType> END_TYPE = ResourceKey.create(
            Registries.DIMENSION_TYPE, new ResourceLocation("fakesky", "end_sky"));

    private static final ResourceKey<DimensionType> NETHER_TYPE = ResourceKey.create(
            Registries.DIMENSION_TYPE, new ResourceLocation("fakesky", "nether_sky"));

    /** Dimensi palsu yang sedang dilihat client (NETHER atau END). Tidak ada = asli. */
    private final Map<UUID, ResourceKey<Level>> fakeClients = new HashMap<>();

    /** Langit aktif untuk semua player. null = normal. Cuma satu, jadi tidak bisa di-stack. */
    private String sky;

    @Override
    public void onEnable() {
        installDatapack();
        Bukkit.getPluginManager().registerEvents(this, this);
    }

    @Override
    public void onDisable() {
        if (sky == null) return;
        sky = null;
        Bukkit.getOnlinePlayers().forEach(this::refresh);
    }

    // ---------- Command ----------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length != 1) return false;
        String arg = args[0].toLowerCase(Locale.ROOT);
        if (!OPTIONS.contains(arg)) return false;

        if (!arg.equals("off") && !isReady(arg)) {
            sender.sendMessage("§cLangit ini belum terdaftar. Restart server sekali dulu.");
            return true;
        }

        sky = arg.equals("off") ? null : arg;
        Bukkit.getOnlinePlayers().forEach(this::refresh);
        sender.sendMessage(sky == null ? "§aLangit kembali normal." : "§aLangit diubah ke: " + sky);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1) return List.of();
        String typed = args[0].toLowerCase(Locale.ROOT);
        return OPTIONS.stream().filter(option -> option.startsWith(typed)).toList();
    }

    // ---------- Event ----------

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (sky == null) return;
        applyTimeAndWeather(event.getPlayer());
        syncLater(event.getPlayer());
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        // Pindah world = client kembali ke dimension type asli
        fakeClients.remove(event.getPlayer().getUniqueId());
        if (sky == null) return;
        applyTimeAndWeather(event.getPlayer());
        syncLater(event.getPlayer());
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        revert(event.getPlayer()); // sebelum server mengirim respawn aslinya
        syncLater(event.getPlayer());
    }

    // Wajib: kalau client "palsu di Nether" lalu pindah ke Nether asli, client bisa crash
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        beforeWorldChange(event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPortal(PlayerPortalEvent event) {
        beforeWorldChange(event);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        fakeClients.remove(event.getPlayer().getUniqueId());
    }

    private void beforeWorldChange(PlayerTeleportEvent event) {
        if (event.getTo() == null || event.getFrom().getWorld().equals(event.getTo().getWorld())) return;
        if (revert(event.getPlayer())) syncLater(event.getPlayer()); // jaga-jaga kalau teleport gagal
    }

    @EventHandler
    public void onChunkSent(PlayerChunkLoadEvent event) {
        if (sky == null || !isOverworld(event.getWorld())) return;
        Player player = event.getPlayer();
        World world = event.getWorld();
        int x = event.getChunk().getX();
        int z = event.getChunk().getZ();

        // Tunda 1 tick supaya pasti sampai setelah data chunk asli
        Bukkit.getScheduler().runTask(this, () -> {
            if (sky == null || !player.isOnline() || !player.getWorld().equals(world)) return;
            ServerLevel level = ((CraftWorld) world).getHandle();
            LevelChunk chunk = level.getChunkSource().getChunkNow(x, z);
            if (chunk != null) sendBiomes(player, chunk, fakeData(level));
        });
    }

    // ---------- Langit ----------

    private boolean isOverworld(World world) {
        return world.getEnvironment() == World.Environment.NORMAL;
    }

    private void applyTimeAndWeather(Player player) {
        if (sky != null && isOverworld(player.getWorld())) {
            player.setPlayerTime(6000L, false); // siang terus, biar warna langit stabil
            player.setPlayerWeather(WeatherType.CLEAR);
        } else {
            player.resetPlayerTime();
            player.resetPlayerWeather();
        }
    }

    /** Terapkan keadaan sekarang ke satu player, termasuk chunk di sekitarnya. */
    private void refresh(Player player) {
        boolean switched = syncSky(player);
        applyTimeAndWeather(player);
        World world = player.getWorld();
        // Kalau baru ganti dimensi, chunk dikirim ulang dan biome diurus onChunkSent
        if (switched || !isOverworld(world)) return;

        ServerLevel level = ((CraftWorld) world).getHandle();
        byte[] data = sky == null ? null : fakeData(level);
        int radius = world.getViewDistance() + 1;
        int centerX = player.getLocation().getBlockX() >> 4;
        int centerZ = player.getLocation().getBlockZ() >> 4;

        for (int x = centerX - radius; x <= centerX + radius; x++) {
            for (int z = centerZ - radius; z <= centerZ + radius; z++) {
                LevelChunk chunk = level.getChunkSource().getChunkNow(x, z);
                if (chunk != null) sendBiomes(player, chunk, data);
            }
        }
    }

    // ---------- Dimensi palsu (hanya di client) ----------

    private void syncLater(Player player) {
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (player.isOnline() && syncSky(player)) applyTimeAndWeather(player);
        }, 20L);
    }

    /** Kembalikan client ke dimensi asli (dipakai tepat sebelum pindah world / respawn). */
    private boolean revert(Player player) {
        if (fakeClients.remove(player.getUniqueId()) == null) return false;
        ServerPlayer handle = ((CraftPlayer) player).getHandle();
        ServerLevel level = handle.serverLevel();
        sendRespawn(handle, level, level.dimensionTypeId(), level.dimension());
        return true;
    }

    /** true kalau client baru saja dipindah dimensi. */
    private boolean syncSky(Player player) {
        ResourceKey<Level> want = sky == null || !isOverworld(player.getWorld()) ? null
                : sky.equals("end") ? Level.END : Level.NETHER;
        if (want == fakeClients.get(player.getUniqueId()) || player.isDead()) return false;

        if (want == null) fakeClients.remove(player.getUniqueId());
        else fakeClients.put(player.getUniqueId(), want);

        player.leaveVehicle();
        player.closeInventory();
        ServerPlayer handle = ((CraftPlayer) player).getHandle();
        ServerLevel level = handle.serverLevel();

        // Nama dimensi ikut diganti supaya shader memakai langit Nether/End miliknya
        if (want == null) {
            sendRespawn(handle, level, level.dimensionTypeId(), level.dimension());
        } else {
            sendRespawn(handle, level, want == Level.END ? END_TYPE : NETHER_TYPE, want);
        }

        // Kirim ulang data player, lalu chunk dan entity
        Location loc = player.getLocation();
        PlayerList list = handle.server.getPlayerList();
        handle.onUpdateAbilities();
        handle.connection.teleport(loc.getX(), loc.getY(), loc.getZ(), loc.getYaw(), loc.getPitch());
        list.sendPlayerPermissionLevel(handle);
        list.sendLevelInfo(handle, level);
        list.sendAllPlayerInfo(handle);
        handle.connection.send(new ClientboundSetExperiencePacket(
                handle.experienceProgress, handle.totalExperience, handle.experienceLevel));
        for (MobEffectInstance effect : handle.getActiveEffects()) {
            handle.connection.send(new ClientboundUpdateMobEffectPacket(handle.getId(), effect));
        }
        level.getChunkSource().removeEntity(handle);
        level.getChunkSource().addEntity(handle);
        return true;
    }

    private void sendRespawn(ServerPlayer handle, ServerLevel level,
                             ResourceKey<DimensionType> type, ResourceKey<Level> dimension) {
        handle.connection.send(new ClientboundRespawnPacket(
                type, dimension, BiomeManager.obfuscateSeed(level.getSeed()),
                handle.gameMode.getGameModeForPlayer(),
                handle.gameMode.getPreviousGameModeForPlayer(),
                level.isDebug(), level.isFlat(), ClientboundRespawnPacket.KEEP_ALL_DATA,
                handle.getLastDeathLocation(), handle.getPortalCooldown()));
    }

    private boolean isReady(String name) {
        ServerLevel level = ((CraftWorld) Bukkit.getWorlds().get(0)).getHandle();
        if (findBiome(level, name) == null) return false;
        return level.registryAccess().registryOrThrow(Registries.DIMENSION_TYPE)
                .containsKey(name.equals("end") ? END_TYPE : NETHER_TYPE);
    }

    /** Hanya paket ke client: data biome di world TIDAK diubah. data null = biome asli. */
    private void sendBiomes(Player player, LevelChunk chunk, byte[] data) {
        ClientboundChunksBiomesPacket packet = data == null
                ? ClientboundChunksBiomesPacket.forChunks(List.of(chunk))
                : new ClientboundChunksBiomesPacket(List.of(
                        new ClientboundChunksBiomesPacket.ChunkBiomeData(chunk.getPos(), data)));
        ((CraftPlayer) player).getHandle().connection.send(packet);
    }

    private Biome findBiome(ServerLevel level, String name) {
        Registry<Biome> registry = level.registryAccess().registryOrThrow(Registries.BIOME);
        return registry.get(ResourceKey.create(Registries.BIOME, new ResourceLocation("fakesky", name)));
    }

    /** Isi semua section chunk dengan satu biome palsu. */
    private byte[] fakeData(ServerLevel level) {
        Registry<Biome> registry = level.registryAccess().registryOrThrow(Registries.BIOME);
        int id = registry.getId(findBiome(level, sky));
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        for (int i = 0; i < level.getSectionsCount(); i++) {
            buf.writeByte(0);      // palet berisi 1 nilai
            buf.writeVarInt(id);
            buf.writeVarInt(0);    // tidak ada data array
        }
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        buf.release();
        return bytes;
    }

    // ---------- Datapack ----------

    private void installDatapack() {
        Path pack = Bukkit.getWorlds().get(0).getWorldFolder().toPath().resolve("datapacks/fakesky");
        try {
            Path biomes = pack.resolve("data/fakesky/worldgen/biome");
            Files.createDirectories(biomes);
            Files.writeString(pack.resolve("pack.mcmeta"),
                    "{\"pack\":{\"pack_format\":15,\"description\":\"FakeSky biomes\"}}");
            Files.writeString(biomes.resolve("wastes.json"), biomeJson(0x330808, null, 0));
            Files.writeString(biomes.resolve("crimson.json"), biomeJson(0x330303, "minecraft:crimson_spore", 0.025));
            Files.writeString(biomes.resolve("valley.json"), biomeJson(0x1B4745, "minecraft:ash", 0.00625));
            Files.writeString(biomes.resolve("end.json"), biomeJson(0xA080A0, null, 0));
            Path types = pack.resolve("data/fakesky/dimension_type");
            Files.createDirectories(types);
            Files.writeString(types.resolve("end_sky.json"), END_DIMENSION_JSON);
            Files.writeString(types.resolve("nether_sky.json"),
                    END_DIMENSION_JSON.replace("minecraft:the_end", "minecraft:the_nether"));
        } catch (IOException e) {
            getLogger().severe("Gagal membuat datapack: " + e.getMessage());
            return;
        }
        if (!isReady("end") || !isReady("wastes")) {
            getLogger().warning("Datapack sudah dibuat. RESTART server sekali lagi agar /sky bisa dipakai.");
        }
    }

    /** Sama seperti overworld, hanya "effects" (tampilan langit) milik The End. */
    private static final String END_DIMENSION_JSON = """
            {
              "ultrawarm": false, "natural": true, "coordinate_scale": 1.0,
              "has_skylight": true, "has_ceiling": false, "ambient_light": 0.0,
              "piglin_safe": false, "bed_works": true, "respawn_anchor_works": false,
              "has_raids": true, "logical_height": 384, "min_y": -64, "height": 384,
              "infiniburn": "#minecraft:infiniburn_overworld",
              "effects": "minecraft:the_end",
              "monster_spawn_light_level": 0, "monster_spawn_block_light_limit": 0
            }
            """;

    private String biomeJson(int color, String particle, double chance) {
        String extra = particle == null ? "" :
                ",\"particle\":{\"options\":{\"type\":\"" + particle + "\"},\"probability\":" + chance + "}";
        return """
                {
                  "has_precipitation": false,
                  "temperature": 0.8,
                  "downfall": 0.4,
                  "effects": {
                    "sky_color": %d,
                    "fog_color": %d,
                    "water_color": 4159204,
                    "water_fog_color": 329011%s
                  },
                  "spawners": {},
                  "spawn_costs": {},
                  "carvers": {},
                  "features": []
                }
                """.formatted(color, color, extra);
    }
}
