import com.typesafe.sbt.SbtNativePackager.autoImport.NativePackagerHelper.*
import com.typesafe.sbt.packager.docker.*
import org.scalajs.linker.interface.ModuleSplitStyle
import com.typesafe.sbt.packager.docker.DockerApiVersion

import scala.sys.process.*

// --- Variables ---

lazy val projectVersion = "2.4.4-gcr"
lazy val organizationName = "ru.trett"
lazy val scala3Version = "3.10.1"
lazy val circeVersion = "0.14.17"
lazy val htt4sVersion = "1.0.0-M50"
lazy val logs4catVersion = "2.8.0"
lazy val doobieVersion = "1.0.0-RC12"
lazy val jackson2Version = "2.23.1"
lazy val jackson3Version = "3.3.1"
lazy val customScalaOptions = Seq("-Wunused:imports", "-rewrite", "-source:3.4-migration")

// --- Task Keys ---

lazy val buildClientDist = taskKey[File]("Build client optimized package")
lazy val buildImage = taskKey[Unit]("Build docker image")
lazy val pushImage = taskKey[Unit]("Push docker image to remote repository")
lazy val generateFrontendAssets = taskKey[Seq[File]]("Build frontend and copy assets to managed resources")

// --- Common Settings ---

lazy val commonSettings = Seq(
    version := projectVersion,
    organization := organizationName,
    scalaVersion := scala3Version,
    scalacOptions ++= customScalaOptions,
    Compile / packageDoc / mappings := Seq()
)

inThisBuild(
    List(
        scalaVersion := scala3Version,
        semanticdbEnabled := true,
        semanticdbVersion := scalafixSemanticdb.revision,
        dependencyOverrides ++= Seq(
            "com.fasterxml.jackson.core" % "jackson-core" % jackson2Version,
            "com.fasterxml.jackson.core" % "jackson-databind" % jackson2Version,
            "com.fasterxml.jackson.datatype" % "jackson-datatype-jsr310" % jackson2Version,
            "tools.jackson.core" % "jackson-core" % jackson3Version,
            "tools.jackson.core" % "jackson-databind" % jackson3Version,
            "tools.jackson.dataformat" % "jackson-dataformat-yaml" % jackson3Version,
            "org.jsoup" % "jsoup" % "1.24.1"
        )
    )
)

// --- Projects ---

lazy val shared = crossProject(JSPlatform, JVMPlatform)
    .crossType(CrossType.Pure)
    .in(file("shared"))
    .settings(commonSettings)
    .settings(name := "shared")
    .jsSettings()
    .jvmSettings()

lazy val client = project
    .in(file("client"))
    .dependsOn(shared.js)
    .enablePlugins(ScalaJSPlugin, UniversalPlugin)
    .settings(commonSettings)
    .settings(
        scalaJSUseMainModuleInitializer := true,
        scalaJSLinkerConfig ~= {
            _.withModuleKind(ModuleKind.ESModule)
                .withModuleSplitStyle(ModuleSplitStyle.SmallModulesFor(List("client")))
        },
        Universal / mappings ++= directory(buildClientDist.value),
        libraryDependencies ++= Seq(
            "org.scala-js" %%% "scalajs-dom" % "2.8.1",
            "com.raquo" %%% "laminar" % "17.2.1",
            "be.doeraene" %%% "web-components-ui5" % "2.27.0",
            "io.github.cquiroz" %%% "scala-java-time-tzdb" % "2.11.0"
        ),
        libraryDependencies ++= Seq(
            "io.circe" %%% "circe-core",
            "io.circe" %%% "circe-generic",
            "io.circe" %%% "circe-parser"
        ).map(_ % circeVersion)
    )

lazy val server = project
    .in(file("server"))
    .dependsOn(shared.jvm)
    .enablePlugins(JavaAppPackaging, DockerPlugin, GraalVMNativeImagePlugin)
    .settings(commonSettings)
    .settings(
        name := "server",
        Compile / run / fork := true,
        watchSources ++= (client / Compile / watchSources).value,
        Compile / resourceGenerators += generateFrontendAssets.taskValue,
        // GraalVM Native Image Settings
        graalVMNativeImageOptions ++= Seq(
            "--no-fallback",
            "-H:+ReportExceptionStackTraces",
            "--verbose",
            "-march=x86-64-v3",
            "-H:IncludeResources=application\\.conf",
            "-H:IncludeResources=simplelogger\\.properties",
            "-H:IncludeResources=public/.*",
            "-H:DeadlockWatchdogInterval=900",
            "-Ob",
            "-J-Xmx12G",
            "-J-XX:ActiveProcessorCount=4",
            "--parallelism=4",
            "-R:MaxHeapSize=512m",
            "--initialize-at-build-time=org.slf4j",
            "--initialize-at-run-time=io.netty.channel.epoll.Epoll,io.netty.channel.epoll.Native,io.netty.channel.epoll.EpollEventLoop,io.netty.channel.epoll.EpollEventLoopGroup,io.netty.channel.kqueue.KQueue,io.netty.channel.kqueue.Native,io.netty.channel.kqueue.KQueueEventLoopGroup"
        ),
        // Docker Settings
        Docker / version := sys.env.get("DOCKER_TAG").getOrElse("local"),
        dockerPermissionStrategy := DockerPermissionStrategy.None,
        dockerBaseImage := "debian:12-slim",
        dockerApiVersion := Some(DockerApiVersion(1, 40)),
        dockerRepository := sys.env.get("REGISTRY"),
        dockerExposedPorts := Seq(8080),
        dockerCommands := {
            val commands = dockerCommands.value
            val filteredCommands = commands.filter {
                case Cmd("RUN", _*) => false
                case Cmd("USER", _*) => false
                case Cmd("ENTRYPOINT", _*) => false
                case Cmd("CMD", _*) => false
                case Cmd("WORKDIR", _*) => false
                case ExecCmd("ENTRYPOINT", _*) => false
                case ExecCmd("CMD", _*) => false
                case _ => true
            }
            filteredCommands ++ Seq(
                Cmd("RUN", "apt-get update && apt-get install -y ca-certificates && rm -rf /var/lib/apt/lists/*"),
                Cmd("WORKDIR", "/opt/docker"),
                ExecCmd("ENTRYPOINT", "/opt/docker/bin/server")
            )
        },
        Docker / mappings := {
            val nativeImage = (GraalVMNativeImage / packageBin).value
            val standardMappings = (Docker / mappings).value
            standardMappings.filter { case (_, path) =>
                !path.contains("bin/server") && !path.contains("lib/")
            } :+ (nativeImage -> "/opt/docker/bin/server")
        },
        // Dependencies
        libraryDependencies ++= Seq(
            "org.typelevel" %% "cats-effect" % "3.7.2",
            "com.github.cb372" %% "cats-retry" % "4.0.0",
            "org.slf4j" % "slf4j-api" % "2.0.20",
            "org.slf4j" % "slf4j-simple" % "2.0.20",
            "com.github.pureconfig" %% "pureconfig-core" % "0.17.12",
            "org.jsoup" % "jsoup" % "1.24.1",
            "com.github.jwt-scala" %% "jwt-circe" % "12.2.1"
        ),
        libraryDependencies ++= Seq(
            "org.http4s" %% "http4s-ember-server",
            "org.http4s" %% "http4s-ember-client",
            "org.http4s" %% "http4s-circe",
            "org.http4s" %% "http4s-dsl"
        ).map(_ % htt4sVersion),
        libraryDependencies ++= Seq(
            "org.typelevel" %% "log4cats-core",
            "org.typelevel" %% "log4cats-slf4j"
        ).map(_ % logs4catVersion),
        libraryDependencies ++= Seq(
            "io.circe" %%% "circe-core",
            "io.circe" %%% "circe-generic",
            "io.circe" %%% "circe-parser"
        ).map(_ % circeVersion),
        libraryDependencies ++= Seq(
            "org.tpolecat" %% "doobie-core",
            "org.tpolecat" %% "doobie-hikari",
            "org.tpolecat" %% "doobie-postgres",
            "org.tpolecat" %% "doobie-postgres-circe"
        ).map(_ % doobieVersion),
        dependencyOverrides += "org.postgresql" % "postgresql" % "42.7.15",
        libraryDependencies ++= Seq(
            "org.scalatest" %% "scalatest" % "3.2.20" % Test,
            "org.scalamock" %% "scalamock-scalatest" % "7.6.3" % Test,
            "org.testcontainers" % "testcontainers" % "2.0.5" % Test,
            "org.testcontainers" % "testcontainers-postgresql" % "2.0.5" % Test,
            "org.postgresql" % "postgresql" % "42.7.15" % Test
        )
    )

// --- Task Implementations ---

ThisBuild / buildClientDist := {
    Process("npm install", client.base).!
    Process("npm run build", client.base).!
    client.base / "dist"
}

buildImage := {
    (server / Docker / publishLocal).value
}

pushImage := {
    (server / Docker / publish).value
}

// Task to build the Scala.js frontend and copy the resulting assets (JS, CSS, HTML, etc.)
// from the client project to the server's managed resources directory.
// This allows the server to serve the frontend as static content.
server / generateFrontendAssets := {
    val distDir = buildClientDist.value
    val targetDir = (server / Compile / resourceManaged).value / "public"
    IO.copyDirectory(distDir, targetDir)
    (targetDir ** "*").get
}
