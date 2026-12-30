// noaidi -- PyPSA's power-system optimisation, ported to Scala 3.
//
// The network modules build linear programs and hand them to Prima, the first-order LP
// solver that started here and now lives at https://github.com/oluies/prima. It is a
// library dependency from Maven Central (`primaVersion` below), JVM and Scala.js alike.

ThisBuild / scalaVersion := "3.10.1"
ThisBuild / organization := "org.noaidi"
ThisBuild / version      := "0.1.0-SNAPSHOT"

// -deprecation and -feature rather than the compiler's defaults, which report
// both only as a count: "there were 3 deprecation warnings; re-run with
// -deprecation for details". That is how five calls to a method the standard
// library documents as able to crash your program sat here as an unnamed number
// until a compiler bump raised the count. A warning nobody can act on without
// re-running the build is a warning nobody reads.
//
// -Werror is not set here; ci.yml adds it with a `set` command on the gated steps of
// its `test` job, which the JDK matrix runs on each JDK. Not on every step that
// compiles: the kernel-split job invokes sbt without it, so this is where the gate is
// rather than a claim about coverage.
//
// What is written down below is only what has been measured, because the mechanism
// behind this has now had two wrong explanations in this file and both read as
// confidently as this one. On sbt 2.0.9, with an isolated cache:
//
//   cold server, `CI=true sbt`             sys.env.get("CI") == Some(true)
//   a server already running               the value it started with, whatever the
//                                          current client's environment says
//   server killed, fresh cache, CI unset   None
//
// So `sys.env` in a build file is not unreadable -- a cold server does inherit the
// client's environment, and CI cold-starts one per job, so an env-var gate would in
// fact have worked there. What it is not is *stable* across invocations: the server
// keeps the evaluation it loaded with, so the same command in the same directory
// answers differently depending on what started the server. A gate whose value depends
// on that is one nobody can reproduce, which is reason enough to pass the flag on the
// command line instead. `referenceEnv` further down reaches the same *conclusion* for
// the goldens path, by the same route ci.yml takes here; its mechanism is corrected
// below rather than cited, since the blanket version it used to give is the one these
// measurements disprove.
//
// The other half was self-inflicted, and is kept because the symptom reads exactly like
// a build defect: each `set ThisBuild / scalacOptions += "-Werror"` accumulates in that
// same long-lived server, and a session's worth had stacked up -- `show
// networkLopf/Compile/scalacOptions` printed the flag fourteen times. `show` is the
// diagnostic; killing the server is the cure. A flag that is *on* when nothing asked
// for it fails builds rather than passing them, so the next person to meet it will be
// debugging a compile error with a misleading cause.
ThisBuild / scalacOptions ++= Seq("-deprecation", "-feature")

val munitVersion  = "1.3.7"
// Prima, from Maven Central. `prima-ojalgo` is a test dependency only, and brings the
// ojAlgo it was built against (57.x, which loads on every JDK in the matrix).
// CI's prima-vs-highs job reads this line too, and installs `prima-lp` from PyPI at the same
// version: a bump needs the release on PyPI as well as on Central. Keep it one line, the
// value in double quotes.
val primaVersion = "0.6.1"
val scalajsDomVersion = "2.8.1"
val scalaJavaTimeVersion = "2.6.0"

// Note for CI and for anyone reading test output: under sbt 2 the `test` task is
// incremental and will happily report success having run nothing. Use `testFull`
// whenever the result is meant to prove anything.
lazy val commonSettings = Seq(
  libraryDependencies += "org.scalameta" %% "munit" % munitVersion % Test
)

// ---------------------------------------------------------------------------- Scala.js
//
// The same sources as `networkModel`, `networkPf` and `networkLopf`, compiled to
// JavaScript. Not a `crossProject`: that would move every source file into a `.jvm`/`.js`
// layout and touch every module that depends on these, which is a large change to make in
// order to answer a question. These projects point `unmanagedSourceDirectories` at the
// existing sources instead, so there is exactly one copy of the code and the JVM build is
// untouched. Prima's own Scala.js build comes from Maven Central as `prima-core_sjs1_3`.
//
// The only `java.nio.file` in `network-model` is in `Schema.fromFile` and
// `CsvReader.read`, which the Scala.js linker drops as unreachable -- a browser fetches
// over HTTP rather than reading a path.
lazy val scalaJsSettings = Seq(
  // `%%%` is not available in the sbt 2 build of sbt-scalajs, so the platform suffix is
  // written out. `_sjs1_3` is exactly what `%%%` would have produced: Scala.js 1.x,
  // Scala 3.
  libraryDependencies += "org.scalameta" % s"munit_sjs1_3" % munitVersion % Test,
  // The JVM build fails a run that executed nothing; the JS build has the same hazard and
  // the same answer.
  Test / testOptions += Tests.Argument("+l"),
)

lazy val networkModelJs = project
  .in(file("modules/network-model-js"))
  .enablePlugins(ScalaJSPlugin)
  .settings(scalaJsSettings)
  .settings(
    name := "network-model-js",
    libraryDependencies += "com.lihaoyi" % "upickle_sjs1_3" % upickleVersion,
    Compile / unmanagedSourceDirectories := Seq((networkModel / Compile / scalaSource).value),
    // `StandardTypeLibrary` reads a classpath resource, which a browser has none of. It is
    // the only file in the module that has to differ, which is why it is a file.
    Compile / unmanagedSources / excludeFilter :=
      HiddenFileFilter || "StandardTypeLibrary.scala",
    // Its replacement embeds the same CSVs, generated from `src/main/resources` at build
    // time. Generated rather than committed so there is still one copy of the data: a line
    // type added to the library reaches both platforms or neither, and the drift test in
    // `network-model` keeps the JVM side honest about the file's contents.
    Compile / sourceGenerators += Def.task {
      val resources = (networkModel / Compile / resourceDirectory).value /
        "org" / "noaidi" / "network" / "standard_types"
      val target = (Compile / sourceManaged).value /
        "org" / "noaidi" / "network" / "StandardTypeLibrary.scala"
      val entries = IO.listFiles(resources)
        .filter(_.getName.endsWith(".csv"))
        .sortBy(_.getName)
        .map { file =>
          val name = file.getName.stripSuffix(".csv")
          // A triple-quoted literal would break on any CSV containing one; escaping is
          // cheap and cannot.
          val escaped = IO.read(file)
            .replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "")
          s"""    case "$name" => "$escaped""""
        }
      val body =
        s"""package org.noaidi.network
           |
           |// Generated by build.sbt from modules/network-model/src/main/resources. Do not
           |// edit: the JVM build reads those same files from the classpath, and this exists
           |// only because a browser has no classpath to read them from.
           |private[network] object StandardTypeLibrary:
           |  def text(listName: String): String = listName match
           |${entries.mkString("\n")}
           |    case other =>
           |      throw new IllegalStateException(s"no standard type library for $$other")
           |""".stripMargin
      IO.write(target, body)
      Seq(target)
    }.taskValue,
  )

lazy val networkPfJs = project
  .in(file("modules/network-pf-js"))
  .enablePlugins(ScalaJSPlugin)
  .dependsOn(networkModelJs)
  .settings(scalaJsSettings)
  .settings(
    name := "network-pf-js",
    Compile / unmanagedSourceDirectories := Seq((networkPf / Compile / scalaSource).value),
  )

// The module that makes the port do something, and the only one that needed a library
// rather than an exclusion: `java.time` is confined to `HydroOps.scala` -- eight uses of
// `LocalDate`, `DayOfWeek`, `DateTimeFormatter` and `TemporalAdjusters`, for the calendar
// day and ISO week the reservoir limits are measured over -- and `scala-java-time` is a
// reimplementation of exactly that for Scala.js. No source changes.
lazy val networkLopfJs = project
  .in(file("modules/network-lopf-js"))
  .enablePlugins(ScalaJSPlugin)
  .dependsOn(networkModelJs, networkPfJs)
  .settings(scalaJsSettings)
  .settings(
    name := "network-lopf-js",
    libraryDependencies ++= Seq(
      "io.github.cquiroz" % "scala-java-time_sjs1_3" % scalaJavaTimeVersion,
      "io.github.oluies"  % "prima-core_sjs1_3"      % primaVersion,
    ),
    Compile / unmanagedSourceDirectories := Seq((networkLopf / Compile / scalaSource).value),
  )

// `network-io` is deliberately not here: it reads and writes HDF5 through `jhdf`, a Java
// library, and a browser has no filesystem to point it at.

// One entry point for the JavaScript half. `demoJs/fullLinkJS` covers `networkModelJs`,
// `networkPfJs` and `networkLopfJs`, because it depends on all three -- linking is what
// fails on a JVM-only class the reachability analysis cannot drop, and compiling alone
// does not. Prima's own JavaScript suites run in the Prima repository, against the
// artifact this links.
addCommandAlias(
  "crossJs",
  "demoJs/fullLinkJS",
)

// The demo itself: a page that builds a network from what the sliders say, turns it into a
// linear program through the real `Lopf`, and solves it with Prima -- in the browser, with
// no server in the loop.
lazy val demoJs = project
  .in(file("modules/demo-js"))
  .enablePlugins(ScalaJSPlugin)
  .dependsOn(networkModelJs, networkLopfJs)
  .settings(scalaJsSettings)
  .settings(
    name := "demo-js",
    scalaJSUseMainModuleInitializer := true,
    libraryDependencies ++= Seq(
      "org.scala-js"     % "scalajs-dom_sjs1_3" % scalajsDomVersion,
      "io.github.oluies" % "prima-core_sjs1_3"  % primaVersion,
    ),
  )

// L0: the network data model.
//
// PyPSA's component model is dynamic — types and attributes come from metadata,
// and users add their own — so the store is schema-driven rather than a fixed
// set of case classes. The schema is read from the pinned PyPSA install's own
// registry (reference/goldens/schema.json), which is why upickle is here.
val upickleVersion = "4.4.3"
val duckdbVersion  = "2.0.1.0"
val openlineageVersion = "1.56.0"
val jhdfVersion    = "0.16.0"

// Where the network modules find the goldens and the port's own sources.
//
// `NOAIDI_SOURCES` is for `SchemaSweepSuite`, which searches the port as text
// rather than through the classpath: the modules above network-model are not on
// it, and the question it asks is what the code says rather than what it exports.
//
// Neither is read from the ambient environment, and the reason is worth writing
// down because the obvious `sys.env.getOrElse` here compiles, reads correctly,
// and does nothing useful. A build-load-time `sys.env` read is not stable across
// invocations: a cold server does inherit the client's environment, but a server
// already running answers from the environment it started with, so the same command
// in the same directory gives different answers depending on what started the
// server. A run meant to test a different schema can therefore quietly test the
// pinned one. The measurements are at the top of this file, above the
// `scalacOptions` setting.
//
// This paragraph used to say the thin client never shares its environment with the
// server. That is false on a cold start, and the correction is here rather than only
// there because a wrong mechanism with a right conclusion is the shape that spreads.
// The PyPSA drift workflow overrides the path with an sbt `set` command, which
// travels with the command line and does not depend on any of this.
def referenceEnv(base: File): Map[String, String] = Map(
  "NOAIDI_GOLDENS" -> (base / "reference" / "goldens").getAbsolutePath,
  "NOAIDI_SOURCES" -> (base / "modules").getAbsolutePath,
  // Absolute for the same reason as the two above, and the reason is worth
  // repeating rather than inferring: `Test / fork` does not run from the
  // repository root, so a relative default in the suite resolves to nothing and
  // every test that needs the fixtures reports as *skipped* rather than failed.
  // Seven of them did exactly that before this line existed, which is the quiet
  // half of the failure -- a green run over an empty assumption.
  "NOAIDI_NORDPSA" -> (base / "reference" / "nordpsa").getAbsolutePath,
)

lazy val networkModel = project
  .in(file("modules/network-model"))
  .settings(commonSettings)
  .settings(
    name := "network-model",
    libraryDependencies += "com.lihaoyi" %% "upickle" % upickleVersion,
    // The goldens are the schema's source of truth, so tests read them from the
    // repository rather than from a copy under test resources.
    Test / envVars ++= referenceEnv((ThisBuild / baseDirectory).value),
    Test / fork := true,
  )

// L2: linear optimal power flow. The first module that makes the port *do*
// something -- it turns a Network into an LpProblem, hands it to Prima, and maps
// the solution back.
lazy val networkLopf = project
  .in(file("modules/network-lopf"))
  // Depends on network-pf for the outage factors SCLOPF needs. Those are a
  // power-flow sensitivity, not an optimisation concept, so they belong there --
  // and having the security-constrained model import them is what keeps one
  // definition of susceptance and slack across both layers.
  // ojAlgo in test scope only, and only to prove the point of the `LpSolver`
  // parameter `solve` now takes: an L2 model that can only be solved by the
  // solver it was written against is not solver-agnostic, whatever its type
  // signature says.
  .dependsOn(networkModel % "compile->compile;test->test", networkPf)
  .settings(commonSettings)
  .settings(
    name := "network-lopf",
    // JVM-only sources, beside the shared `src/main/scala` that `networkLopfJs` compiles too.
    // `ParallelPdhg` is here because Prima's `ParallelKernels` runs threads, and its Scala.js
    // build has neither the class nor threads to run.
    Compile / unmanagedSourceDirectories += baseDirectory.value / "src" / "main" / "scala-jvm",
    libraryDependencies ++= Seq(
      "io.github.oluies" %% "prima-core"   % primaVersion,
      "io.github.oluies" %% "prima-ojalgo" % primaVersion % Test,
    ),
    Test / fork := true,
    // `KernelSplit` can run the solve on Prima's `VectorKernels`, which uses
    // `jdk.incubator.vector`. The JVM resolves an incubator module only when told to,
    // and only a forked JVM receives `javaOptions` -- hence both settings.
    Test / javaOptions += "--add-modules=jdk.incubator.vector",
    Test / envVars ++= referenceEnv((ThisBuild / baseDirectory).value),
  )

// L2: linear power flow. Deliberately independent of Prima -- LPF is a linear
// *solve*, not an optimisation, so dragging in an LP solver would misrepresent
// the problem and couple two layers that have no reason to meet.
lazy val networkPf = project
  .in(file("modules/network-pf"))
  .dependsOn(networkModel % "compile->compile;test->test")
  .settings(commonSettings)
  .settings(
    name := "network-pf",
    Test / fork := true,
    Test / envVars ++= referenceEnv((ThisBuild / baseDirectory).value),
  )

// L1: PyPSA's binary formats. Both netCDF-4 and PyPSA's .h5 are HDF5
// containers, so one pure-Java HDF5 reader serves both -- jhdf is MIT, which
// sits fine alongside this build's Apache-2.0.
lazy val networkIo = project
  .in(file("modules/network-io"))
  .dependsOn(networkModel % "compile->compile;test->test")
  .settings(commonSettings)
  .settings(
    name := "network-io",
    libraryDependencies += "io.jhdf" % "jhdf" % jhdfVersion,
    Test / fork := true,
    Test / envVars ++= referenceEnv((ThisBuild / baseDirectory).value),
  )

// L3: statistics over a solved result, answered in SQL.
//
// DuckDB as a CONSUMER of the solve, never as the store underneath it. PyPSA's `statistics`
// is nineteen metrics over seven grouping dimensions and three time aggregations, which is
// group-by-and-aggregate with a cross product -- nineteen hand-written folds each carrying
// its own grouping parameter is the version that rots. See `docs/network-stats-design.md`
// for why the same argument does NOT extend to `network-model`.
//
// JVM only, and deliberately so. DuckDB is a JNI library; DuckDB-Wasm is a separate artifact
// with an async Arrow API, and no single Scala source targets both. There is no
// `networkStatsJs` and there must not be one: `demoJs` links `networkModelJs` and solves an
// LP in the browser, so a native dependency anywhere in that graph ends the demo.
lazy val networkStats = project
  .in(file("modules/network-stats"))
  // `test->test` for `CsvFixtures`, which is where the golden-network loading lives.
  .dependsOn(networkLopf % "compile->compile;test->test", networkModel % "compile->compile;test->test")
  .settings(commonSettings)
  .settings(
    name := "network-stats",
    // Forked, because DuckDB loads a native library into the JVM and sbt reuses its own.
    Test / fork := true,
    // The goldens hold PyPSA's own `statistics`, which is what the metrics are compared
    // against. Absolute, for the reason `referenceEnv` gives: a forked test JVM does not run
    // from the repository root, so a relative default resolves to nothing and every test
    // that needs the fixtures reports as SKIPPED rather than failed.
    Test / envVars ++= referenceEnv((ThisBuild / baseDirectory).value),
    libraryDependencies ++= Seq(
      "org.duckdb" % "duckdb_jdbc" % duckdbVersion,
      // `Lineage` reads DuckDB's own serialised parse of each view. upickle arrives here
      // transitively through network-model, and is named anyway: a module that parses JSON
      // should say so, or the day network-model stops needing it this one breaks for a
      // reason that is nowhere written down.
      "com.lihaoyi" %% "upickle" % upickleVersion,
      // `OpenLineageSink`, and nothing else in the module, needs this. It is a large tree --
      // seven Jackson artifacts, an HTTP client, commons-logging and micrometer -- against
      // one jar for the database itself, which is why the emission sits behind
      // `LineageSink` rather than inside `Lineage`: the derivation and its tests never touch
      // any of it.
      "io.openlineage" % "openlineage-java" % openlineageVersion,
    ),
  )

lazy val root = project
  .in(file("."))
  .aggregate(
    networkModel,
    networkLopf,
    networkPf,
    networkIo,
    networkStats,
  )
  .settings(
    name := "noaidi",
    publish / skip := true,
  )
