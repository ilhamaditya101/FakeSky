package me.fakesky;

import io.netty.buffer.Unpooled;
import io.papermc.paper.event.packet.PlayerChunkLoadEvent;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.Bukkit;
import org.bukkit.WeatherType;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.v1_20_R1.CraftWorld;
import org.bukkit.craftbukkit.v1_20_R1.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

public final class FakeSkyPlugin extends JavaPlugin implements Listener {

    private static final List<String> OPTIONS = List.of("wastes", "crimson", "valley", "off");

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

        if (!arg.equals("off")) {
            ServerLevel level = ((CraftWorld) Bukkit.getWorlds().get(0)).getHandle();
            if (findBiome(level, arg) == null) {
                sender.sendMessage("§cBiome langit belum terdaftar. Restart server sekali dulu.");
                return true;
            }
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
        if (sky != null) applyTimeAndWeather(event.getPlayer());
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        if (sky != null) applyTimeAndWeather(event.getPlayer());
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
        applyTimeAndWeather(player);
        World world = player.getWorld();
        if (!isOverworld(world)) return;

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
        } catch (IOException e) {
            getLogger().severe("Gagal membuat datapack: " + e.getMessage());
            return;
        }
        ServerLevel level = ((CraftWorld) Bukkit.getWorlds().get(0)).getHandle();
        if (findBiome(level, "wastes") == null) {
            getLogger().warning("Datapack sudah dibuat. RESTART server sekali lagi agar /sky bisa dipakai.");
        }
    }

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
