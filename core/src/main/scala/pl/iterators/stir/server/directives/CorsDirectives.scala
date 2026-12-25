package pl.iterators.stir.server.directives

import cats.data.NonEmptyList
import org.http4s.{ Header, Headers, Method, Status, Uri }
import org.http4s.headers.{ `Access-Control-Request-Method`, `Content-Length`, Origin }
import org.typelevel.ci._
import pl.iterators.stir.server._

import scala.util.Try

/**
 * @groupname cors CORS directives
 * @groupprio cors 45
 */
trait CorsDirectives {
  import BasicDirectives._
  import CorsDirectives._
  import RouteDirectives._

  /**
   * Answers cross-origin requests as [[cors(settings:pl\.iterators\.stir\.server\.CorsSettings)*]] does, with
   * [[CorsSettings.default]]: from any origin, without credentials.
   *
   * @group cors
   */
  def cors(): Directive0 = cors(CorsSettings.default)

  /**
   * Lets the pages of other origins use the inner route, following the
   * [[https://fetch.spec.whatwg.org/#http-cors-protocol CORS protocol]].
   *
   * A pre-flight request is answered here, so put this directive outside the ones that reject an `OPTIONS` request,
   * such as `get`. Other requests with an `Origin` header run the inner route and get the CORS headers added to the
   * response. A request the settings don't allow is rejected with a [[CorsRejection]] for each cause
   * (`400 Bad Request` when sealed) and doesn't run the inner route. The responses to pre-flight requests and those of
   * the inner route get a `Vary: Origin`.
   *
   * Only the responses of the inner route get the headers. For browsers to read error responses too, handle rejections
   * and exceptions inside, for example with `Route.seal`.
   *
   * @group cors
   */
  def cors(settings: CorsSettings): Directive0 =
    mapResponseHeaders(varyByOrigin) & extractRequest.flatMap[Unit] { request =>
      import settings._

      def isAllowed(origin: Origin): Boolean = origin match {
        case _ if allowedOrigins == HttpOriginMatcher.* => true
        // the response repeats the whole header, so all its origins have to be allowed
        case Origin.HostList(hosts) => hosts.forall(allowedOrigins.matches)
        case Origin.Null            => false
      }

      def invalidOrigin(origin: Origin): List[CorsRejection.Cause] =
        if (isAllowed(origin)) Nil else List(CorsRejection.InvalidOrigin(origin))

      def invalidMethod(method: Method): List[CorsRejection.Cause] =
        if (allowedMethods.contains(method)) Nil else List(CorsRejection.InvalidMethod(method))

      def invalidHeaders(headers: List[CIString]): List[CorsRejection.Cause] =
        headers.filterNot(allowedHeaders.matches) match {
          case Nil     => Nil
          case invalid => List(CorsRejection.InvalidHeaders(invalid))
        }

      def rejectAll(causes: List[CorsRejection.Cause]): Directive0 = reject(causes.map(CorsRejection(_)): _*)

      val requestMethod = request.headers.get[`Access-Control-Request-Method`].map(_.method)

      (originOf(request.headers), requestMethod) match {
        case (Some(origin), Some(method)) if request.method == Method.OPTIONS && !isList(origin) =>
          val headers = requestedHeaders(request.headers)
          invalidOrigin(origin) ::: invalidMethod(method) ::: invalidHeaders(headers) match {
            case Nil =>
              complete((Status.Ok, preflightHeaders(settings, origin, headers)))
            case causes => rejectAll(causes)
          }

        case (Some(origin), None) =>
          invalidOrigin(origin) match {
            case Nil =>
              mapResponseHeaders { headers =>
                Headers(actualHeaders(settings, origin) ++ headers.headers.filterNot(h => corsHeaderNames(h.name)))
              }
            case causes => rejectAll(causes)
          }

        case _ if allowGenericHttpRequests => pass
        case _                             => reject(CorsRejection(CorsRejection.Malformed))
      }
    }
}

object CorsDirectives extends CorsDirectives {
  private val AllowOrigin = ci"Access-Control-Allow-Origin"
  private val AllowCredentials = ci"Access-Control-Allow-Credentials"
  private val AllowMethods = ci"Access-Control-Allow-Methods"
  private val AllowHeaders = ci"Access-Control-Allow-Headers"
  private val ExposeHeaders = ci"Access-Control-Expose-Headers"
  private val MaxAge = ci"Access-Control-Max-Age"
  private val RequestHeaders = ci"Access-Control-Request-Headers"
  private val Vary = ci"Vary"

  private val corsHeaderNames: Set[CIString] =
    Set(AllowOrigin, AllowCredentials, AllowMethods, AllowHeaders, ExposeHeaders, MaxAge)

  /**
   * http4s' parser throws a `NumberFormatException` for a port that is no `Int`. It also fails for a host name that
   * starts with an IP address, such as `10.0.0.1.example.com`. Anyone can have a page there, so it must not count as a
   * request without an origin.
   */
  private def originOf(headers: Headers): Option[Origin] =
    headers.headers.find(_.name == ci"Origin").flatMap { header =>
      Try(Origin.parse(header.value).toOption).toOption.flatten.orElse(namedOrigin(header.value))
    }

  private def namedOrigin(value: String): Option[Origin] = {
    val (scheme, afterScheme) = value.span(_ != ':')
    val (name, afterName) = afterScheme.stripPrefix("://").span(_ != ':')
    val port = afterName.drop(1)
    for {
      validScheme <- Uri.Scheme.fromString(scheme).toOption
      if afterScheme.startsWith("://") && name.nonEmpty && !name.contains(' ')
      validPort <- if (afterName.isEmpty) Some(None) else port.toIntOption.filter(_ >= 0).map(Some(_))
    } yield Origin.HostList(NonEmptyList.one(Origin.Host(validScheme, Uri.RegName(name), validPort)))
  }

  private def isList(origin: Origin): Boolean = origin match {
    case Origin.HostList(hosts) => hosts.tail.nonEmpty
    case Origin.Null            => false
  }

  private def listItems(headers: Headers, name: CIString): List[String] =
    headers.headers.filter(_.name == name).flatMap(_.value.split(',')).map(_.trim).filter(_.nonEmpty)

  private def requestedHeaders(headers: Headers): List[CIString] = listItems(headers, RequestHeaders).map(CIString(_))

  /** A request without an `Origin` gets no CORS headers, so even a response for any origin depends on it. */
  private def varyByOrigin(headers: Headers): Headers =
    if (listItems(headers, Vary).exists(field => field == "*" || field.equalsIgnoreCase("Origin"))) headers
    else Headers(Header.Raw(Vary, "Origin") :: headers.headers)

  private def allowOrigin(settings: CorsSettings, origin: Origin): Header.Raw = {
    val any = settings.allowedOrigins == HttpOriginMatcher.* && !settings.allowCredentials
    Header.Raw(AllowOrigin, if (any) "*" else Header[Origin].value(origin))
  }

  private def allowCredentials(settings: CorsSettings): List[Header.Raw] =
    if (settings.allowCredentials) List(Header.Raw(AllowCredentials, "true")) else Nil

  private def headerNames(name: CIString, values: Seq[CIString]): List[Header.Raw] =
    if (values.isEmpty) Nil else List(Header.Raw(name, values.mkString(", ")))

  private def actualHeaders(settings: CorsSettings, origin: Origin): List[Header.Raw] =
    allowOrigin(settings, origin) :: headerNames(ExposeHeaders, settings.exposedHeaders) :::
    allowCredentials(settings)

  private def preflightHeaders(settings: CorsSettings, origin: Origin, requested: List[CIString]): Headers = {
    val allowedHeaders = settings.allowedHeaders match {
      case HttpHeaderRange.*                => requested
      case HttpHeaderRange.Default(headers) => headers
    }
    val allowedMethods = settings.allowedMethods.map(_.name).mkString(", ")
    val maxAge = settings.maxAge.map(age => Header.Raw(MaxAge, age.toSeconds.toString)).toList
    val corsHeaders = allowOrigin(settings, origin) :: Header.Raw(AllowMethods, allowedMethods) ::
      headerNames(AllowHeaders, allowedHeaders) ::: maxAge ::: allowCredentials(settings)
    Headers(`Content-Length`.zero) ++ Headers(corsHeaders)
  }
}
