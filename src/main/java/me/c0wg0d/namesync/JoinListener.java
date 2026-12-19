package me.c0wg0d.namesync;

import java.sql.*;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

import com.destroystokyo.paper.profile.PlayerProfile;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import net.milkbowl.vault.permission.Permission;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;

import org.bukkit.profile.PlayerTextures;
import org.geysermc.floodgate.api.FloodgateApi;
import org.geysermc.floodgate.api.event.skin.SkinApplyEvent;
import org.geysermc.floodgate.api.player.FloodgatePlayer;

public class JoinListener implements Listener {
    private Plugin plugin = Bukkit.getPluginManager().getPlugin("NameSync");
    private SettingsManager settings = SettingsManager.getInstance();
    public static Permission perms = null;

    // All forum DB work runs here, off the server thread. One thread, so updates for a player stay in order.
    private final ExecutorService forumQueue = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "NameSync forum sync");
        thread.setDaemon(true);
        return thread;
    });

    private void queue(String playerName, Runnable task) {
        if (forumQueue.isShutdown()) {
            return;
        }
        forumQueue.execute(() -> {
            try {
                task.run();
            } catch (RuntimeException ex) {
                Bukkit.getServer().getLogger().log(Level.WARNING, "[NameSync] Forum sync failed for player [" + playerName + "]", ex);
            }
        });
    }

    /** Let queued updates finish on shutdown, but do not hold the shutdown up for long. */
    void close() {
        forumQueue.shutdown();
        try {
            if (!forumQueue.awaitTermination(10, TimeUnit.SECONDS)) {
                Bukkit.getServer().getLogger().log(Level.WARNING, "[NameSync] Dropped " + forumQueue.shutdownNow().size() + " queued forum updates at shutdown");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * A Bedrock skin often arrives after the join below has run, so also update the avatar when it does.
     * Floodgate fires this from its own threads.
     */
    void onBedrockSkin(SkinApplyEvent event) {
        FloodgatePlayer fp = event.player();
        // A linked player's avatar follows their Java account
        if (fp.isLinked()) {
            return;
        }
        UUID uuid = fp.getCorrectUniqueId();
        String textureId = ForumAvatar.ownSkinFromValue(event.newSkin().value());
        queue(fp.getCorrectUsername(), () -> {
            try (Connection connection = connect()) {
                if (ForumAvatar.updateBedrock(connection, settings.getConfig().getString("xenforo.user_table"),
                        settings.getConfig().getString("xenforo.uuid_column"), settings.getConfig().getString("xenforo.texture_id_column"),
                        uuid, textureId)) {
                    Bukkit.getServer().getLogger().log(Level.INFO, "[NameSync] Updated forum avatar from the Bedrock skin of [" + fp.getCorrectUsername() + "]");
                }
            } catch (SQLException ex) {
                Bukkit.getServer().getLogger().log(Level.WARNING, "[NameSync] Could not update forum avatar for player [" + fp.getCorrectUsername() + "]: " + ex.getMessage());
            }
        });
    }

    private Connection connect() throws SQLException {
        String host = settings.getConfig().getString("mysql.host");
        String port = settings.getConfig().getString("mysql.port");
        String user = settings.getConfig().getString("mysql.user");
        String password = settings.getConfig().getString("mysql.password");
        String database = settings.getConfig().getString("mysql.database");
        // Bound how long an unreachable forum DB can hold up the queue
        String url = "jdbc:mysql://" + host + ":" + port + "/" + database + "?connectTimeout=3000&socketTimeout=3000";
        return DriverManager.getConnection(url, user, password);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onLogin(PlayerJoinEvent event) {
        // We have to run this as a later task, otherwise the skin will be null
		Bukkit.getScheduler().runTaskLater(this.plugin, () -> {
            String playerName = "";
            UUID playerUuid = null;
            String playerXuid = "";
            String playerTextureId = "";
            String linkedBedrockUuid = "";
            boolean isBedrockPlayer = false;
			Player player = event.getPlayer();
            playerName = player.getName();
            playerUuid = player.getUniqueId();

			PlayerProfile profile = player.getPlayerProfile();
			PlayerTextures textures = profile.getTextures();
			if (profile.hasTextures() && textures.getSkin() != null) {
				String skinUrl = textures.getSkin().toString();
				playerTextureId = ForumAvatar.ownSkin(skinUrl.substring(skinUrl.lastIndexOf('/') + 1));
			}

            FloodgateApi api = FloodgateApi.getInstance();
            FloodgatePlayer fp = api.getPlayer(playerUuid);

            // Bedrock player--update name to remove prefix and set xuid and texture id
            // A linked player joins as their Java account, so sync them as a Java player
            if (fp != null && !fp.isLinked()) {
                isBedrockPlayer = true;
                playerXuid = fp.getXuid();
                // Get name without Geyser prefix
                String prefix = api.getPlayerPrefix();
                if (!prefix.isEmpty() && playerName.startsWith(prefix)) {
                    playerName = playerName.substring(prefix.length());
                }
                // The forum keeps the spaces of a gamertag, which Floodgate replaces with underscores in game
                if (fp.getUsername().contains(" ")) {
                    playerName = fp.getUsername();
                }

            }
            // Their forum account may still hold the UUID they had before linking
            if (fp != null && fp.isLinked()) {
                linkedBedrockUuid = fp.getJavaUniqueId().toString();
            }
            if (!NameSyncApi.containsUUID(playerUuid)) {
                NameSyncApi.addUUID(player);
            } else if (!NameSyncApi.nameFromUUID(playerUuid).equals(player.getName())) {
                NameSyncApi.updateName(player);
            }


            RegisteredServiceProvider<Permission> rsp = Bukkit.getServer().getServicesManager().getRegistration(Permission.class);
            perms = rsp.getProvider();
            boolean vip = perms.playerInGroup(player, "vip");
            boolean helper = perms.playerInGroup(player, "helper");
            boolean moderator = perms.playerInGroup(player, "moderator");
            boolean elder = perms.playerInGroup(player, "elder");

            // Everything that needs the server is read above; only the forum DB work is queued
            String joinName = player.getName();
            String name = playerName;
            UUID uuid = playerUuid;
            String xuid = playerXuid;
            String textureId = playerTextureId;
            String bedrockUuid = linkedBedrockUuid;
            boolean bedrock = isBedrockPlayer;
            queue(name, () -> syncForum(joinName, name, uuid, bedrockUuid, xuid, textureId, bedrock, vip, helper, moderator, elder));
        }, 5L);
    }

    /** Adds or removes one ID in a comma-separated list. Compares whole IDs, so 4 never matches part of 24. */
    static String setGroup(String groups, String groupId, boolean member) {
        Set<String> ids = new LinkedHashSet<>(Arrays.asList(groups.split(",")));
        ids.remove("");
        if (member) {
            ids.add(groupId);
        } else {
            ids.remove(groupId);
        }
        return String.join(",", ids);
    }

    /** Runs on the forum queue, so it must not touch the player or the world. */
    private void syncForum(String joinName, String playerName, UUID playerUuid, String linkedBedrockUuid, String playerXuid, String playerTextureId,
                           boolean isBedrockPlayer, boolean vip, boolean helper, boolean moderator, boolean elder) {
            try (Connection connection = connect()) {

                String xfUserTable = settings.getConfig().getString("xenforo.user_table");
                String xfUsernameColumn = settings.getConfig().getString("xenforo.username_column");
                String xfUuidColumn = settings.getConfig().getString("xenforo.uuid_column");
                String xfXuidColumn = settings.getConfig().getString("xenforo.xuid_column");
                String xfTextureIdColumn = settings.getConfig().getString("xenforo.texture_id_column");
                String xfGroupColumn = settings.getConfig().getString("xenforo.group_column");

                PreparedStatement statement = connection.prepareStatement("SELECT * FROM " + xfUserTable + " WHERE " + xfUuidColumn + " = ?", ResultSet.TYPE_SCROLL_SENSITIVE, ResultSet.CONCUR_UPDATABLE);
                statement.setString(1, playerUuid.toString());
                ResultSet results = statement.executeQuery();

                String xfGroups = "";
                String currXfUsername = "";
                String currTextureId = "";
                int xfUserId = 0;
                boolean xfHasUuid = true;
                boolean needsUpdate = false;

                if (!results.first() && !results.next()) {
                    Bukkit.getServer().getLogger().log(Level.WARNING, "[NameSync] Player [" + joinName + "] does not have a UUID in Xenforo!");
                    needsUpdate = true;
                    xfHasUuid = false;
                    // The name must not take an account that is linked to someone else
                    statement = connection.prepareStatement("SELECT * FROM " + xfUserTable + " WHERE " + xfUsernameColumn + " = ? AND (" + xfUuidColumn + " IS NULL OR " + xfUuidColumn + " IN ('', ?))", ResultSet.TYPE_SCROLL_SENSITIVE, ResultSet.CONCUR_UPDATABLE);
                    statement.setString(1, playerName);
                    statement.setString(2, linkedBedrockUuid);
                    results = statement.executeQuery();
                }

                if (!results.first() && !results.next()) {
                    Bukkit.getServer().getLogger().log(Level.WARNING, "[NameSync] No unlinked account in Xenforo for player [" + playerName + "]: none has that name, or it is linked to a different UUID!");
                    return;
                }
                results.first();
                xfUserId = results.getInt("user_id");
                xfGroups = results.getString(xfGroupColumn);
                currXfUsername = results.getString(xfUsernameColumn);
                currTextureId = results.getString(xfTextureIdColumn);
                results.close();

                // Username
                if (currXfUsername != playerName) {
                    needsUpdate = true;
                }

                // If Texture ID from the database is null or empty and we have a new Texture ID, update it
                if (isBedrockPlayer && currTextureId == null || (currTextureId != null && currTextureId.isEmpty()) && !playerTextureId.isEmpty()) {
                    needsUpdate = true;
                }

                String newGroups = setGroup(xfGroups, settings.getConfig().getString("groups.vip"), vip);
                newGroups = setGroup(newGroups, settings.getConfig().getString("groups.helper"), helper);
                newGroups = setGroup(newGroups, settings.getConfig().getString("groups.moderator"), moderator);
                newGroups = setGroup(newGroups, settings.getConfig().getString("groups.elder"), elder);
                if (!newGroups.equals(xfGroups)) {
                    needsUpdate = true;
                    xfGroups = newGroups;
                }

                // Update the user in Xenforo
                if (needsUpdate) {
                    // If they don't have a UUID, add it based on their username
                    String sql = "UPDATE " + xfUserTable + " SET " + xfGroupColumn + " = ?, " + xfUuidColumn + " = ?, " + xfUsernameColumn + " = ? WHERE " + xfUsernameColumn + " = ?";

                    // If they have a UUID, update their username
                    if (xfHasUuid) {
                        sql = "UPDATE " + xfUserTable + " SET " + xfGroupColumn + " = ?, " + xfUuidColumn + " = ?, " + xfUsernameColumn + " = ? WHERE " + xfUuidColumn + " = ?";
                    }

                    // If they are a Bedrock user, update their Xuid and Texture Id
                    // Match on UUID when we have one, so a gamertag change still finds the row
                    if (isBedrockPlayer) {
                        sql = "UPDATE " + xfUserTable + " SET " + xfGroupColumn + " = ?, " + xfUuidColumn + " = ?, " + xfXuidColumn + " = ?, " + xfTextureIdColumn + " = ?, " + xfUsernameColumn + " = ? WHERE " + (xfHasUuid ? xfUuidColumn : xfUsernameColumn) + " = ?";
					}

                    PreparedStatement update = connection.prepareStatement(sql);
                    update.setString(1, xfGroups);
                    update.setString(2, playerUuid.toString());
                    update.setString(3, playerName);
                    update.setString(4, playerName);
                    if (xfHasUuid) {
                        update.setString(4, playerUuid.toString());
                    }

                    if (isBedrockPlayer) {
                        update.setString(3, playerXuid);
                        // Keep the last known skin if this one has not arrived yet
                        String storedTextureId = playerTextureId.isEmpty() ? ForumAvatar.ownSkin(currTextureId) : playerTextureId;
                        update.setString(4, storedTextureId);
						update.setString(5, playerName);
						update.setString(6, xfHasUuid ? playerUuid.toString() : playerName);
                        Bukkit.getServer().getLogger().log(Level.INFO, "[NameSync] Setting Texture ID to [" + storedTextureId + "] for player [" + playerName + "] with XUID [" + playerXuid + "]");
                    }

                    Bukkit.getServer().getLogger().log(Level.INFO, "[NameSync] Setting Xenforo groups to [" + xfGroups + "] for player [" + playerName + "] with UUID [" + playerUuid.toString() + "]");

                    update.executeUpdate();
                    update.close();
                }

                // Separate from the update above, so an avatar problem cannot stop the name and group sync
                try {
                    if (ForumAvatar.update(connection, xfUserTable, xfUserId, ForumAvatar.value(playerUuid, playerTextureId))) {
                        Bukkit.getServer().getLogger().log(Level.INFO, "[NameSync] Updated forum avatar for player [" + playerName + "]");
                    }
                } catch (SQLException ex) {
                    Bukkit.getServer().getLogger().log(Level.WARNING, "[NameSync] Could not update forum avatar for player [" + playerName + "]: " + ex.getMessage());
                }

            } catch (SQLException ex) {
                ex.printStackTrace();
            }
    }
}