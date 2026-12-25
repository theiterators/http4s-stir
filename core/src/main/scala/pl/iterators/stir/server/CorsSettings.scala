package pl.iterators.stir.server

import org.http4s.Method
import org.typelevel.ci.CIString

import scala.concurrent.duration._

/**
 * Settings of the `cors` directive. Start from [[CorsSettings.default]] and change them with the `with...` methods.
 *
 * @param allowGenericHttpRequests whether a request that is not a CORS request (it has no `Origin` header, or one that
 *                                 is not valid) reaches the inner route. Otherwise it is rejected. Default: `true`
 * @param allowCredentials         whether a page may read the response to a request with credentials (cookies, HTTP
 *                                 authentication, client certificates), and send such a request if it needs a
 *                                 pre-flight. Only allow them together with a list of trusted origins: with
 *                                 `HttpOriginMatcher.*` every website a user visits could read what the user can.
 *                                 Default: `false` (Pekko: `true`)
 * @param allowedOrigins           the origins a request may come from. A request from any other one is rejected.
 *                                 Default: `HttpOriginMatcher.*`
 * @param allowedHeaders           the headers a pre-flight request may ask for. With `HttpHeaderRange.*` the response
 *                                 repeats them. Default: `HttpHeaderRange.*`
 * @param allowedMethods           the methods a pre-flight request may ask for. Default: `GET`, `POST`, `HEAD` and
 *                                 `OPTIONS`
 * @param exposedHeaders           the response headers the page may read besides the ones it always can. Default: none
 * @param maxAge                   how long browsers may cache a pre-flight response, `None` for their own default.
 *                                 Default: 30 minutes
 */
final class CorsSettings private (
    val allowGenericHttpRequests: Boolean,
    val allowCredentials: Boolean,
    val allowedOrigins: HttpOriginMatcher,
    val allowedHeaders: HttpHeaderRange,
    val allowedMethods: Seq[Method],
    val exposedHeaders: Seq[CIString],
    val maxAge: Option[FiniteDuration]) {

  def withAllowGenericHttpRequests(newValue: Boolean): CorsSettings = copy(allowGenericHttpRequests = newValue)
  def withAllowCredentials(newValue: Boolean): CorsSettings = copy(allowCredentials = newValue)
  def withAllowedOrigins(newValue: HttpOriginMatcher): CorsSettings = copy(allowedOrigins = newValue)
  def withAllowedHeaders(newValue: HttpHeaderRange): CorsSettings = copy(allowedHeaders = newValue)
  def withAllowedMethods(newValue: Seq[Method]): CorsSettings = copy(allowedMethods = newValue)
  def withExposedHeaders(newValue: Seq[CIString]): CorsSettings = copy(exposedHeaders = newValue)
  def withMaxAge(newValue: Option[FiniteDuration]): CorsSettings = copy(maxAge = newValue)

  override def toString: String = {
    val headers = allowedHeaders match {
      case HttpHeaderRange.*              => "*"
      case HttpHeaderRange.Default(names) => names.mkString(", ")
    }
    s"CorsSettings(allowGenericHttpRequests=$allowGenericHttpRequests, allowCredentials=$allowCredentials, " +
    s"allowedOrigins=$allowedOrigins, allowedHeaders=$headers, " +
    s"allowedMethods=${allowedMethods.map(_.name).mkString(", ")}, exposedHeaders=${exposedHeaders.mkString(", ")}, " +
    s"maxAge=$maxAge)"
  }

  private def copy(
      allowGenericHttpRequests: Boolean = allowGenericHttpRequests,
      allowCredentials: Boolean = allowCredentials,
      allowedOrigins: HttpOriginMatcher = allowedOrigins,
      allowedHeaders: HttpHeaderRange = allowedHeaders,
      allowedMethods: Seq[Method] = allowedMethods,
      exposedHeaders: Seq[CIString] = exposedHeaders,
      maxAge: Option[FiniteDuration] = maxAge): CorsSettings =
    new CorsSettings(allowGenericHttpRequests, allowCredentials, allowedOrigins, allowedHeaders, allowedMethods,
      exposedHeaders, maxAge)
}

object CorsSettings {

  /** The settings of `cors()`: any origin, without credentials. */
  val default: CorsSettings = new CorsSettings(
    allowGenericHttpRequests = true,
    allowCredentials = false,
    allowedOrigins = HttpOriginMatcher.*,
    allowedHeaders = HttpHeaderRange.*,
    allowedMethods = Seq(Method.GET, Method.POST, Method.HEAD, Method.OPTIONS),
    exposedHeaders = Nil,
    maxAge = Some(30.minutes))
}
