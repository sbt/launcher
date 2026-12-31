/*
 * sbt
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package xsbt.boot

import Pre.*

object ResolveValues:
  def apply(conf: LaunchConfiguration): LaunchConfiguration = (new ResolveValues(conf))()
  private def trim(s: String): Option[String] = if s eq null then None else notEmpty(s.trim)
  private def notEmpty(s: String): Option[String] = if isEmpty(s) then None else Some(s)

import ResolveValues.trim
final class ResolveValues(conf: LaunchConfiguration):
  private def propertiesFile = conf.boot.properties
  private lazy val properties = readProperties(propertiesFile)
  def apply(): LaunchConfiguration =
    import conf.*
    val scalaVersion = resolve(conf.scalaVersion)
    val appVersion = resolve(app.version)
    val appName = resolve(app.name)
    val classifiers = resolveClassifiers(ivyConfiguration.classifiers)
    withNameAndVersions(scalaVersion, appVersion, appName, classifiers, mavenCentralMirror)

  /** The system property wins over the properties file; setting it to blank disables the mirror. */
  private def mavenCentralMirror: Option[String] =
    val key = Configuration.MavenCentralMirrorProperty
    if conf.ivyConfiguration.isOverrideRepositories then None
    else
      val mirror = sys.props.get(key).orElse(Option(properties.getProperty(key))).flatMap(trim)
      mirror.foreach: url =>
        if !url.startsWith("https://") then Pre.error(s"$key must be an https URL, but was '$url'")
      mirror
  def resolveClassifiers(classifiers: Classifiers): Classifiers =
    import ConfigurationParser.readIDs
    // the added "" ensures that the main jars are retrieved
    val scalaClassifiers = "" :: resolve(classifiers.forScala)
    val appClassifiers = "" :: resolve(classifiers.app)
    Classifiers(Value.Explicit(scalaClassifiers), Value.Explicit(appClassifiers))
  def resolve[T](v: Value[T])(using read: String => T): T =
    v match
      case e: Value.Explicit[?] => e.value
      case i: Value.Implicit[?] =>
        trim(properties.getProperty(i.name))
          .map(read)
          .orElse(i.default)
          .getOrElse(sys.error("no " + i.name + " specified in " + propertiesFile))
