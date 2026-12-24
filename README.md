# NebulaServer

A Minecraft Java Edition server written from scratch in Java 25, targeting
Minecraft 26.4.1. The project uses only the JDK at runtime.

## Build and run

```sh
./gradlew build
mkdir -p run
cd run
java -jar ../build/libs/NebulaServer.jar
```

The first launch stops until you accept the Minecraft EULA. NebulaServer
creates `eula.txt` with `eula=false` and exits. Change that line to
`eula=true`, save the file, and run the server again. On later launches the
server keeps your `eula.txt`.

After you accept the EULA, NebulaServer creates its settings, logs, world, and
empty player-list files in the current directory. Existing files are kept.
The default bind address is `127.0.0.1`; edit `server.properties` to change it.

## First-launch game data setup

Login needs the registry report and tag/registry JSON for Minecraft 26.4.1.
When `data/` is missing or cannot be read, NebulaServer prepares it on its own:

1. It reads Mojang's version manifest at
   `https://piston-meta.mojang.com/mc/game/version_manifest_v2.json` and finds
   the version page for 26.4.1.
2. From that version page it gets the official `server.jar` URL and SHA-1.
3. It downloads the jar into `cache/` and checks the SHA-1 hash. A valid
   cached jar is reused without another download.
4. It runs only the jar's data generator
   (`-DbundlerMainClass=net.minecraft.data.Main --all`). It never patches or
   runs the Minecraft server itself.
5. It copies `generated/reports/registries.json` and `generated/data/` into
   `data/`.

This setup needs an internet connection only when `data/` is missing or
cannot be read. Later launches load `data/` directly and download nothing.
The server jar and generated data are never stored in this repository or in
the NebulaServer jar. Tests and GitHub Actions do not download them.

If setup fails, the server logs the reason. Status ping still works, but login
is rejected until the data is ready. To set up the data by hand, keep the
official 26.4.1 `server.jar` outside this repository, run
`java -DbundlerMainClass=net.minecraft.data.Main -jar server.jar --all`, and
copy `generated/reports/registries.json` and `generated/data/` into
`run/data/`.

## Online mode

Set `online-mode=true` in `server.properties` to require a real Minecraft
account. The server uses the 26.4.1 login flow: X25519 key exchange,
HKDF-SHA256 session keys, AES/CFB8 encryption, and the Mojang session server
`hasJoined` check through `HttpClient`. Unauthenticated clients are rejected
before encryption is enabled.

The current implementation completes offline and online login, configuration
registries and tags, play login, spawn positioning, compression, encryption,
and keep-alives. It does not send world chunks yet. `./gradlew build` runs the
plain-Java tests. GitHub Actions builds the jar and publishes it as a workflow
artifact.
