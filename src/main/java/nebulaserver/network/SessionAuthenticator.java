package nebulaserver.network;

import java.io.IOException;

@FunctionalInterface
public interface SessionAuthenticator {
    /**
     * Checks a player's Minecraft session with the session server.
     *
     * @return the verified profile, or null when the session is not valid
     * @throws IOException when the session server cannot be reached or returns an error
     */
    GameProfile authenticate(String username, String serverId) throws IOException;
}
