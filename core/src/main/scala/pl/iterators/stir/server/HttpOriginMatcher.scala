package pl.iterators.stir.server

import org.http4s.Uri
import org.http4s.headers.Origin

/**
 * Decides which origins the `cors` directive allows. Besides the matchers of the companion object any function can be
 * one: `val matcher: HttpOriginMatcher = origin => origin.port.contains(8080)`.
 */
@FunctionalInterface
trait HttpOriginMatcher {
  def matches(origin: Origin.Host): Boolean
}

object HttpOriginMatcher {

  /** Matches every origin, the `null` origin included. */
  case object `*` extends HttpOriginMatcher {
    def matches(origin: Origin.Host): Boolean = true
  }

  private final class OneOf(origins: Seq[Origin.Host], wildcards: Boolean) extends HttpOriginMatcher {
    def matches(origin: Origin.Host): Boolean =
      origins.exists(allowed => allowed == origin || wildcards && isSubDomain(origin, allowed))

    override def toString: String = origins.map(_.renderString).mkString(" ")
  }

  /** http4s reads an IP address in a request as one, which never equals a `RegName`. */
  private def readAddress(origin: Origin.Host): Origin.Host = origin.host match {
    case Uri.RegName(name) =>
      Uri.Host.fromString(name.toString) match {
        case Right(address @ (_: Uri.Ipv4Address | _: Uri.Ipv6Address)) => origin.copy(host = address)
        case _                                                          => origin
      }
    case _ => origin
  }

  private def isSubDomain(origin: Origin.Host, wildcard: Origin.Host): Boolean =
    (origin.host, wildcard.host) match {
      case (Uri.RegName(name), Uri.RegName(pattern)) if pattern.toString.startsWith("*.") =>
        val suffix = pattern.toString.drop(1)
        val suffixStart = name.length - suffix.length
        origin.scheme == wildcard.scheme && origin.port == wildcard.port &&
        suffixStart > 0 && name.toString.regionMatches(true, suffixStart, suffix, 0, suffix.length)
      case _ => false
    }

  /**
   * Matches any of the given origins. A host name that starts with `*.` matches every sub-domain, but not the domain
   * itself. The scheme and the port always have to be the same.
   */
  def apply(origins: Origin.Host*): HttpOriginMatcher = new OneOf(origins.toList.map(readAddress), wildcards = true)

  /** Matches any of the given origins. A wildcard in a host name has no special meaning. */
  def strict(origins: Origin.Host*): HttpOriginMatcher = new OneOf(origins.toList.map(readAddress), wildcards = false)
}
