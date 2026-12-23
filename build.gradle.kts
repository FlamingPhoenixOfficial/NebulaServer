plugins {
    java
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

tasks.jar {
    archiveFileName.set("NebulaServer.jar")
    manifest {
        attributes("Main-Class" to "nebulaserver.Main")
    }
}

val plainJavaTest = tasks.register<JavaExec>("plainJavaTest") {
    group = "verification"
    description = "Runs the plain-Java test suite."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("nebulaserver.AllTests")
}

tasks.test {
    enabled = false
}

tasks.check {
    dependsOn(plainJavaTest)
}
