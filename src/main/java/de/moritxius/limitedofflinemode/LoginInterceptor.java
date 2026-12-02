package de.moritxius.limitedofflinemode;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import org.bukkit.entity.Player;
import org.bukkit.event.player.AsyncPlayerChatEvent;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Per-connection Netty handler injected by LimitedOfflineModePaper via
 * Paper's ChannelInitializeListenerHolder (or the Spigot fallback).
 *
 * Login sequence:
 *   C→S  ServerboundHelloPacket       (LoginStart)
 *   S→C  ClientboundHelloPacket       (EncryptionRequest) ← we CANCEL for whitelisted players
 *
 * After cancelling we call Paper's own
 * ServerLoginPacketListenerImpl#verifyLoginAndFinishConnectionSetup(GameProfile)
 * with an offline profile.  That method fires AsyncPlayerPreLoginEvent,
 * handles compression, and sends ClientboundLoginFinishedPacket (LoginSuccess)
 * exactly as normal — we just skipped the Mojang auth step.
 *
 * Threading: handler methods run on the connection's Netty event loop. Server work is
 * handed to {@link SchedulerCompat} — main thread on Paper/Spigot, global or player
 * region on Folia. Reflection lookups are cached in static fields that are safe to
 * share between threads (volatile, or published through a volatile init flag).
 *
 * Verified against Paper 26.1.2 (Mojang-mapped).
 * Key fields/methods used:
 *   Connection.packetListener                                          (private volatile)
 *   ServerLoginPacketListenerImpl.authenticatedProfile                 (public)
 *   ServerLoginPacketListenerImpl#verifyLoginAndFinishConnectionSetup  (private)
 *   ServerLoginPacketListenerImpl#createOfflineProfile                 (protected)
 */
public class LoginInterceptor extends ChannelDuplexHandler {

    private static final String SIMPLE_NAME_HELLO           = "ServerboundHelloPacket";
    private static final String SIMPLE_NAME_LOGIN_START     = "LoginStart";
    private static final String SIMPLE_NAME_CHAT            = "ServerboundChatPacket";
    private static final String SIMPLE_NAME_ENCRYPT_REQ     = "ClientboundHelloPacket";
    private static final String SIMPLE_NAME_ENCRYPT_REQ_ALT = "EncryptionRequest";

    // ── Cached reflection objects ──────────────────────────────────────────

    /** Cached method for extracting username from ServerboundHelloPacket. */
    private static Field  cachedUsernameField  = null;
    private static Method cachedUsernameMethod = null;
    private static volatile boolean usernameReflectInit = false;

    /** Cached method/field for extracting chat message from ServerboundChatPacket. */
    private static Method cachedChatMethod = null;
    private static Field  cachedChatField  = null;
    private static volatile boolean chatReflectInit = false;

    // Used by injectOfflineLogin. Volatile because Folia's global region may run on a
    // different pool thread each tick; a racing duplicate lookup is harmless.

    /** Cached field for Connection.packetListener. */
    private static volatile Field cachedPacketListenerField = null;
    private static volatile boolean packetListenerReflectInit = false;

    /** Cached method for createOfflineProfile. */
    private static volatile Method cachedCreateOfflineProfileMethod = null;

    /** Cached method for verifyLoginAndFinishConnectionSetup. */
    private static volatile Method cachedVerifyLoginMethod = null;

    /** Cached field for authenticatedProfile. */
    private static volatile Field cachedAuthProfileField = null;

    // ── Instance state ─────────────────────────────────────────────────────

    private final LimitedOfflineModePaper plugin;
    private String pendingUsername  = null;
    private String offlineUsername  = null;  // set once offline login succeeds
    // Written on the main/region thread by injectOfflineLogin, read on the Netty thread.
    private volatile boolean isOfflinePlayer = false;

    LoginInterceptor(LimitedOfflineModePaper plugin) {
        this.plugin = plugin;
    }

    // ── Inbound: CLIENT → SERVER ─────────────────────────────────────────────

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        // ── Login phase: detect whitelisted player ───────────────────────────
        if (pendingUsername == null && !isOfflinePlayer) {
            String cls = msg.getClass().getSimpleName();
            if (cls.equals(SIMPLE_NAME_HELLO) || cls.equals(SIMPLE_NAME_LOGIN_START)) {
                String username = extractUsername(msg);
                if (username != null && plugin.isUserAllowed(username)) {
                    pendingUsername = username;
                    plugin.getLogger().info("[LOM] Whitelisted offline player connecting: " + username);
                }
            }
        }

        // ── Play phase: intercept chat before Paper checks profile key ────────
        if (isOfflinePlayer && offlineUsername != null) {
            // Exact match, so ServerboundChatCommandPacket / ChatAck / ChatSessionUpdate pass through
            if (msg.getClass().getSimpleName().equals(SIMPLE_NAME_CHAT)) {
                String message = extractChatMessage(msg);
                if (message != null && !message.isBlank()) {
                    String username = offlineUsername;
                    // Look the player up on the main/global thread, then fire chat on the
                    // thread that owns the player (its region thread on Folia).
                    SchedulerCompat.runGlobal(plugin, () -> {
                        Player player = plugin.getServer().getPlayer(username);
                        if (player != null) {
                            SchedulerCompat.runForPlayer(plugin, player,
                                    () -> firePlayerChat(player, message));
                        }
                    });
                    return; // swallow — never reaches Paper's handleChat()
                }
            }
        }

        super.channelRead(ctx, msg);
    }

    // ── Outbound: SERVER → CLIENT ────────────────────────────────────────────

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (pendingUsername != null) {
            String cls = msg.getClass().getSimpleName();
            if (cls.equals(SIMPLE_NAME_ENCRYPT_REQ) || cls.equals(SIMPLE_NAME_ENCRYPT_REQ_ALT)) {
                String username = pendingUsername;
                pendingUsername  = null;
                offlineUsername  = username;

                // Swallow EncryptionRequest — client must never receive it
                promise.setSuccess();

                // Must run on the main thread (global region thread on Folia) —
                // verifyLoginAndFinishConnectionSetup fires Bukkit events
                // (ProfileWhitelistVerifyEvent, AsyncPlayerPreLoginEvent) that require it.
                SchedulerCompat.runGlobal(plugin,
                        () -> injectOfflineLogin(ctx.channel(), username));
                return;
            }
        }
        super.write(ctx, msg, promise);
    }

    // ── Core: inject offline login via reflection ────────────────────────────

    /**
     * The EncryptionRequest is already swallowed when this runs, so on any failure the
     * connection is closed — otherwise the client hangs on "Logging in…" until timeout.
     */
    private void injectOfflineLogin(Channel channel, String username) {
        try {
            Object loginListener = resolveLoginListener(channel);
            if (loginListener == null) {
                plugin.getLogger().severe("[LOM] Could not find ServerLoginPacketListenerImpl for "
                        + username + " — disconnecting. Check Paper version.");
                channel.close();
                return;
            }

            // Build the offline GameProfile.
            Object offlineProfile = createOfflineProfile(loginListener, username);

            // Also set authenticatedProfile so any code reading that field sees our profile
            setAuthenticatedProfile(loginListener, offlineProfile);

            // Call verifyLoginAndFinishConnectionSetup — this is what Paper calls after
            // successful Mojang auth.  It fires login events, sets up compression, and
            // sends ClientboundLoginFinishedPacket (LoginSuccess).
            invokeVerifyLogin(loginListener, offlineProfile);

            isOfflinePlayer = true;
            plugin.getLogger().info("[LOM] Offline login injected for " + username
                    + " (UUID: " + getProfileUUID(offlineProfile) + ")");

        } catch (Exception e) {
            Throwable cause = e instanceof InvocationTargetException && e.getCause() != null
                    ? e.getCause() : e;
            plugin.getLogger().log(Level.SEVERE, "[LOM] Failed to inject offline login for "
                    + username + " — disconnecting: " + cause, cause);
            channel.close();
        }
    }

    // ── Reflection helpers (with cached lookups) ───────────────────────────

    /**
     * packet_handler in the Netty pipeline is net.minecraft.network.Connection.
     * Connection.packetListener holds ServerLoginPacketListenerImpl during login.
     */
    private static Object resolveLoginListener(Channel channel) throws Exception {
        Object connection = channel.pipeline().get("packet_handler");
        if (connection == null) return null;

        // Try cached field first
        Field listenerField = packetListenerField();
        if (listenerField != null) {
            Object listener = listenerField.get(connection);
            if (listener != null && listener.getClass().getSimpleName().contains("Login")) {
                return listener;
            }
        }

        // Fallback: scan all fields for a ServerLoginPacketListenerImpl
        Class<?> clazz = connection.getClass();
        while (clazz != null) {
            for (Field f : clazz.getDeclaredFields()) {
                f.setAccessible(true);
                Object val = f.get(connection);
                if (val != null && val.getClass().getSimpleName().contains("ServerLoginPacketListenerImpl")) {
                    cachedPacketListenerField = f; // cache for next time
                    return val;
                }
            }
            clazz = clazz.getSuperclass();
        }
        return null;
    }

    private static Field packetListenerField() {
        if (!packetListenerReflectInit) {
            synchronized (LoginInterceptor.class) {
                if (!packetListenerReflectInit) {
                    try {
                        Class<?> connectionClass = Class.forName("net.minecraft.network.Connection");
                        Field field = connectionClass.getDeclaredField("packetListener");
                        field.setAccessible(true);
                        cachedPacketListenerField = field; // publish only once accessible
                    } catch (Exception ignored) {
                        // Will fall back to scanning
                    }
                    packetListenerReflectInit = true;
                }
            }
        }
        return cachedPacketListenerField;
    }

    /**
     * Uses Paper's own createOfflineProfile(String) method so the UUID is
     * generated the same way Paper generates it everywhere else.
     */
    private static Object createOfflineProfile(Object loginListener, String username) throws Exception {
        Method method = cachedCreateOfflineProfileMethod;
        if (method == null) {
            try {
                method = loginListener.getClass().getDeclaredMethod("createOfflineProfile", String.class);
                method.setAccessible(true);
                cachedCreateOfflineProfileMethod = method; // publish only once accessible
            } catch (NoSuchMethodException ignored) {
                // Will use fallback below
            }
        }
        if (method != null) {
            return method.invoke(loginListener, username);
        }
        // Manual fallback
        UUID uuid = UUID.nameUUIDFromBytes(
                ("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
        Class<?> profileClass = Class.forName("com.mojang.authlib.GameProfile");
        return profileClass.getConstructor(UUID.class, String.class).newInstance(uuid, username);
    }

    /** Throws if the field is missing — never report a login as injected when it wasn't. */
    private static void setAuthenticatedProfile(Object loginListener, Object profile) throws Exception {
        Field field = cachedAuthProfileField;
        if (field == null) {
            field = requireNonNullMember(findField(loginListener.getClass(), "authenticatedProfile"),
                    "Field 'authenticatedProfile'", loginListener);
            cachedAuthProfileField = field;
        }
        field.set(loginListener, profile);
    }

    /** Throws if the method is missing — never report a login as injected when it wasn't. */
    private static void invokeVerifyLogin(Object loginListener, Object offlineProfile) throws Exception {
        Method method = cachedVerifyLoginMethod;
        if (method == null) {
            method = requireNonNullMember(findMethod(loginListener.getClass(),
                            "verifyLoginAndFinishConnectionSetup",
                            Class.forName("com.mojang.authlib.GameProfile")),
                    "Method 'verifyLoginAndFinishConnectionSetup'", loginListener);
            cachedVerifyLoginMethod = method;
        }
        method.invoke(loginListener, offlineProfile);
    }

    private static <T> T requireNonNullMember(T member, String description, Object owner) {
        if (member == null) {
            throw new IllegalStateException(description + " not found in " + owner.getClass().getName());
        }
        return member;
    }

    /** Searches up the class hierarchy for a field by name. */
    private static Field findField(Class<?> clazz, String name) {
        while (clazz != null) {
            try {
                Field f = clazz.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {}
            clazz = clazz.getSuperclass();
        }
        return null;
    }

    /** Searches up the class hierarchy for a method by name and parameter types. */
    private static Method findMethod(Class<?> clazz, String name, Class<?>... paramTypes) {
        while (clazz != null) {
            try {
                Method m = clazz.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {}
            clazz = clazz.getSuperclass();
        }
        return null;
    }

    /** Fires AsyncPlayerChatEvent for an offline player and broadcasts if not cancelled. */
    @SuppressWarnings("deprecation")
    private void firePlayerChat(Player player, String message) {
        // Always a private copy: listeners may modify recipients, which must never touch
        // the server's own online-player collection.
        Set<Player> recipients = new HashSet<>(plugin.getServer().getOnlinePlayers());
        AsyncPlayerChatEvent event = new AsyncPlayerChatEvent(false, player, message, recipients);
        plugin.getServer().getPluginManager().callEvent(event);
        if (!event.isCancelled()) {
            String formatted = String.format(event.getFormat(),
                    player.getDisplayName(), event.getMessage());
            for (Player recipient : event.getRecipients()) {
                recipient.sendMessage(formatted);
            }
            plugin.getServer().getConsoleSender().sendMessage(formatted);
        }
    }

    /** Ensures the chat-message reflection lookup is performed exactly once. */
    private static void ensureChatReflectInit(Object packet) {
        if (!chatReflectInit) {
            synchronized (LoginInterceptor.class) {
                if (!chatReflectInit) {
                    // Try accessor method first
                    for (String name : new String[]{"getMessage", "message"}) {
                        try {
                            cachedChatMethod = packet.getClass().getMethod(name);
                            break;
                        } catch (NoSuchMethodException ignored) {}
                    }
                    if (cachedChatMethod == null) {
                        // Fallback: find the first String field
                        Class<?> clazz = packet.getClass();
                        while (clazz != null && cachedChatField == null) {
                            for (Field f : clazz.getDeclaredFields()) {
                                if (f.getType() == String.class) {
                                    f.setAccessible(true);
                                    cachedChatField = f;
                                    break;
                                }
                            }
                            clazz = clazz.getSuperclass();
                        }
                    }
                    chatReflectInit = true;
                }
            }
        }
    }

    /** Extracts the chat message string from a ServerboundChatPacket via reflection. */
    private static String extractChatMessage(Object packet) {
        ensureChatReflectInit(packet);

        if (cachedChatMethod != null) {
            try {
                Object val = cachedChatMethod.invoke(packet);
                if (val instanceof String s && !s.isBlank()) return s;
            } catch (Exception ignored) {}
        }
        if (cachedChatField != null) {
            try {
                Object val = cachedChatField.get(packet);
                if (val instanceof String s && !s.isBlank()) return s;
            } catch (Exception ignored) {}
        }
        return null;
    }

    /** Ensures the username reflection lookup is performed exactly once. */
    private static void ensureUsernameReflectInit(Object packet) {
        if (!usernameReflectInit) {
            synchronized (LoginInterceptor.class) {
                if (!usernameReflectInit) {
                    // Try accessor methods first
                    for (String name : new String[]{"name", "getName", "getPlayerName", "getUsername"}) {
                        try {
                            cachedUsernameMethod = packet.getClass().getMethod(name);
                            cachedUsernameMethod.setAccessible(true);
                            break;
                        } catch (NoSuchMethodException ignored) {}
                    }
                    if (cachedUsernameMethod == null) {
                        // Fallback: the first String field. Chosen by type, not by value — a
                        // blank name in the first packet must not disable detection until restart.
                        Class<?> clazz = packet.getClass();
                        while (clazz != null && cachedUsernameField == null) {
                            for (Field f : clazz.getDeclaredFields()) {
                                if (f.getType() == String.class) {
                                    f.setAccessible(true);
                                    cachedUsernameField = f;
                                    break;
                                }
                            }
                            clazz = clazz.getSuperclass();
                        }
                    }
                    usernameReflectInit = true;
                }
            }
        }
    }

    /** Extracts the username from a ServerboundHelloPacket via method or field. */
    private static String extractUsername(Object packet) {
        ensureUsernameReflectInit(packet);

        if (cachedUsernameMethod != null) {
            try {
                Object val = cachedUsernameMethod.invoke(packet);
                if (val instanceof String s && !s.isBlank()) return s;
            } catch (Exception ignored) {}
        }
        if (cachedUsernameField != null) {
            try {
                Object val = cachedUsernameField.get(packet);
                if (val instanceof String s && !s.isBlank()) return s;
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static UUID getProfileUUID(Object profile) {
        // getId() on older authlib; id() once GameProfile became a record
        for (String name : new String[]{"getId", "id"}) {
            try {
                return (UUID) profile.getClass().getMethod(name).invoke(profile);
            } catch (Exception ignored) {}
        }
        // Try direct field access
        try {
            Field f = profile.getClass().getDeclaredField("id");
            f.setAccessible(true);
            return (UUID) f.get(profile);
        } catch (Exception ignored) {}
        return null;
    }
}
