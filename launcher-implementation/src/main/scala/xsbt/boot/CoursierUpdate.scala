/*
 * sbt
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package xsbt.boot

import Pre.*
import coursier.*
import coursier.cache.{ CacheDefaults, FileCache }
import coursier.core.{ Publication, Repository }
import coursier.credentials.{ DirectCredentials, Password }
import coursier.ivy.IvyRepository
import coursier.maven.MavenRepository
import coursier.params.{ MavenMirror, Mirror, ResolutionParams }
import coursier.version.VersionConstraint
import java.io.{ File, FileWriter, PrintWriter }
import java.nio.file.{ Files, StandardCopyOption }
import java.util.Properties
import java.util.regex.Pattern
import BootConfiguration.*
import UpdateTarget.*
import scala.annotation.nowarn

class CousierUpdate(config: UpdateConfiguration):
  import config.{ bootDirectory, getScalaVersion, resolutionCacheBase, scalaVersion, scalaOrg }

  private def logFile = new File(bootDirectory, UpdateLogName)
  private val logWriter = new PrintWriter(new FileWriter(logFile))

  private def defaultCacheLocation: File =
    def absoluteFile(path: String): File = new File(path).getAbsoluteFile()
    def windowsCacheDirectory: File =
      // Per discussion in https://github.com/dirs-dev/directories-jvm/issues/43,
      // LOCALAPPDATA environment variable may NOT represent the one-true
      // Known Folders API (https://docs.microsoft.com/en-us/windows/win32/shell/knownfolderid)
      // in case the user happened to have set the LOCALAPPDATA environmental variable.
      // Given that there's no reliable way of accessing this API from JVM, I think it's actually
      // better to use the LOCALAPPDATA as the first place to look.
      // When it is not found, it will fall back to $HOME/AppData/Local.
      // For the purpose of picking the Coursier cache directory, it's better to be
      // fast, reliable, and predictable rather than strict adherence to Microsoft.
      val base =
        sys.env
          .get("LOCALAPPDATA")
          .map(absoluteFile)
          .getOrElse(new File(new File(Pre.userHome.getAbsoluteFile, "AppData"), "Local"))
      new File(new File(new File(base, "Coursier"), "Cache"), "v1")
    sys.props
      .get("sbt.coursier.home")
      .map(home => new File(absoluteFile(home), "cache"))
      .orElse(sys.env.get("COURSIER_CACHE").map(absoluteFile))
      .orElse(sys.props.get("coursier.cache").map(absoluteFile)) match
      case Some(dir) => dir
      case _         =>
        if isWindows then windowsCacheDirectory
        else CacheDefaults.location

  /** HTTP User-Agent, overridable with -Dsbt.http.agent (same property as sbt). */
  private def userAgent: String =
    sys.props.get("sbt.http.agent").getOrElse {
      s"Coursier/${BuildInfo.coursierVersion} (+https://github.com/coursier) " +
        s"sbt-launcher/${BuildInfo.version} (+https://www.scala-sbt.org/)"
    }

  private lazy val coursierCache =
    import coursier.util.Task
    val credentials = bootCredentials
    val cache = credentials.foldLeft(
      FileCache(defaultCacheLocation)(using Task.sync).withUserAgent(userAgent)
    ) {
      _.addCredentials(_)
    }
    cache

  private def mirrors: Seq[Mirror] =
    config.mavenCentralMirror.toList.map(MavenMirror(_, Repositories.central.root)) :::
      Resolve.defaultMirrors.toList

  def apply(target: UpdateTarget, reason: String): UpdateResult =
    try update(target, reason)
    catch
      case e: Throwable =>
        e.printStackTrace(logWriter)
        log("[error] [launcher] " + e.toString)
        new UpdateResult(false, None, None)
    finally delete(resolutionCacheBase)

  private def update(target: UpdateTarget, reason: String): UpdateResult =
    val deps = target match
      case u: UpdateScala =>
        val scalaVersion = getScalaVersion
        val scalaOrgString = if scalaOrg != ScalaOrg then scalaOrg + " " else ""
        Console.err.println(
          s"[info] [launcher] getting ${scalaOrgString}Scala $scalaVersion ${reason}..."
        )
        scalaVersion match
          case sv if sv.startsWith("2.") =>
            withPublication(
              Dependency(
                Module(Organization(scalaOrg), ModuleName(CompilerModuleName)),
                VersionConstraint(scalaVersion)
              ),
              u.classifiers
            ) :::
              withPublication(
                Dependency(
                  Module(Organization(scalaOrg), ModuleName(LibraryModuleName)),
                  VersionConstraint(scalaVersion)
                ),
                u.classifiers
              )
          case sv if sv.startsWith("3.") =>
            withPublication(
              Dependency(
                Module(Organization(scalaOrg), ModuleName(Compiler3ModuleName)),
                VersionConstraint(scalaVersion)
              ),
              u.classifiers
            ) :::
              withPublication(
                Dependency(
                  Module(Organization(scalaOrg), ModuleName(Library3ModuleName)),
                  VersionConstraint(scalaVersion)
                ),
                u.classifiers
              )
          case _ =>
            sys.error("unsupported Scala version " + scalaVersion)
      case u: UpdateApp =>
        val app = u.id
        val resolvedName = (app.crossVersioned, scalaVersion) match
          case (xsbti.CrossValue.Full, Some(sv))   => app.getName + "_" + sv
          case (xsbti.CrossValue.Binary, Some(sv)) =>
            app.getName + "_" + CrossVersionUtil.binaryScalaVersion(sv)
          case _ => app.getName
        Console.err.println(
          s"[info] [launcher] getting ${app.groupID} $resolvedName ${app.getVersion} $reason (this may take some time)..."
        )
        withPublication(
          Dependency(
            Module(Organization(app.groupID), ModuleName(resolvedName)),
            VersionConstraint(app.getVersion)
          ),
          u.classifiers
        ) :::
          (scalaVersion match
            case Some(sv) if sv.startsWith("3.") =>
              withPublication(
                Dependency(
                  Module(Organization(scalaOrg), ModuleName(Library3ModuleName)),
                  VersionConstraint(sv)
                ),
                u.classifiers
              )
            case Some(sv) if sv.startsWith("2.") =>
              withPublication(
                Dependency(
                  Module(Organization(scalaOrg), ModuleName(LibraryModuleName)),
                  VersionConstraint(sv)
                ),
                u.classifiers
              )
            case _ => Nil)
    update(target, deps)

  private def detectScalaVersion(dependencySet: Set[Dependency]): Option[String] =
    def detectScalaVersion3: Option[String] =
      dependencySet.collectFirst {
        case d: Dependency
            if d.module == Module(Organization(scalaOrg), ModuleName(Library3ModuleName)) =>
          d.versionConstraint.asString
      }
    def detectScalaVersion2: Option[String] =
      dependencySet.collectFirst {
        case d: Dependency
            if d.module == Module(Organization(scalaOrg), ModuleName(LibraryModuleName)) =>
          d.versionConstraint.asString
      }
    detectScalaVersion3.orElse(detectScalaVersion2)

  /** Runs the resolve and retrieve for the given moduleID, which has had its dependencies added already. */
  private def update(
      target: UpdateTarget,
      deps: List[Dependency]
  ): UpdateResult =
    val repos = config.repositories.flatMap(toCoursierRepository)
    val params = scalaVersion match
      case Some(sv) if sv != "auto" =>
        ResolutionParams()
          .withScalaVersion(sv)
          .withForceScalaVersion(true)
      case _ =>
        detectScalaVersion(deps.toSet) match
          case Some(sv) =>
            ResolutionParams()
              .withScalaVersion(sv)
              .withForceScalaVersion(true)
          case _ =>
            ResolutionParams()
    val r: Resolution = Resolve()
      .copy(
        cache = coursierCache,
        repositories = repos,
        mirrors = mirrors,
        resolutionParams = params
      )
      .addDependencies(deps*)
      .run()
    val actualScalaVersion = detectScalaVersion(r.dependencySet.set)
    val retrieveDir = target match
      case _: UpdateScala =>
        new File(new File(bootDirectory, baseDirectoryName(scalaOrg, scalaVersion)), "lib")
      case u: UpdateApp =>
        new File(
          new File(bootDirectory, baseDirectoryName(scalaOrg, actualScalaVersion)),
          appDirectoryName(u.id.toID, File.separator)
        )
    val isScala = target match
      case _: UpdateScala => true
      case _: UpdateApp   => false
    val depVersion: Option[String] = target match
      case _: UpdateScala => scalaVersion
      case u: UpdateApp   => Some(Value.get(u.id.version))
    val isSbt = target match
      case _: UpdateScala => false
      case u: UpdateApp   => Some(Value.get(u.id.name)) == Some("sbt")
    val isZeroDot = depVersion match
      case Some(v) => v.startsWith("0.")
      case _       => false
    if !retrieveDir.exists then Files.createDirectories(retrieveDir.toPath)
    val downloadedJars = Fetch()
      .withCache(coursierCache)
      .addDependencies(deps*)
      .withRepositories(repos)
      .withMirrors(mirrors)
      .withResolutionParams(params)
      .run()
    downloadedJars foreach { downloaded =>
      val t =
        if isScala then
          val name = downloaded.getName match
            case n if n.startsWith("scala-compiler") => "scala-compiler.jar"
            case n if n.startsWith("scala-library")  => "scala-library.jar"
            case n if n.startsWith("scala-reflect")  => "scala-reflect.jar"
            case n                                   => n
          new File(retrieveDir, name)
        else if isSbt && downloaded.getName == "interface.jar" && isZeroDot then
          val componentDir = new File(retrieveDir, "xsbti")
          Files.createDirectories(componentDir.toPath)
          new File(componentDir, downloaded.getName)
        else
          val name = downloaded.getName match
            // https://github.com/sbt/sbt/issues/6432
            // sbt expects test-interface JAR to be called test-interface-1.0.jar with
            // version number, but sometimes it doesn't have it.
            case "test-interface.jar" =>
              if Pattern.matches("""[0-9.]+""", downloaded.getParentFile.getName) then
                "test-interface-" + downloaded.getParentFile.getName + ".jar"
              else "test-interface-0.0.jar"
            case n => n
          new File(retrieveDir, name)
      val isSkip =
        isScala && (downloaded.getName match
          case n if n.startsWith("compiler-interface") => true
          case n if n.startsWith("util-interface")     => true
          case _                                       => false)
      if isSkip then ()
      else
        Files.copy(downloaded.toPath, t.toPath, StandardCopyOption.REPLACE_EXISTING)
        ()
    }
    new UpdateResult(true, actualScalaVersion, depVersion)

  def withPublication(d: Dependency, classifiers: List[String]): List[Dependency] =
    if classifiers.isEmpty then List(d)
    else
      classifiers.map(c => d.copy(publication = Publication.empty.copy(classifier = Classifier(c))))

  def bootCredentials =
    val optionProps =
      Option(System.getProperty("sbt.boot.credentials")) orElse
        Option(System.getenv("SBT_CREDENTIALS")) map (path =>
          Pre.readProperties(new File(substituteTilde(path)))
        )
    def extractCredentials(
        keys: (String, String, String, String)
    )(props: Properties): Option[DirectCredentials] =
      val List(realm, host, user, password) =
        keys.productIterator.map(key => props.getProperty(key.toString)).toList
      if host != null && user != null && password != null then
        Some(
          DirectCredentials().copy(
            host = host,
            usernameOpt = Some(user),
            passwordOpt = Some(Password(password)),
            realm = Option(realm).filter(_.nonEmpty),
            httpsOnly = false,
            matchHost = true
          )
        )
      else None
    (optionProps match
      case Some(props) => extractCredentials(("realm", "host", "user", "password"))(props)
      case None        => None
    ).toList :::
      (extractCredentials(
        ("sbt.boot.realm", "sbt.boot.host", "sbt.boot.user", "sbt.boot.password")
      )(
        System.getProperties
      )).toList

  @nowarn
  def toCoursierRepository(repo: xsbti.Repository): Seq[Repository] =
    import xsbti.Predefined.*
    repo match
      case m: xsbti.MavenRepository =>
        mavenRepository(m.url.toString) :: Nil
      case i: xsbti.IvyRepository =>
        ivyRepository(
          i.id,
          i.url.toString,
          i.ivyPattern,
          i.artifactPattern,
          i.mavenCompatible,
          i.descriptorOptional,
          i.skipConsistencyCheck,
          i.allowInsecureProtocol
        ) :: Nil
      case p: xsbti.PredefinedRepository =>
        p.id match
          case Local =>
            localRepository :: Nil
          case MavenLocal =>
            val localDir = new File(new File(Pre.userHome, ".m2"), "repository")
            mavenRepository(localDir.toPath.toUri.toString) :: Nil
          case MavenCentral =>
            Repositories.central :: Nil
          case SonatypeOSSReleases =>
            Repositories.sonatype("releases") :: Nil
          case SonatypeOSSSnapshots =>
            Repositories.sonatype("snapshots") :: Nil
          case Jcenter | ScalaToolsReleases | ScalaToolsSnapshots =>
            log(
              s"[warn] [launcher] ${p.id} is deprecated or no longer available; remove from repositories"
            )
            Nil

  private def mavenRepository(root0: String): MavenRepository =
    val root = if root0.endsWith("/") then root0 else root0 + "/"
    MavenRepository(root)

  /** Uses the pattern defined in BuildConfiguration to download sbt from Google code. */
  @nowarn
  private def ivyRepository(
      id: String,
      base: String,
      ivyPattern: String,
      artifactPattern: String,
      mavenCompatible: Boolean,
      descriptorOptional: Boolean,
      skipConsistencyCheck: Boolean,
      allowInsecureProtocol: Boolean
  ): IvyRepository =
    IvyRepository
      .parse(
        base + artifactPattern,
        Some(base + ivyPattern),
      )
      .toOption
      .get

  private def localRepository: IvyRepository =
    val localDir = new File(new File(Pre.userHome, ".ivy2"), "local")
    val root0 = localDir.toPath.toUri.toASCIIString
    val root = if root0.endsWith("/") then root0 else root0 + "/"
    IvyRepository
      .parse(
        root + LocalArtifactPattern,
        Some(root + LocalIvyPattern)
      )
      .toOption
      .get

  /** Logs the given message to a file and to the console. */
  private def log(msg: String) =
    try logWriter.println(msg)
    catch
      case e: Exception =>
        Console.err.println("[error] [launcher] error writing to update log file: " + e.toString)
    Console.err.println(msg)
