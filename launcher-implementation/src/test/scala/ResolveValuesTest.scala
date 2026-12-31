/*
 * sbt
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package xsbt.boot

import java.io.File
import java.nio.file.Files

object ResolveValuesTest extends verify.BasicTestSuite:
  private val key = Configuration.MavenCentralMirrorProperty
  private val fromFile = "https://file.example.com/maven2/"
  private val fromProp = "https://prop.example.com/maven2/"

  test("the Maven Central mirror is absent by default") {
    val actual = resolve("sbt.version=2.1.3")
    assert(actual.isEmpty)
  }

  test("the Maven Central mirror is read from the properties file") {
    val actual = resolve(s"$key = $fromFile ")
    assert(actual.contains(fromFile))
  }

  test("the system property wins over the properties file") {
    val actual = resolve(s"$key=$fromFile", prop = Some(fromProp))
    assert(actual.contains(fromProp))
  }

  test("a blank system property disables the mirror") {
    val actual = resolve(s"$key=$fromFile", prop = Some(""))
    assert(actual.isEmpty)
  }

  test("the mirror is ignored when the repositories are overridden") {
    val actual = resolve(s"$key=$fromFile", overrideRepos = true)
    assert(actual.isEmpty)
  }

  test("the mirror must use https") {
    intercept[BootException] {
      resolve(s"$key=http://file.example.com/maven2/")
      ()
    }
  }

  test("the mirror survives path resolution") {
    val options = IvyOptions(None, Classifiers(Nil, Nil), Nil, Nil, false, Some(fromFile))
    val actual = options.map(identity).mavenCentralMirror
    assert(actual.contains(fromFile))
  }

  private def resolve(
      content: String,
      prop: Option[String] = None,
      overrideRepos: Boolean = false
  ): Option[String] =
    val file = Files.createTempFile("launcher-resolve-values", ".properties")
    val saved = sys.props.get(key)
    try
      Files.write(file, content.getBytes("UTF-8"))
      prop.foreach(sys.props.update(key, _))
      ResolveValues(config(file.toFile, overrideRepos)).ivyConfiguration.mavenCentralMirror
    finally
      sys.props.remove(key)
      saved.foreach(sys.props.update(key, _))
      Files.deleteIfExists(file)

  private def config(properties: File, overrideRepos: Boolean): LaunchConfiguration =
    (new ConfigurationParser)(
      s"""|[scala]
          |  version: 3.3.8
          |[app]
          |  org: org.scala-sbt
          |  name: sbt
          |  version: 2.1.3
          |  class: sbt.xMain
          |[boot]
          |  properties: ${properties.getAbsolutePath}
          |[ivy]
          |  override-build-repos: $overrideRepos
          |""".stripMargin
    )
