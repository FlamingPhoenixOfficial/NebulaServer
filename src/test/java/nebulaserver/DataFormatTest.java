package nebulaserver;

import nebulaserver.json.Json;
import nebulaserver.nbt.NbtCodec;

import java.io.IOException;
import java.util.List;
import java.util.Map;

public final class DataFormatTest {
    private DataFormatTest() {
    }

    public static void run() throws IOException {
        String source = """
                {"name":"Nebula \\u2606","emoji":"\\uD83D\\uDE80","enabled":true,"values":[1,2.5,null]}
                """;
        Object parsed = Json.parse(source);
        if (!parsed.equals(Json.parse(Json.stringify(parsed)))) {
            throw new AssertionError("JSON did not round-trip");
        }

        Map<String, Object> nbt = Map.of(
                "enabled", true,
                "name", "Nebula",
                "nested", Map.of("level", 3),
                "values", List.of(1, 2, 3));
        if (!nbt.equals(NbtCodec.readAnonymous(NbtCodec.writeAnonymous(nbt)))) {
            throw new AssertionError("Anonymous NBT did not round-trip");
        }
        Object doubles = NbtCodec.readAnonymous(NbtCodec.writeAnonymous(Json.parse("[0.0,0.1,0.0]")));
        if (!doubles.equals(List.of(0.0, 0.1, 0.0))) {
            throw new AssertionError("JSON decimal list was not encoded as NBT doubles");
        }
        Map<String, Object> root = new java.util.LinkedHashMap<>();
        root.put("Pos", List.of(1.5, 64.0, -2.5));
        root.put("Count", (byte) 7);
        root.put("Flag", true);
        if (!root.equals(NbtCodec.readNamedCompound(NbtCodec.writeNamedCompound("", root)))) {
            throw new AssertionError("Named NBT compound did not round-trip");
        }
        byte[] named = NbtCodec.writeNamedCompound("", root);
        if ((named[0] & 0xFF) != 10 || named[1] != 0 || named[2] != 0) {
            throw new AssertionError("Named NBT root should be an unnamed compound");
        }
        assertInvalidNbtList(List.of(true, 1));
        assertInvalidJsonNumbers();
    }

    private static void assertInvalidNbtList(List<Object> values) throws IOException {
        try {
            NbtCodec.writeAnonymous(values);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Mixed-type NBT list was accepted");
    }

    private static void assertInvalidJsonNumbers() throws IOException {
        for (String invalid : List.of("{\"value\":١}", "\"\\uＦＦＦＦ\"")) {
            try {
                Json.parse(invalid);
            } catch (IOException expected) {
                continue;
            }
            throw new AssertionError("Non-ASCII JSON number/escape digit was accepted");
        }
    }
}
