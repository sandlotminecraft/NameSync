package me.c0wg0d.namesync;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps a player's forum avatar pointed at their own Minecraft skin.
 * The forum's Minecraft Avatar add-on reads the skin ID from xf_user.gravatar, stored as "id@minotar.net".
 * The suffix only marks the value as the add-on's; nothing is fetched from minotar.net.
 */
final class ForumAvatar {
    /** Floodgate shows this skin (Steve) until a Bedrock player's own skin arrives. It is never their choice. */
    private static final String FLOODGATE_PLACEHOLDER = "31f477eb1a7beee631c2ca64d06f8f68fa93a3386d04452ab27f43acdf1b60cb";
    private static final Pattern TEXTURE_URL = Pattern.compile("\"SKIN\"\\s*:\\s*\\{[^}]*?/texture/([0-9a-f]+)");

    private ForumAvatar() {
    }

    /** The texture ID, or "" if it is missing or only Floodgate's placeholder. */
    static String ownSkin(String textureId) {
        return textureId == null || textureId.equals(FLOODGATE_PLACEHOLDER) ? "" : textureId;
    }

    /** The player's own texture ID from a signed skin value (base64 JSON), or "" if there is none. */
    static String ownSkinFromValue(String value) {
        Matcher url = TEXTURE_URL.matcher(new String(Base64.getDecoder().decode(value)));
        return url.find() ? ownSkin(url.group(1)) : "";
    }

    /**
     * Java skins are looked up by UUID, so they follow skin changes. A Floodgate UUID has no skin to look up,
     * so a Bedrock player needs their texture ID. Null if their skin has not loaded: the avatar then stays as it is.
     */
    static String value(UUID uuid, String textureId) {
        boolean floodgate = uuid.getMostSignificantBits() == 0;
        String id = floodgate ? textureId : uuid.toString().replace("-", "");
        return id == null || id.isEmpty() ? null : id + "@minotar.net";
    }

    /** Returns true if the avatar changed. Avatars always follow the skin, so this also replaces an uploaded picture. */
    static boolean update(Connection connection, String userTable, int userId, String value) throws SQLException {
        if (userId == 0 || value == null) {
            return false;
        }
        String sql = "UPDATE " + userTable + " SET gravatar = ? WHERE user_id = ? AND gravatar <> ?";
        try (PreparedStatement update = connection.prepareStatement(sql)) {
            update.setString(1, value);
            update.setInt(2, userId);
            update.setString(3, value);
            return update.executeUpdate() > 0;
        }
    }

    /** Stores a Bedrock player's newly arrived skin. Returns true if it changed their avatar. */
    static boolean updateBedrock(Connection connection, String userTable, String uuidColumn, String textureIdColumn,
                                 UUID uuid, String textureId) throws SQLException {
        String value = value(uuid, textureId);
        if (value == null) {
            return false;
        }
        String sql = "UPDATE " + userTable + " SET gravatar = ?, " + textureIdColumn + " = ? WHERE " + uuidColumn + " = ?"
                + " AND gravatar <> ?";
        try (PreparedStatement update = connection.prepareStatement(sql)) {
            update.setString(1, value);
            update.setString(2, textureId);
            update.setString(3, uuid.toString());
            update.setString(4, value);
            return update.executeUpdate() > 0;
        }
    }
}
