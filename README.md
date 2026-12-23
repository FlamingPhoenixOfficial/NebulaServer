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

The current implementation completes milestone 1: server-list status and ping.
`./gradlew build` also runs the plain-Java test suite. GitHub Actions builds the
jar and publishes it as a workflow artifact.