package top.miragedge.dummy.npc;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.CreatureSpawnEvent;
import top.miragedge.dummy.MiragEdgeDummy;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;

/**
 * 假人玩家实体工厂 —— 生成真实玩家 NPC（真 Player 实体，可被攻击、有皮肤、可穿装备）。
 *
 * <p><b>方案选择</b>：官方 {@code world.spawn(loc, Player.class, ...)} 在 Paper/Leaf 26.3
 * 仍然抛 {@code IllegalArgumentException: Cannot spawn an entity for org.bukkit.entity.Player}
 * （CraftEntityTypes 给 PLAYER 注册的 spawnFunction 为 {@code null}，{@code isSpawnable()} 为 false），
 * 因此 <b>NMS 反射是当前唯一可用路径</b>；失败才由调用方回退盔甲架。</p>
 *
 * <p><b>26.3 配方（对 leaf-26.3-3 / paper-api 26.3.build.171-beta 实测）</b>：</p>
 * <ol>
 *   <li>{@code new ServerPlayer(MinecraftServer, ServerLevel, GameProfile, ClientInformation.createDefault())}
 *       —— 4 参构造，26.1~26.3 未变；</li>
 *   <li><b>伪造连接</b>：{@code Connection(PacketFlow.CLIENTBOUND)} + EmbeddedChannel 填 {@code channel} 字段
 *       + {@code CommonListenerCookie.createInitial(profile,false)} + {@code ServerGamePacketListenerImpl}
 *       → 写回 {@code ServerPlayer.connection}（否则每 tick 的 clientLoadTimeout 空指针）；</li>
 *   <li><b>皮肤层数据</b>：{@code net.minecraft.network.syncher.*}（26.x 是 <b>syncher</b>，
 *       不是 {@code sync} —— 写错包名会 ClassNotFoundException 导致皮肤无外层贴图且静默失败）；</li>
 *   <li>{@code ServerLevel.addFreshEntity(entity)} 加入世界。</li>
 * </ol>
 *
 * <p><b>健壮性设计</b>：所有 NMS 查找都经过“候选名/按签名扫描”而非写死，版本漂移时降级而非抛错；
 * 皮肤解析与实体生成完全解耦，且 <b>绝不同步阻塞主线程</b>。</p>
 */
public final class PlayerNpcFactory {

    private PlayerNpcFactory() {}

    // ==================== 版本自适应工具 ====================

    /** 依次尝试多个类名，返回第一个存在的类（26.2→26.3 等包名漂移的兜底）。 */
    private static Class<?> findClass(String... names) {
        for (String n : names) {
            try {
                return Class.forName(n);
            } catch (Throwable ignored) {
                // 尝试下一个候选
            }
        }
        return null;
    }

    /** 在类及其父类中按名字+参数个数查找方法（避免写死声明类型）。 */
    private static Method findMethod(Class<?> type, String name, int paramCount) {
        Class<?> k = type;
        while (k != null) {
            for (Method m : k.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == paramCount) {
                    return m;
                }
            }
            k = k.getSuperclass();
        }
        return null;
    }

    /** 在类及其父类中按名字查找字段。 */
    private static Field findField(Class<?> type, String name) {
        Class<?> k = type;
        while (k != null) {
            try {
                return k.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                k = k.getSuperclass();
            }
        }
        return null;
    }

    /** 选择参数类型全部匹配的构造器；{@code null} 元素表示“任意类型”。 */
    private static Constructor<?> findCtor(Class<?> type, Class<?>... wanted) {
        for (Constructor<?> c : type.getConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length != wanted.length) {
                continue;
            }
            boolean ok = true;
            for (int i = 0; i < p.length; i++) {
                if (wanted[i] != null && !wanted[i].isAssignableFrom(p[i])) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return c;
            }
        }
        return null;
    }

    /** 按声明类型构造默认实参（boolean→true、int→0、其余→null）。 */
    private static Object defaultValueFor(Class<?> t) {
        if (t == boolean.class) {
            return Boolean.TRUE;
        }
        if (t == int.class) {
            return 0;
        }
        if (t == long.class) {
            return 0L;
        }
        if (t == float.class) {
            return 0f;
        }
        if (t == double.class) {
            return 0d;
        }
        if (t == short.class) {
            return (short) 0;
        }
        if (t == byte.class) {
            return (byte) 0;
        }
        if (t == char.class) {
            return (char) 0;
        }
        return null;
    }

    // ==================== 皮肤解析（与生成解耦，绝不同步阻塞主线程） ====================

    /** 已解析完成的皮肤档案缓存：skinName(lower) -> PlayerProfile（含 textures） */
    private static final java.util.Map<String, PlayerProfile> SKIN_READY = new java.util.concurrent.ConcurrentHashMap<>();
    /** 正在异步解析中的皮肤名，避免同一皮肤并发重复回源 */
    private static final java.util.Set<String> SKIN_PENDING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 取皮肤档案：<b>只读缓存，绝不发起网络请求</b>。
     *
     * <p>26.2 的旧实现直接在主线程 {@code complete(true,true)} 走 Mojang 会话服务器，
     * 网络卡顿时会阻塞服务端主线程（用户日志里正是 {@code Read timed out} 卡在
     * {@code resolveSkinProfile}）；本方法只做内存查询，未命中返回 null，
     * 由 {@link #ensureSkinResolved} 在异步线程回源。</p>
     */
    private static PlayerProfile cachedSkin(String skinName) {
        if (skinName == null || skinName.isBlank()) {
            return null;
        }
        PlayerProfile ready = SKIN_READY.get(skinName.toLowerCase(java.util.Locale.ROOT));
        return (ready != null && ready.hasTextures()) ? ready : null;
    }

    /**
     * 确保皮肤已解析：命中缓存直接回调；否则异步回源，完成后回主线程应用。
     *
     * <p>严格遵守“皮肤失败不影响假人本体”——任何异常都只记日志。</p>
     */
    private static void ensureSkinResolved(String skinName, java.util.function.Consumer<PlayerProfile> onReady) {
        if (skinName == null || skinName.isBlank()) {
            return;
        }
        final String key = skinName.toLowerCase(java.util.Locale.ROOT);
        PlayerProfile ready = cachedSkin(skinName);
        if (ready != null) {
            onReady.accept(ready);
            return;
        }
        if (!SKIN_PENDING.add(key)) {
            return; // 已有同皮肤的解析在途
        }
        final MiragEdgeDummy plugin = MiragEdgeDummy.getInstance();
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            PlayerProfile resolved = null;
            try {
                resolved = resolveSkinOnline(skinName);
            } catch (Throwable t) {
                plugin.getLogger().log(Level.FINE, "皮肤异步解析异常（保持默认皮肤）: " + t.getMessage());
            } finally {
                SKIN_PENDING.remove(key);
            }
            final PlayerProfile result = resolved;
            if (result == null) {
                return;
            }
            SKIN_READY.put(key, result);
            if (!plugin.isEnabled()) {
                return;
            }
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                try {
                    onReady.accept(result);
                } catch (Throwable t) {
                    plugin.getLogger().log(Level.FINE, "皮肤应用失败（保持默认皮肤）: " + t.getMessage());
                }
            });
        });
    }

    /**
     * 在异步线程解析皮肤纹理（允许网络请求，因此绝不能在主线程调用）：
     * 本地缓存优先，其次在线回源。
     */
    private static PlayerProfile resolveSkinOnline(String skinName) {
        PlayerProfile pp = Bukkit.createProfile(skinName);
        if (pp == null) {
            return null;
        }
        // 1) 本地档案缓存（true = 必须带纹理，旧实现传 false 会导致皮肤丢失）
        try {
            if (pp.completeFromCache(true, false) && pp.hasTextures()) {
                return pp;
            }
        } catch (Throwable ignored) {
            // 继续尝试在线
        }
        // 2) 在线回源（Mojang API；仅在异步线程执行）
        try {
            if (pp.complete(true, true) && pp.hasTextures()) {
                return pp;
            }
        } catch (Throwable ignored) {
            // 在线不可用：放弃皮肤
        }
        return null;
    }

    // ==================== 对外入口 ====================

    /**
     * 在世界中生成一个玩家 NPC 假人。
     *
     * @return Bukkit {@link Player} 实体；失败返回 null（调用方回退盔甲架）
     */
    public static Player spawn(World world, Location location, String skinName) {
        // 官方 API 在某些构建上可用则优先（实测 26.2/26.3 不可用，保留以免未来构建开放）
        Player official = spawnOfficial(world, location);
        if (official != null) {
            applySkinAsync(official, skinName);
            broadcastSpawnPackets(official);
            return official;
        }
        return spawnReflected(world, location, skinName);
    }

    /** 官方 API 不可用提示只打印一次（每次放置都打印会被误认为报错）。 */
    private static volatile boolean officialUnavailableLogged = false;

    /**
     * 官方 API：{@code world.spawn(loc, Player.class, ...)}。
     * 26.3 实测抛 {@code Cannot spawn an entity for org.bukkit.entity.Player}——
     * CraftEntityTypes 给 PLAYER 的 spawnFunction 为 null，属服务端未开放官方玩家 NPC。
     */
    private static Player spawnOfficial(World world, Location location) {
        try {
            Player npc = world.spawn(location, Player.class, CreatureSpawnEvent.SpawnReason.CUSTOM, false, null);
            if (npc != null) {
                return npc;
            }
        } catch (Throwable e) {
            if (!officialUnavailableLogged) {
                officialUnavailableLogged = true;
                // 正常现象，非报错：该构建未开放官方玩家 NPC API，自动改用 NMS 真实玩家实体方案
                MiragEdgeDummy.getInstance().getLogger().info(
                        "当前服务端构建不支持官方玩家 NPC API（正常现象，非报错），"
                                + "已自动使用开源 NPC 插件同款的 NMS 真实玩家实体方案生成假人。");
            }
        }
        return null;
    }

    /**
     * NMS 反射生成真实 ServerPlayer 并加入世界。
     * 任一步失败都会安全清理并返回 null。
     */
    private static Player spawnReflected(World world, Location location, String skinName) {
        String stage = "1.handle";
        Object serverPlayer = null;
        boolean added = false;
        try {
            // ---- 1. 基础句柄 ----
            Class<?> minecraftServerClass = Class.forName("net.minecraft.server.MinecraftServer");
            Class<?> serverLevelClass = Class.forName("net.minecraft.server.level.ServerLevel");
            Class<?> serverPlayerClass = Class.forName("net.minecraft.server.level.ServerPlayer");
            Class<?> gameProfileClass = Class.forName("com.mojang.authlib.GameProfile");

            Object nmsServer = null;
            try {
                nmsServer = minecraftServerClass.getMethod("getServer").invoke(null);
            } catch (Throwable ignored) {
                // 兜底：CraftServer.getServer()
                nmsServer = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
            }
            Object nmsWorld = world.getClass().getMethod("getHandle").invoke(world);

            stage = "2.profile";
            // ---- 2. GameProfile（随机 UUID 不占真实玩家身份） ----
            String profileName = (skinName != null && !skinName.isBlank()) ? skinName.trim() : "Dummy";
            Object gameProfile = gameProfileClass.getConstructor(UUID.class, String.class)
                    .newInstance(UUID.randomUUID(), profileName);
            // 皮肤：只用已解析好的缓存（不在此处发起网络请求，避免阻塞主线程）
            applyTexturesToProfile(gameProfile, cachedSkin(skinName));

            stage = "3.clientinfo";
            // ---- 3. ClientInformation（26.1+ 位于 server.level）----
            //      皮肤层不能按写死的 entity-data id 写入：实测 26.2 与 26.3 的
            //      DATA_PLAYER_MODE_CUSTOMISATION 实际 id 都是 16，而 id 17 是
            //      DATA_PLAYER_ABSORPTION_ID(Float)——旧代码写死 17 既不生效、又污染吸收值字段。
            //      改为构造 modelCustomisation=127 的 ClientInformation——
            //      ServerPlayer 构造函数内部会把它写进正确的槽位（实测槽位 id=16 得到 127）。
            Class<?> ciClass = findClass(
                    "net.minecraft.server.level.ClientInformation",
                    "net.minecraft.server.network.ClientInformation");
            Object clientInformation = null;
            if (ciClass != null) {
                try {
                    clientInformation = ciClass.getMethod("createDefault").invoke(null);
                    clientInformation = withSkinLayers(clientInformation);
                } catch (Throwable ignored) {
                    clientInformation = null;
                }
            }

            stage = "4.construct";
            // ---- 4. ServerPlayer 构造：4 参（含 ClientInformation）→ 3 参（更老版本） ----
            Object player;
            if (ciClass != null && clientInformation != null) {
                player = serverPlayerClass
                        .getConstructor(minecraftServerClass, serverLevelClass, gameProfileClass, ciClass)
                        .newInstance(nmsServer, nmsWorld, gameProfile, clientInformation);
            } else {
                player = serverPlayerClass
                        .getConstructor(minecraftServerClass, serverLevelClass, gameProfileClass)
                        .newInstance(nmsServer, nmsWorld, gameProfile);
            }
            serverPlayer = player;

            // 构造后写回 gameProfile 字段兜底（个别版本构造函数不落字段，会导致皮肤/名字丢失）
            try {
                Field gpField = findField(serverPlayerClass, "gameProfile");
                if (gpField != null) {
                    gpField.setAccessible(true);
                    gpField.set(player, gameProfile);
                }
            } catch (Throwable ignored) {
                // 依赖构造函数本身
            }

            stage = "5.fakeconn";
            // ---- 5. 伪造连接：没有它 ServerPlayer.tick 的 clientLoadTimeout 会空指针 ----
            wireFakeConnection(serverPlayerClass, player, nmsServer, gameProfile, ciClass, clientInformation);

            stage = "6.skinlayers";
            // ---- 6. 皮肤层兜底：仅当 ClientInformation 路径不可用（老版本 3 参构造）时，
            //      才退回按字段名写 DATA_PLAYER_MODE_CUSTOMISATION（不再写死 id 数字——
            //      id 17 在 26.2/26.3 都是 DATA_PLAYER_ABSORPTION_ID(Float)，写错会污染字段）----
            if (ciClass == null || clientInformation == null) {
                applySkinLayersByField(player);
            }

            stage = "7.addworld";
            // ---- 7. 定位并加入世界 ----
            serverPlayerClass.getMethod("setPos", double.class, double.class, double.class)
                    .invoke(player, location.getX(), location.getY(), location.getZ());
            try {
                serverPlayerClass.getMethod("setYRot", float.class).invoke(player, location.getYaw());
            } catch (Throwable ignored) {
                // 部分版本方法名漂移，旋转非关键
            }
            try {
                serverPlayerClass.getMethod("setXRot", float.class).invoke(player, location.getPitch());
            } catch (Throwable ignored) {
                // 同上
            }

            Class<?> entityClass = Class.forName("net.minecraft.world.entity.Entity");
            serverLevelClass.getMethod("addFreshEntity", entityClass).invoke(nmsWorld, player);
            added = true;

            stage = "8.bukkit";
            // ---- 8. 取 Bukkit Player ----
            Object bukkitObj = serverPlayerClass.getMethod("getBukkitEntity").invoke(player);
            if (!(bukkitObj instanceof Player bukkitPlayer)) {
                safeDiscard(player, serverPlayerClass);
                return null;
            }

            stage = "9.spawnpackets";
            // ---- 9. 手动广播生成包（不依赖实体追踪器，Leaf+Moonrise 下假玩家可能不被广播）----
            broadcastSpawnPackets(bukkitPlayer);

            // ---- 10. 皮肤异步补齐（命中缓存立即，未命中回源后刷新）----
            applySkinAsync(bukkitPlayer, skinName);

            return bukkitPlayer;
        } catch (Throwable e) {
            // 清理半成品实体，避免世界残留
            if (serverPlayer != null) {
                safeDiscard(serverPlayer, serverPlayer.getClass());
            }
            MiragEdgeDummy.getInstance().getLogger().log(Level.WARNING,
                    "NMS 反射生成玩家 NPC 失败（步骤 " + stage + "）"
                            + (added ? "" : "，实体未加入世界")
                            + "，将回退盔甲架: " + e, e);
            return null;
        }
    }

    /** 丢弃半成品 ServerPlayer（失败路径清理，避免世界残留假实体）。 */
    private static void safeDiscard(Object serverPlayer, Class<?> serverPlayerClass) {
        try {
            serverPlayerClass.getMethod("discard").invoke(serverPlayer);
        } catch (Throwable ignored) {
            // 尽力而为
        }
    }

    /**
     * 伪造网络连接：{@code Connection(CLIENTBOUND)} + EmbeddedChannel 填 {@code channel} +
     * {@code CommonListenerCookie.createInitial} + {@code ServerGamePacketListenerImpl}，
     * 最后写回 {@code ServerPlayer.connection} 字段。
     */
    private static void wireFakeConnection(Class<?> serverPlayerClass, Object player, Object nmsServer,
                                           Object gameProfile, Class<?> ciClass, Object clientInformation) {
        try {
            Class<?> packetFlowClass = findClass("net.minecraft.network.protocol.PacketFlow");
            Class<?> connectionClass = findClass(
                    "net.minecraft.network.Connection",
                    "net.minecraft.network.NetworkManager");
            if (packetFlowClass == null || connectionClass == null) {
                return;
            }
            Object clientbound = packetFlowClass.getField("CLIENTBOUND").get(null);
            Object connection = connectionClass.getConstructor(packetFlowClass).newInstance(clientbound);

            // netty channel：实体移除/断开时会调用 channel.close，空 channel 会 NPE
            try {
                Field channelField = findField(connectionClass, "channel");
                if (channelField != null) {
                    channelField.setAccessible(true);
                    Class<?> embedded = Class.forName("io.netty.channel.embedded.EmbeddedChannel");
                    channelField.set(connection, embedded.getConstructor().newInstance());
                }
            } catch (Throwable ignored) {
                // channel 注入失败不阻塞生成（移除时可能有风险）
            }

            Class<?> cookieClass = findClass("net.minecraft.server.network.CommonListenerCookie");
            Class<?> listenerClass = findClass("net.minecraft.server.network.ServerGamePacketListenerImpl");
            if (cookieClass == null || listenerClass == null) {
                return;
            }
            // Paper 的 CommonListenerCookie 是打过补丁的 record，用官方静态工厂最稳
            Object cookie = null;
            try {
                Method initial = findMethod(cookieClass, "createInitial", 2);
                if (initial != null) {
                    initial.setAccessible(true);
                    cookie = initial.invoke(null, gameProfile, Boolean.FALSE);
                }
            } catch (Throwable ignored) {
                cookie = null;
            }
            if (cookie == null) {
                // 兜底：按声明类型扫描 4 参构造（旧版/未打补丁服务端）
                Constructor<?> c = findCtor(cookieClass, Class.forName("com.mojang.authlib.GameProfile"),
                        int.class, ciClass, boolean.class);
                if (c != null) {
                    cookie = c.newInstance(gameProfile, 0, clientInformation, Boolean.FALSE);
                }
            }
            if (cookie == null) {
                return;
            }

            Constructor<?> listenerCtor = findCtor(listenerClass,
                    Class.forName("net.minecraft.server.MinecraftServer"), connectionClass,
                    serverPlayerClass, cookieClass);
            if (listenerCtor == null) {
                return;
            }
            Object listener = listenerCtor.newInstance(nmsServer, connection, player, cookie);

            Field connField = findField(serverPlayerClass, "connection");
            if (connField != null) {
                connField.setAccessible(true);
                connField.set(player, listener);
            }
        } catch (Throwable ignored) {
            // 伪造连接失败不阻断生成（但实体 tick 可能空指针，由外层捕获）
        }
    }

    /**
     * 返回 modelCustomisation = 127 的 ClientInformation 副本（全部皮肤层可见）。
     *
     * <p><b>关键修复</b>：旧实现在实体生成后按写死的 entity-data <b>id 17</b> 写皮肤层字节。
     * 但实测（26.2 与 26.3 一致）{@code DATA_PLAYER_MODE_CUSTOMISATION} 的实际 id 是 <b>16</b>，
     * 而 id 17 是 {@code DATA_PLAYER_ABSORPTION_ID}（<b>Float</b>）——继续写 17
     * 既不会生效、又会污染吸收值字段。</p>
     *
     * <p>稳健做法：{@code ClientInformation} 是 record，其 {@code modelCustomisation}
     * 分量由 {@code ServerPlayer} 构造函数内部写进<b>正确的</b> accessor 槽位；
     * 因此这里构造一份 {@code modelCustomisation=127} 的副本传入即可，
     * 完全不依赖任何硬编码 id（未来 id 再变也不会失效）。</p>
     *
     * <p>用 record 的规范构造器 + 访问器逐个复制，兼容分量增删（不按固定参数个数写死）。</p>
     */
    private static Object withSkinLayers(Object clientInformation) {
        try {
            Class<?> ci = clientInformation.getClass();
            if (!ci.isRecord()) {
                return clientInformation;
            }
            java.lang.reflect.RecordComponent[] comps = ci.getRecordComponents();
            Class<?>[] types = new Class<?>[comps.length];
            Object[] values = new Object[comps.length];
            boolean found = false;
            for (int i = 0; i < comps.length; i++) {
                types[i] = comps[i].getType();
                Object v = comps[i].getAccessor().invoke(clientInformation);
                if ("modelCustomisation".equals(comps[i].getName())) {
                    v = 127;   // 1.21/26.x：皮肤层位掩码全开
                    found = true;
                }
                values[i] = v;
            }
            if (!found) {
                return clientInformation;
            }
            Constructor<?> canonical = ci.getDeclaredConstructor(types);
            canonical.setAccessible(true);
            return canonical.newInstance(values);
        } catch (Throwable ignored) {
            // 失败则沿用默认（仅少外层贴图）
            return clientInformation;
        }
    }

    /**
     * 旧版（无 ClientInformation 的 3 参构造）兜底：按<b>字段名</b>
     * {@code DATA_PLAYER_MODE_CUSTOMISATION} 取真实 accessor 再写 127，
     * 绝不写死 id 数字。
     */
    private static void applySkinLayersByField(Object player) {
        try {
            // 1) 从 ServerPlayer / 父类按名字取真实 accessor 静态字段
            Class<?> accessorClass = findClass(
                    "net.minecraft.network.syncher.EntityDataAccessor",
                    "net.minecraft.network.sync.EntityDataAccessor");
            if (accessorClass == null) {
                return;
            }
            Field accessorField = null;
            Class<?> k = player.getClass();
            while (k != null && accessorField == null) {
                try {
                    accessorField = k.getField("DATA_PLAYER_MODE_CUSTOMISATION");
                } catch (NoSuchFieldException e) {
                    k = k.getSuperclass();
                }
            }
            if (accessorField == null) {
                return;
            }
            Object accessor = accessorField.get(null);
            if (accessor == null) {
                return;
            }
            // 2) 写入
            Method getEntityData = findMethod(player.getClass(), "getEntityData", 0);
            if (getEntityData == null) {
                return;
            }
            Object entityData = getEntityData.invoke(player);
            Method set = findMethod(entityData.getClass(), "set", 2);
            if (set == null) {
                return;
            }
            set.setAccessible(true);
            set.invoke(entityData, accessor, (byte) 127);
        } catch (Throwable ignored) {
            // 皮肤层失败只影响外层贴图，不影响假人本体
        }
    }

    /** 把已解析的纹理写入 GameProfile 的 properties。 */
    private static void applyTexturesToProfile(Object gameProfile, PlayerProfile profile) {
        if (profile == null || !profile.hasTextures()) {
            return;
        }
        try {
            Class<?> propertyClass = Class.forName("com.mojang.authlib.properties.Property");
            Constructor<?> propCtor = propertyClass.getConstructor(String.class, String.class, String.class);
            Object properties = invokeProfileAccessor(gameProfile, "properties", "getProperties");
            if (properties == null) {
                return;
            }
            Method putMethod;
            try {
                putMethod = properties.getClass().getMethod("put", String.class, propertyClass);
            } catch (NoSuchMethodException noPut) {
                putMethod = properties.getClass().getMethod("put", Object.class, Object.class);
            }
            for (ProfileProperty prop : profile.getProperties()) {
                Object property = propCtor.newInstance(prop.getName(), prop.getValue(), prop.getSignature());
                putMethod.invoke(properties, "textures", property);
            }
        } catch (Throwable ignored) {
            // 皮肤失败不影响生成
        }
    }

    /**
     * 异步套用皮肤（命中缓存立即；未命中回源后刷新）。
     * 26.2 旧实现会在主线程同步回源，网络卡顿时阻塞服务端（用户日志的 Read timed out 根因）。
     */
    private static void applySkinAsync(Player npc, String skinName) {
        if (skinName == null || skinName.isBlank()) {
            return;
        }
        PlayerProfile cached = cachedSkin(skinName);
        if (cached != null) {
            setProfileOnNpc(npc, cached);
            return;
        }
        ensureSkinResolved(skinName, profile -> {
            if (npc.isValid()) {
                setProfileOnNpc(npc, profile);
            }
        });
    }

    /** 把皮肤写到实体并重播信息包，让客户端刷新皮肤。 */
    private static void setProfileOnNpc(Player npc, PlayerProfile profile) {
        try {
            npc.setPlayerProfile(profile);
            broadcastSkinRefresh(npc);
        } catch (Throwable t) {
            MiragEdgeDummy.getInstance().getLogger()
                    .log(Level.FINE, "应用皮肤失败（保持默认皮肤）: " + t.getMessage());
        }
    }

    // ============ 通用工具 ============

    /**
     * authlib 7+ 的 GameProfile 是 record（访问器 {@code id()/name()/properties()}），
     * 旧版是 {@code getId()/getProperties()}。按候选名逐个尝试，找到谁用谁。
     */
    private static Object invokeProfileAccessor(Object profile, String... names) {
        for (String name : names) {
            try {
                Method m = profile.getClass().getMethod(name);
                return m.invoke(profile);
            } catch (Throwable ignored) {
                // 试下一个
            }
        }
        return null;
    }

    /**
     * 安全移除假人实体：Player 类型走 NMS {@code discard()}——Bukkit 的
     * {@code CraftPlayer.remove()} 会抛 UnsupportedOperationException（要求 kickPlayer）；
     * 其他实体走普通 remove()。
     */
    public static void removeEntity(Entity entity) {
        if (entity == null) {
            return;
        }
        if (entity instanceof Player) {
            try {
                Object handle = entity.getClass().getMethod("getHandle").invoke(entity);
                Method discard = findMethod(handle.getClass(), "discard", 0);
                if (discard != null) {
                    discard.setAccessible(true);
                    discard.invoke(handle);
                    return;
                }
            } catch (Throwable ignored) {
                // 落到普通 remove
            }
        }
        try {
            entity.remove();
        } catch (UnsupportedOperationException ignored) {
            // 玩家实体兜底失败：调用方已保证后续状态一致
        }
    }

    // ============ 手动渲染包广播（不依赖实体追踪器） ============

    /** 向所有在线玩家发送假人的完整生成包序列。 */
    public static void broadcastSpawnPackets(Player npc) {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            sendSpawnPacketsTo(npc, viewer);
        }
    }

    /**
     * 向单个客户端发送完整生成包序列：玩家信息（皮肤/名字）+ 摘除 Tab + 实体生成 + 元数据。
     */
    public static void sendSpawnPacketsTo(Player npc, Player viewer) {
        try {
            Object info = buildProfileInfoPacket(npc, null);
            if (info != null) {
                sendPacketTo(viewer, info);
            }
            Object unlist = buildUnlistPacket(npc);
            if (unlist != null) {
                sendPacketTo(viewer, unlist);
            }
            Object spawn = buildAddEntityPacket(npc);
            if (spawn != null) {
                sendPacketTo(viewer, spawn);
            }
            Object meta = buildMetadataPacket(npc);
            if (meta != null) {
                sendPacketTo(viewer, meta);
            }
        } catch (Throwable e) {
            MiragEdgeDummy.getInstance().getLogger()
                    .log(Level.WARNING, "广播假人生成包失败（客户端可能看不到假人）: " + e);
        }
    }

    /** 皮肤刷新：只重发信息包与元数据，不重新生成实体。 */
    public static void broadcastSkinRefresh(Player npc) {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            try {
                Object info = buildProfileInfoPacket(npc, null);
                if (info != null) {
                    sendPacketTo(viewer, info);
                }
                Object meta = buildMetadataPacket(npc);
                if (meta != null) {
                    sendPacketTo(viewer, meta);
                }
            } catch (Throwable ignored) {
                // 单个 viewer 失败不影响其他
            }
        }
    }

    /**
     * 名字标签更新（玩家实体头顶名字来自 Team/PlayerInfo，而非 metadata customName）：
     * 更新 listName 字段 + Team 包 + 信息包 + 摘除 Tab + 元数据。
     */
    public static void broadcastNameUpdate(Player npc, String legacyName) {
        try {
            Object handle = npc.getClass().getMethod("getHandle").invoke(npc);

            // listName（头顶显示名）：Adventure → NMS Component
            Object nmsComponent = toNmsComponent(legacyName);
            if (nmsComponent != null) {
                try {
                    Field listNameField = findField(handle.getClass(), "listName");
                    if (listNameField != null) {
                        listNameField.setAccessible(true);
                        listNameField.set(handle, nmsComponent);
                    }
                } catch (Throwable ignored) {
                    // 名字仍由 Team 包提供
                }
            }

            // Team 包（头顶名）+ 信息包（UPDATE_DISPLAY_NAME）+ 摘除 Tab + 元数据
            Object teamPacket = buildTeamPacket(npc, legacyName);
            for (Player viewer : Bukkit.getOnlinePlayers()) {
                try {
                    if (teamPacket != null) {
                        sendPacketTo(viewer, teamPacket);
                    }
                    Object info = buildProfileInfoPacket(npc, legacyName);
                    if (info != null) {
                        sendPacketTo(viewer, info);
                    }
                    Object unlist = buildUnlistPacket(npc);
                    if (unlist != null) {
                        sendPacketTo(viewer, unlist);
                    }
                    Object meta = buildMetadataPacket(npc);
                    if (meta != null) {
                        sendPacketTo(viewer, meta);
                    }
                } catch (Throwable ignored) {
                    // 单个 viewer 失败不影响其他
                }
            }
        } catch (Throwable e) {
            MiragEdgeDummy.getInstance().getLogger()
                    .log(Level.WARNING, "更新假人名字标签失败: " + e.getMessage());
        }
    }

    /** Adventure → NMS Component（PaperAdventure 桥）。 */
    private static Object toNmsComponent(String legacyText) {
        if (legacyText == null) {
            return null;
        }
        try {
            net.kyori.adventure.text.Component adv =
                    net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
                            .legacySection().deserialize(legacyText);
            Class<?> paperAdventure = Class.forName("io.papermc.paper.adventure.PaperAdventure");
            return paperAdventure.getMethod("asVanilla", net.kyori.adventure.text.Component.class)
                    .invoke(null, adv);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 广播 Team 包（头顶名字）。 */
    public static void broadcastTeamPacket(Player npc, String legacyName) {
        Object packet = buildTeamPacket(npc, legacyName);
        if (packet == null) {
            return;
        }
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            try {
                sendPacketTo(viewer, packet);
            } catch (Throwable ignored) {
                // 单个失败不影响其他
            }
        }
    }

    /** 向单个客户端发送 Team 包（玩家进服补发头顶名字）。 */
    public static void sendTeamPacketTo(Player npc, Player viewer, String legacyName) {
        Object packet = buildTeamPacket(npc, legacyName);
        if (packet == null) {
            return;
        }
        try {
            sendPacketTo(viewer, packet);
        } catch (Throwable ignored) {
            // 尽力而为
        }
    }

    /**
     * 构造 Team 包：prefix = 显示名，nameTagVisibility=ALWAYS、collision=NEVER，
     * 成员 = profile 名（客户端按名字匹配实体）。
     */
    private static Object buildTeamPacket(Player npc, String legacyName) {
        try {
            Object handle = npc.getClass().getMethod("getHandle").invoke(npc);
            Class<?> componentClass = Class.forName("net.minecraft.network.chat.Component");
            Class<?> scoreboardClass = Class.forName("net.minecraft.world.scores.Scoreboard");
            Class<?> teamClass = Class.forName("net.minecraft.world.scores.PlayerTeam");
            Class<?> visibilityClass = Class.forName("net.minecraft.world.scores.Team$Visibility");
            Class<?> collisionClass = Class.forName("net.minecraft.world.scores.Team$CollisionRule");

            Object scoreboard = scoreboardClass.getConstructor().newInstance();
            String teamName = "dummy-" + npc.getUniqueId().toString().substring(0, 8);
            Object team = teamClass.getConstructor(scoreboardClass, String.class)
                    .newInstance(scoreboard, teamName);

            // 成员：profile 名（客户端按名字匹配实体）
            String profileName = null;
            try {
                Field gpField = findField(handle.getClass(), "gameProfile");
                if (gpField != null) {
                    gpField.setAccessible(true);
                    Object profile = gpField.get(handle);
                    if (profile != null) {
                        Object name = invokeProfileAccessor(profile, "name", "getName");
                        profileName = name == null ? null : name.toString();
                    }
                }
            } catch (Throwable ignored) {
                // 退化为 Bukkit 名
            }
            if (profileName == null) {
                profileName = npc.getName();
            }

            @SuppressWarnings("unchecked")
            java.util.Collection<String> players =
                    (java.util.Collection<String>) teamClass.getMethod("getPlayers").invoke(team);
            if (players != null) {
                players.clear();
                players.add(profileName);
            }

            Object prefix = toNmsComponent(legacyName);
            if (prefix != null) {
                teamClass.getMethod("setPlayerPrefix", componentClass).invoke(team, prefix);
            }

            // 显示规则：ALWAYS / NEVER
            Object always = null;
            for (Object c : (Object[]) visibilityClass.getMethod("values").invoke(null)) {
                if ("ALWAYS".equals(c.toString())) {
                    always = c;
                    break;
                }
            }
            if (always != null) {
                teamClass.getMethod("setNameTagVisibility", visibilityClass).invoke(team, always);
            }
            Object never = null;
            for (Object c : (Object[]) collisionClass.getMethod("values").invoke(null)) {
                if ("NEVER".equals(c.toString())) {
                    never = c;
                    break;
                }
            }
            if (never != null) {
                teamClass.getMethod("setCollisionRule", collisionClass).invoke(team, never);
            }

            Class<?> packetClass = Class.forName("net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket");
            return packetClass.getMethod("createAddOrModifyPacket", teamClass, boolean.class)
                    .invoke(null, team, Boolean.FALSE);
        } catch (Throwable e) {
            MiragEdgeDummy.getInstance().getLogger()
                    .log(Level.WARNING, "构建假人 Team 包失败（头顶名字可能不显示）: " + e.getMessage());
            return null;
        }
    }

    /** 构造 updateListed(uuid,false)：把假人从 Tab 玩家列表摘除。 */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Object buildUnlistPacket(Player npc) {
        try {
            Class<?> packetClass = Class.forName("net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket");
            try {
                return packetClass.getMethod("updateListed", UUID.class, boolean.class)
                        .invoke(null, npc.getUniqueId(), Boolean.FALSE);
            } catch (NoSuchMethodException noFactory) {
                // 旧版本兜底：EnumSet(UPDATE_LISTED) + Entry(UUID,false) + (EnumSet,List) 构造
                Class<?> actionClass = Class.forName(
                        "net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket$Action");
                Class<?> entryClass = Class.forName(
                        "net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket$Entry");
                Object updateListed = null;
                for (Object constant : (Object[]) actionClass.getMethod("values").invoke(null)) {
                    if ("UPDATE_LISTED".equals(constant.toString())) {
                        updateListed = constant;
                        break;
                    }
                }
                if (updateListed == null) {
                    return null;
                }
                Constructor<?> entryCtor = findCtor(entryClass, UUID.class, boolean.class);
                if (entryCtor == null) {
                    return null;
                }
                Object entry = entryCtor.newInstance(npc.getUniqueId(), Boolean.FALSE);
                Constructor<?> packetCtor = findCtor(packetClass, EnumSet.class, List.class);
                if (packetCtor == null) {
                    return null;
                }
                return packetCtor.newInstance(EnumSet.of((Enum) updateListed), List.of(entry));
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 手动广播瞬移包（回弹期间追踪器不同步时的兜底）。 */
    public static void broadcastTeleport(Player npc) {
        try {
            Location loc = npc.getLocation();
            Class<?> vecClass = Class.forName("net.minecraft.world.phys.Vec3");
            Object pos = vecClass.getConstructor(double.class, double.class, double.class)
                    .newInstance(loc.getX(), loc.getY(), loc.getZ());
            Object delta = vecClass.getField("ZERO").get(null);
            Class<?> pmrClass = Class.forName("net.minecraft.world.entity.PositionMoveRotation");
            Object pmr = pmrClass.getConstructor(vecClass, vecClass, float.class, float.class)
                    .newInstance(pos, delta, loc.getYaw(), loc.getPitch());
            Class<?> tpClass = Class.forName("net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket");
            Object packet = tpClass.getConstructor(int.class, pmrClass, java.util.Set.class, boolean.class)
                    .newInstance(npc.getEntityId(), pmr, java.util.Set.of(), Boolean.FALSE);
            for (Player viewer : Bukkit.getOnlinePlayers()) {
                try {
                    sendPacketTo(viewer, packet);
                } catch (Throwable ignored) {
                    // 单个失败不影响其他
                }
            }
        } catch (Throwable ignored) {
            // 瞬移包失败由追踪器兜底
        }
    }

    /** 手动广播装备包（穿/取装备后调用）。 */
    public static void broadcastEquipment(Player npc) {
        try {
            Class<?> craftItemStack = Class.forName("org.bukkit.craftbukkit.inventory.CraftItemStack");
            Method asNMSCopy = craftItemStack.getMethod("asNMSCopy", org.bukkit.inventory.ItemStack.class);
            // CraftEquipmentSlot 包名跨版本漂移：26.2+ 在 craftbukkit 根包，旧版在 inventory 子包
            Class<?> craftEquipSlot = findClass(
                    "org.bukkit.craftbukkit.CraftEquipmentSlot",
                    "org.bukkit.craftbukkit.inventory.CraftEquipmentSlot");
            if (craftEquipSlot == null) {
                return;
            }
            Method getNMS = craftEquipSlot.getMethod("getNMS", org.bukkit.inventory.EquipmentSlot.class);
            Class<?> pairClass = Class.forName("com.mojang.datafixers.util.Pair");
            Method pairOf = pairClass.getMethod("of", Object.class, Object.class);

            org.bukkit.inventory.EntityEquipment eq = npc.getEquipment();
            List<Object> pairs = new ArrayList<>();
            if (eq != null) {
                for (org.bukkit.inventory.EquipmentSlot slot : org.bukkit.inventory.EquipmentSlot.values()) {
                    org.bukkit.inventory.ItemStack item = eq.getItem(slot);
                    if (item == null) {
                        item = new org.bukkit.inventory.ItemStack(org.bukkit.Material.AIR);
                    }
                    Object nmsSlot = getNMS.invoke(null, slot);
                    Object nmsItem = asNMSCopy.invoke(null, item);
                    pairs.add(pairOf.invoke(null, nmsSlot, nmsItem));
                }
            }
            Class<?> eqPacketClass = Class.forName("net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket");
            Object packet = eqPacketClass.getConstructor(int.class, List.class)
                    .newInstance(npc.getEntityId(), pairs);
            for (Player viewer : Bukkit.getOnlinePlayers()) {
                try {
                    sendPacketTo(viewer, packet);
                } catch (Throwable ignored) {
                    // 单个失败不影响其他
                }
            }
        } catch (Throwable ignored) {
            // 装备包失败由追踪器兜底
        }
    }

    /** 手动广播移除实体包 + 玩家信息移除包。 */
    public static void broadcastRemovePackets(Player npc) {
        try {
            Class<?> rmClass = Class.forName("net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket");
            Object packet = rmClass.getConstructor(int[].class)
                    .newInstance((Object) new int[]{npc.getEntityId()});
            for (Player viewer : Bukkit.getOnlinePlayers()) {
                try {
                    sendPacketTo(viewer, packet);
                } catch (Throwable ignored) {
                    // 单个失败不影响其他
                }
            }
        } catch (Throwable ignored) {
            // 由追踪器兜底
        }
        broadcastProfileRemove(npc);
    }

    /** 构造 ClientboundAddEntityPacket（11 参，26.3 实测未变）。 */
    private static Object buildAddEntityPacket(Player npc) throws Exception {
        Object handle = npc.getClass().getMethod("getHandle").invoke(npc);
        Class<?> addPacketClass = Class.forName("net.minecraft.network.protocol.game.ClientboundAddEntityPacket");
        Class<?> entityTypeClass = Class.forName("net.minecraft.world.entity.EntityType");
        Class<?> vecClass = Class.forName("net.minecraft.world.phys.Vec3");
        Object zero = vecClass.getField("ZERO").get(null);
        Object type = handle.getClass().getMethod("getType").invoke(handle);
        Location loc = npc.getLocation();
        Constructor<?> ctor = addPacketClass.getConstructor(
                int.class, UUID.class, double.class, double.class, double.class,
                float.class, float.class, entityTypeClass, int.class, vecClass, double.class);
        return ctor.newInstance(npc.getEntityId(), npc.getUniqueId(),
                loc.getX(), loc.getY(), loc.getZ(),
                loc.getPitch(), loc.getYaw(), type, 0, zero, loc.getYaw());
    }

    /**
     * 构造 ClientboundSetEntityDataPacket：取 SynchedEntityData 的 itemsById 全量打包。
     *
     * <p>26.x 的 {@code itemsById} 是 {@code DataItem[]}，其 {@code value()} 会返回
     * 可直接入包的 {@code DataValue}（26.3 实测得到 21 个 DataValue）；
     * 优先用 {@code value()}，退化时用 {@code getValue()}。</p>
     */
    private static Object buildMetadataPacket(Player npc) throws Exception {
        Object handle = npc.getClass().getMethod("getHandle").invoke(npc);
        Object entityData = handle.getClass().getMethod("getEntityData").invoke(handle);

        Field itemsById = findField(entityData.getClass(), "itemsById");
        if (itemsById == null) {
            return null;
        }
        itemsById.setAccessible(true);
        Object[] items = (Object[]) itemsById.get(entityData);

        List<Object> values = new ArrayList<>();
        if (items != null) {
            for (Object item : items) {
                if (item == null) {
                    continue;
                }
                // 26.x：DataItem.value() -> DataValue（可直接入包）
                try {
                    Method value = item.getClass().getMethod("value");
                    Object v = value.invoke(item);
                    if (v != null) {
                        values.add(v);
                        continue;
                    }
                } catch (Throwable ignored) {
                    // 试下一个访问器
                }
                // 兜底：DataItem.getValue() 返回原始值（旧版语义）
                try {
                    Method getValue = item.getClass().getMethod("getValue");
                    Object v = getValue.invoke(item);
                    if (v != null) {
                        values.add(v);
                    }
                } catch (Throwable ignored) {
                    // 该条目不可读，跳过
                }
            }
        }

        Class<?> metaPacketClass = Class.forName("net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket");
        return metaPacketClass.getConstructor(int.class, List.class)
                .newInstance(npc.getEntityId(), values);
    }

    // ============ 玩家信息包 ============

    /** 向所有在线客户端广播假人玩家信息（ADD_PLAYER, listed=false）。 */
    public static void broadcastProfileInfo(Player npc) {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            sendProfileInfoTo(npc, viewer);
        }
    }

    /** 向单个客户端发送玩家信息更新包（玩家进服时补发）。 */
    public static void sendProfileInfoTo(Player npc, Player viewer) {
        try {
            Object packet = buildProfileInfoPacket(npc, null);
            if (packet != null) {
                sendPacketTo(viewer, packet);
            }
        } catch (Throwable e) {
            MiragEdgeDummy.getInstance().getLogger()
                    .log(Level.WARNING, "广播假人玩家信息失败（客户端可能看不到假人）: " + e.getMessage());
        }
    }

    /** 移除假人后广播玩家信息移除包，清理客户端残留。 */
    public static void broadcastProfileRemove(Player npc) {
        try {
            Class<?> removeClass = Class.forName("net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket");
            Constructor<?> removeCtor = findCtor(removeClass, List.class);
            if (removeCtor == null) {
                return;
            }
            Object packet = removeCtor.newInstance(List.of(npc.getUniqueId()));
            for (Player viewer : Bukkit.getOnlinePlayers()) {
                try {
                    sendPacketTo(viewer, packet);
                } catch (Throwable ignored) {
                    // 单个失败不影响其他
                }
            }
        } catch (Throwable e) {
            MiragEdgeDummy.getInstance().getLogger()
                    .log(Level.WARNING, "广播假人玩家信息移除失败: " + e.getMessage());
        }
    }

    /**
     * 构造 ClientboundPlayerInfoUpdatePacket；(displayName 非 null 时附带 UPDATE_DISPLAY_NAME)。
     *
     * <p>Entry 构造器按“前 5 参精确匹配 + 其余按声明类型填默认”扫描，
     * 兼容 1.21.x 的 7/8 参与 26.x 的 9 参（26.3 实测为 9 参）。</p>
     */
    private static Object buildProfileInfoPacket(Player npc, String displayNameLegacy) throws Exception {
        Class<?> packetClass = Class.forName("net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket");
        Class<?> actionClass = Class.forName("net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket$Action");
        Class<?> entryClass = Class.forName("net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket$Entry");
        Class<?> gameProfileClass = Class.forName("com.mojang.authlib.GameProfile");
        Class<?> gameTypeClass = Class.forName("net.minecraft.world.level.GameType");

        Object handle = npc.getClass().getMethod("getHandle").invoke(npc);
        Object profile = null;
        try {
            Field gpField = findField(handle.getClass(), "gameProfile");
            if (gpField != null) {
                gpField.setAccessible(true);
                profile = gpField.get(handle);
            }
        } catch (Throwable ignored) {
            // 落到 Bukkit 档案
        }
        if (profile == null) {
            return null;
        }
        Object idObj = invokeProfileAccessor(profile, "id", "getId");
        UUID uuid = (idObj instanceof UUID u) ? u : npc.getUniqueId();

        Object displayNameComponent = displayNameLegacy == null ? null : toNmsComponent(displayNameLegacy);

        Object survival = null;
        try {
            survival = gameTypeClass.getField("SURVIVAL").get(null);
        } catch (Throwable ignored) {
            // 26.x 的 DEFAULT_MODE
        }
        if (survival == null) {
            try {
                survival = gameTypeClass.getField("DEFAULT_MODE").get(null);
            } catch (Throwable ignored) {
                Object[] all = (Object[]) gameTypeClass.getMethod("values").invoke(null);
                survival = all.length > 0 ? all[0] : null;
            }
        }

        // Entry 构造器扫描：前 5 参 (UUID, GameProfile, boolean, int, GameType) 精确匹配
        Constructor<?> entryCtor = null;
        Class<?>[] entryParamTypes = null;
        for (Constructor<?> c : entryClass.getConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length >= 5
                    && p[0] == UUID.class
                    && p[1] == gameProfileClass
                    && p[2] == boolean.class
                    && p[3] == int.class
                    && p[4] == gameTypeClass) {
                entryCtor = c;
                entryParamTypes = p;
                break;
            }
        }
        if (entryCtor == null) {
            throw new IllegalStateException("找不到 ClientboundPlayerInfoUpdatePacket$Entry 构造器");
        }
        Object[] args = new Object[entryParamTypes.length];
        args[0] = uuid;
        args[1] = profile;
        args[2] = Boolean.FALSE;   // listed=false：不占 Tab
        args[3] = 0;               // latency
        args[4] = survival;
        for (int i = 5; i < args.length; i++) {
            Class<?> t = entryParamTypes[i];
            // 第 6 参是 displayName（引用类型）
            if (i == 5 && displayNameComponent != null && t.isAssignableFrom(displayNameComponent.getClass())) {
                args[i] = displayNameComponent;
            } else if (i == 5 && displayNameComponent != null && t.getName().endsWith("Component")) {
                args[i] = displayNameComponent;
            } else {
                args[i] = defaultValueFor(t);
            }
        }
        Object entry = entryCtor.newInstance(args);

        Object addPlayer = null;
        Object updateDisplayName = null;
        for (Object constant : (Object[]) actionClass.getMethod("values").invoke(null)) {
            if ("ADD_PLAYER".equals(constant.toString())) {
                addPlayer = constant;
            } else if ("UPDATE_DISPLAY_NAME".equals(constant.toString())) {
                updateDisplayName = constant;
            }
        }
        if (addPlayer == null) {
            throw new IllegalStateException("找不到 Action.ADD_PLAYER");
        }
        @SuppressWarnings({"rawtypes", "unchecked"})
        EnumSet actions = (displayNameComponent != null && updateDisplayName != null)
                ? EnumSet.of((Enum) addPlayer, (Enum) updateDisplayName)
                : EnumSet.of((Enum) addPlayer);

        Constructor<?> packetCtor = findCtor(packetClass, EnumSet.class, List.class);
        if (packetCtor == null) {
            throw new IllegalStateException("找不到 ClientboundPlayerInfoUpdatePacket 构造器");
        }
        return packetCtor.newInstance(actions, List.of(entry));
    }

    /** 向单个客户端发送 NMS 包：viewer.getHandle().connection.send(packet)。 */
    private static void sendPacketTo(Player viewer, Object packet) throws Exception {
        Object handle = viewer.getClass().getMethod("getHandle").invoke(viewer);
        Field connField = findField(handle.getClass(), "connection");
        if (connField == null) {
            return;
        }
        connField.setAccessible(true);
        Object connection = connField.get(handle);
        if (connection == null) {
            return;
        }
        Class<?> packetInterface = Class.forName("net.minecraft.network.protocol.Packet");
        Method send = findMethod(connection.getClass(), "send", 1);
        if (send == null || !send.getParameterTypes()[0].isAssignableFrom(packetInterface)) {
            // 精确找 send(Packet)
            send = null;
            Class<?> k = connection.getClass();
            while (k != null && send == null) {
                for (Method m : k.getDeclaredMethods()) {
                    if (m.getName().equals("send") && m.getParameterCount() == 1
                            && m.getParameterTypes()[0] == packetInterface) {
                        send = m;
                        break;
                    }
                }
                k = k.getSuperclass();
            }
        }
        if (send == null) {
            throw new IllegalStateException("找不到 connection.send(Packet)");
        }
        send.setAccessible(true);
        send.invoke(connection, packet);
    }
}
