package nebulaserver.network;

import java.util.List;
import java.util.UUID;

public record GameProfile(UUID id, String name, List<Property> properties) {
    public GameProfile {
        if (id == null || name == null || properties == null) {
            throw new NullPointerException();
        }
        properties = List.copyOf(properties);
    }

    public record Property(String name, String value, String signature) {
        public Property {
            if (name == null || value == null) {
                throw new NullPointerException();
            }
        }
    }
}
