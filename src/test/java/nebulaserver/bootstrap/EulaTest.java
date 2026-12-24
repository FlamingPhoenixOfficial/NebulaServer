package nebulaserver.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class EulaTest {
    private EulaTest() {
    }

    public static void run() throws IOException {
        Path root = Files.createTempDirectory("nebula-eula-");
        try {
            Path file = root.resolve("eula.txt");
            if (Eula.requireAccepted(root)) {
                throw new AssertionError("Missing eula.txt should not be accepted");
            }
            if (!Files.isRegularFile(file)) {
                throw new AssertionError("Missing eula.txt was not created");
            }
            String created = Files.readString(file);
            if (!created.contains("eula=false")) {
                throw new AssertionError("Created eula.txt should contain eula=false");
            }
            if (Eula.requireAccepted(root)) {
                throw new AssertionError("eula=false should not be accepted");
            }
            if (!Files.readString(file).equals(created)) {
                throw new AssertionError("Eula check changed an existing eula.txt");
            }

            String edited = "# my edit\neula=false\n";
            Files.writeString(file, edited);
            if (Eula.requireAccepted(root) || !Files.readString(file).equals(edited)) {
                throw new AssertionError("Existing eula=false file should be kept unchanged and rejected");
            }

            Files.writeString(file, "eula=true\n");
            if (!Eula.requireAccepted(root)) {
                throw new AssertionError("eula=true should be accepted");
            }
            Files.writeString(file, "eula = TRUE\n");
            if (!Eula.requireAccepted(root)) {
                throw new AssertionError("eula=TRUE should be accepted");
            }
        } finally {
            try (var paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.delete(path);
                    } catch (IOException exception) {
                        throw new java.io.UncheckedIOException(exception);
                    }
                });
            } catch (java.io.UncheckedIOException exception) {
                throw exception.getCause();
            }
        }
    }
}
