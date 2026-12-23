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

On first startup, NebulaServer creates its settings, logs, data, world, and
empty player-list files in the current directory. Existing files are kept.
The default bind address is `127.0.0.1`; edit `server.properties` to change it.

## Offline login data

Offline login needs the registry report and tag/registry JSON generated from the
official 26.4.1 server jar. Keep that jar outside this repository. From its
directory, run:

```sh
java -DbundlerMainClass=net.minecraft.data.Main -jar server.jar --all
mkdir -p /path/to/NebulaServer/run/data/reports /path/to/NebulaServer/run/data/data
cp generated/reports/registries.json /path/to/NebulaServer/run/data/reports/
cp -R generated/data/. /path/to/NebulaServer/run/data/data/
```

Do not commit or distribute the server jar or generated game data. If the data
is missing, NebulaServer logs the exact required paths on startup; status ping
continues to work, but login is rejected until the files are copied.

The current implementation completes offline login, configuration registries
and tags, play login, spawn positioning, compression, and keep-alives. It does
not send world chunks yet. `online-mode=true` is rejected until milestone 3.
`./gradlew build` runs the plain-Java tests. GitHub Actions builds the jar and
publishes it as a workflow artifact.