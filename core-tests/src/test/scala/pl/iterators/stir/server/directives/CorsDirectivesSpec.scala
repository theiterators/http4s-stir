package pl.iterators.stir.server.directives

import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.unsafe.IORuntime
import org.http4s.{ Header, Headers, Method, Request, Status, Uri }
import org.http4s.headers.{ `Access-Control-Request-Method`, Origin }
import org.typelevel.ci._
import pl.iterators.stir.server._
import pl.iterators.stir.server.CorsRejection._

import scala.concurrent.duration._

/** Pekko's `CorsDirectivesSpec`, on http4s' headers. */
class CorsDirectivesSpec extends RoutingSpec {
  override implicit def runtime: IORuntime = IORuntime.global

  val actual = "actual"
  val exampleStatus = Status.Created

  def httpHost(name: String, scheme: Uri.Scheme = Uri.Scheme.http): Origin.Host = Origin.Host(scheme, Uri.RegName(name))
  def originOf(host: Origin.Host, more: Origin.Host*): Origin = Origin.HostList(NonEmptyList.of(host, more: _*))
  def ip(address: String): Origin.Host = Origin.Host(Uri.Scheme.http, Uri.Ipv4Address.unsafeFromString(address))

  val exampleHost = httpHost("example.com")
  val exampleOrigin = originOf(exampleHost)
  val invalidOrigin = originOf(httpHost("invalid.com"))
  val nullOrigin: Origin = Origin.Null

  val vary = Header.Raw(ci"Vary", "Origin")
  def allowOrigin(value: String) = Header.Raw(ci"Access-Control-Allow-Origin", value)
  val allowCredentials = Header.Raw(ci"Access-Control-Allow-Credentials", "true")
  val allowMethods = Header.Raw(ci"Access-Control-Allow-Methods", "GET, POST, HEAD, OPTIONS")
  def allowHeaders(value: String) = Header.Raw(ci"Access-Control-Allow-Headers", value)
  def exposeHeaders(value: String) = Header.Raw(ci"Access-Control-Expose-Headers", value)
  def maxAge(value: String) = Header.Raw(ci"Access-Control-Max-Age", value)

  val settings = CorsSettings.default
  val withCredentials = settings.withAllowCredentials(true)
  val onlyExample = settings.withAllowedOrigins(HttpOriginMatcher(exampleHost))

  def route(settings: CorsSettings, responseHeaders: Header.Raw*): Route =
    cors(settings) {
      complete(exampleStatus, Headers(responseHeaders.toList), actual)
    }

  def get(origin: Origin): Request[IO] = Get() ~> addHeader(origin)

  def preflight(origin: Origin, method: Method = Method.GET): Request[IO] =
    Options() ~> addHeader(origin) ~> addHeader(`Access-Control-Request-Method`(method))

  def preflightFor(origin: Origin, method: Method, requestHeaders: String*): Request[IO] =
    // `addHeader` prepends
    requestHeaders.foldRight(preflight(origin, method))((value, request) =>
      request ~> addHeader(Header.Raw(ci"Access-Control-Request-Headers", value)))

  /** The response headers other than the ones that describe the entity. */
  def corsHeaders: List[Header.Raw] =
    headers.headers.filterNot(h => h.name == ci"Content-Type" || h.name == ci"Content-Length")

  def varyFields: List[String] =
    headers.headers.filter(_.name == ci"Vary").flatMap(_.value.split(',').map(_.trim.toLowerCase))

  "The cors() directive" should {
    "use the default settings" in {
      get(exampleOrigin) ~> cors() { complete(exampleStatus, actual) } ~> check {
        responseAs[String] shouldBe actual
        status shouldBe exampleStatus
        corsHeaders shouldBe List(vary, allowOrigin("*"))
      }
    }

    "not allow credentials by default" in {
      CorsSettings.default.allowCredentials shouldBe false
      preflight(exampleOrigin) ~> cors() { complete(actual) } ~> check {
        header("Access-Control-Allow-Origin").map(_.value) shouldBe Some("*")
        header("Access-Control-Allow-Credentials") shouldBe None
      }
    }
  }

  "CorsSettings" should {
    "be printed with their values" in {
      onlyExample.withAllowedHeaders(HttpHeaderRange(ci"X-Token")).withMaxAge(None).toString shouldBe
      "CorsSettings(allowGenericHttpRequests=true, allowCredentials=false, allowedOrigins=http://example.com, " +
      "allowedHeaders=X-Token, allowedMethods=GET, POST, HEAD, OPTIONS, exposedHeaders=, maxAge=None)"
    }
  }

  "The cors(settings) directive" should {
    for {
      credentials <- Seq(true, false)
      (name, origin) <- Seq(
        "no origin" -> None,
        "an origin" -> Some(exampleOrigin),
        "another origin" -> Some(originOf(httpHost("other.example", Uri.Scheme.https))),
        "a null origin" -> Some(nullOrigin))
    } {
      s"vary responses by Origin with credentials=$credentials and $name" in {
        origin.fold(Get())(get) ~> route(settings.withAllowCredentials(credentials)) ~> check {
          status shouldBe exampleStatus
          varyFields shouldBe List("origin")
        }
      }
    }

    for {
      (varyValues, expectOriginAdded) <- Seq(
        Seq("Accept-Encoding") -> true,
        Seq("X-Origin") -> true,
        Seq("origin") -> false,
        Seq("*") -> false,
        Seq("Accept-Encoding, oRiGiN") -> false,
        Seq("Accept-Encoding", "Origin") -> false,
        Seq("Accept-Encoding", "*") -> false)
    } {
      s"preserve existing Vary fields $varyValues without duplicating Origin or wildcard" in {
        val existing = varyValues.toList.map(Header.Raw(ci"Vary", _))
        get(exampleOrigin) ~> route(settings, existing: _*) ~> check {
          headers.headers.filter(_.name == ci"Vary") shouldBe (if (expectOriginAdded) vary :: existing else existing)
        }
      }
    }

    "vary a completed alternative inside cors" in {
      Get() ~> cors(settings) { reject ~ complete(actual) } ~> check {
        responseAs[String] shouldBe actual
        varyFields shouldBe List("origin")
      }
    }

    "leave a completed alternative outside cors unchanged" in {
      Get() ~> (cors(settings) { reject } ~ complete(actual)) ~> check {
        responseAs[String] shouldBe actual
        varyFields shouldBe empty
      }
    }

    "preserve generic response headers apart from Vary when not strict" in {
      val responseHeaders = List(Header.Raw(ci"X-Custom", "custom"), maxAge("60"))
      Get() ~> route(settings, responseHeaders: _*) ~> check {
        responseAs[String] shouldBe actual
        status shouldBe exampleStatus
        // existing response headers are untouched, including the CORS-related ones
        corsHeaders shouldBe vary :: responseHeaders
      }
    }

    "reject requests without an Origin header when strict" in {
      Get() ~> route(settings.withAllowGenericHttpRequests(false)) ~> check {
        rejection shouldBe CorsRejection(Malformed)
      }
    }

    "treat a request whose Origin header can't be parsed as one without the header" in {
      for (value <- Seq("", "example.com", "http://example.com:99999999999")) {
        def request = Get() ~> addHeader(Header.Raw(ci"Origin", value))

        request ~> route(onlyExample) ~> check {
          responseAs[String] shouldBe actual
          corsHeaders shouldBe List(vary)
        }
        request ~> route(onlyExample.withAllowGenericHttpRequests(false)) ~> check {
          rejection shouldBe CorsRejection(Malformed)
        }
      }
    }

    // http4s' parser fails for these, and any page can have such an origin
    "check an origin whose host name starts with an IP address" in {
      for {
        (value, host) <- Seq(
          "https://1.2.3.4.evil.com" -> httpHost("1.2.3.4.evil.com", Uri.Scheme.https),
          "http://10.0.0.1.nip.io:3000" -> httpHost("10.0.0.1.nip.io").copy(port = Some(3000)))
      } withClue(value) {
        val request = Get() ~> addHeader(Header.Raw(ci"Origin", value))
        request             ~> cors(onlyExample) { fail("the inner route runs") } ~> check {
          rejection shouldBe CorsRejection(InvalidOrigin(originOf(host)))
        }
        request ~!> Route.seal(route(onlyExample)) ~> check { status shouldBe Status.BadRequest }

        val allowed = withCredentials.withAllowedOrigins(HttpOriginMatcher(host))
        request ~> route(allowed) ~> check {
          status shouldBe exampleStatus
          header("Access-Control-Allow-Origin").map(_.value) shouldBe Some(value)
        }
        request.withMethod(Method.OPTIONS) ~> addHeader(`Access-Control-Request-Method`(Method.GET)) ~> cors(allowed) {
          fail("the inner route runs")
        } ~> check {
          status shouldBe Status.Ok
          header("Access-Control-Allow-Origin").map(_.value) shouldBe Some(value)
        }
      }
    }

    "answer only an OPTIONS request as a pre-flight request" in {
      get(exampleOrigin) ~> addHeader(`Access-Control-Request-Method`(Method.GET)) ~> route(settings) ~> check {
        responseAs[String] shouldBe actual
        corsHeaders shouldBe List(vary)
      }
    }

    "accept actual requests with a single Origin" in {
      get(exampleOrigin) ~> route(withCredentials) ~> check {
        responseAs[String] shouldBe actual
        status shouldBe exampleStatus
        corsHeaders shouldBe List(vary, allowOrigin("http://example.com"), allowCredentials)
      }
    }

    "echo the only origin allowed when credentials are not allowed" in {
      get(exampleOrigin) ~> route(onlyExample) ~> check {
        corsHeaders shouldBe List(vary, allowOrigin("http://example.com"))
      }
    }

    "accept actual requests with an origin a custom matcher allows" in {
      val matcher: HttpOriginMatcher = origin => origin.port.contains(8080)
      get(originOf(exampleHost.copy(port = Some(8080)))) ~> route(settings.withAllowedOrigins(matcher)) ~> check {
        corsHeaders shouldBe List(vary, allowOrigin("http://example.com:8080"))
      }
      get(exampleOrigin) ~> route(settings.withAllowedOrigins(matcher)) ~> check {
        rejection shouldBe CorsRejection(InvalidOrigin(exampleOrigin))
      }
    }

    "reject an actual request listing a disallowed origin next to an allowed one" in {
      // http4s parses a list of origins only for IP addresses
      val origin = originOf(ip("10.0.0.1"), ip("10.0.0.2"))
      get(origin) ~> route(settings.withAllowedOrigins(HttpOriginMatcher(ip("10.0.0.1")))) ~> check {
        rejection shouldBe CorsRejection(InvalidOrigin(origin))
      }
    }

    "accept pre-flight requests with a null origin when the allowed origins are `*`" in {
      preflight(nullOrigin) ~> route(withCredentials) ~> check {
        status shouldBe Status.Ok
        corsHeaders should contain theSameElementsAs List(vary, allowOrigin("null"), allowMethods, maxAge("1800"),
          allowCredentials)
      }
    }

    "reject pre-flight requests with a null origin when the allowed origins are not `*`" in {
      preflight(nullOrigin) ~> route(onlyExample) ~> check {
        rejection shouldBe CorsRejection(InvalidOrigin(nullOrigin))
      }
    }

    "accept actual requests with a null origin" in {
      get(nullOrigin) ~> route(withCredentials) ~> check {
        responseAs[String] shouldBe actual
        status shouldBe exampleStatus
        corsHeaders shouldBe List(vary, allowOrigin("null"), allowCredentials)
      }
    }

    "accept actual requests with an Origin matching an allowed subdomain" in {
      val subdomains = settings.withAllowedOrigins(HttpOriginMatcher(httpHost("*.example.com")))
      get(originOf(httpHost("sub.example.com"))) ~> route(subdomains) ~> check {
        responseAs[String] shouldBe actual
        corsHeaders shouldBe List(vary, allowOrigin("http://sub.example.com"))
      }
    }

    "return the exposed headers of the settings to an actual request" in {
      val exposing = withCredentials.withExposedHeaders(Seq(ci"X-a", ci"X-b", ci"X-c"))
      get(exampleOrigin) ~> route(exposing) ~> check {
        corsHeaders shouldBe List(vary, allowOrigin("http://example.com"), exposeHeaders("X-a, X-b, X-c"),
          allowCredentials)
      }
    }

    "remove CORS-related headers from the original response before adding the new ones" in {
      val custom = Header.Raw(ci"X-Custom", "custom")
      get(exampleOrigin) ~> route(
        withCredentials.withExposedHeaders(Seq(ci"X-good")),
        custom, // untouched
        allowOrigin("http://bad.com"), // replaced
        exposeHeaders("X-bad"), // replaced
        Header.Raw(ci"access-control-allow-credentials", "false"), // replaced
        allowMethods, // removed
        allowHeaders("X-bad"), // removed
        maxAge("60") // removed
      ) ~> check {
        responseAs[String] shouldBe actual
        corsHeaders shouldBe List(vary, allowOrigin("http://example.com"), exposeHeaders("X-good"), allowCredentials,
          custom)
      }
    }

    "accept valid pre-flight requests without running the inner route" in {
      preflight(exampleOrigin) ~> cors(withCredentials) { _ => fail("the inner route ran") } ~> check {
        status shouldBe Status.Ok
        responseAs[String] shouldBe ""
        header("Content-Length").map(_.value) shouldBe Some("0")
        corsHeaders should contain theSameElementsAs List(vary, allowOrigin("http://example.com"), allowMethods,
          maxAge("1800"), allowCredentials)
      }
    }

    "return the requested headers to a pre-flight request when all headers are allowed" in {
      preflightFor(exampleOrigin, Method.GET, "X-a,X-b", " X-c ") ~> route(settings) ~> check {
        header("Access-Control-Allow-Headers") shouldBe Some(allowHeaders("X-a, X-b, X-c"))
      }
    }

    "return the allowed headers of the settings to a pre-flight request" in {
      val headers = settings.withAllowedHeaders(HttpHeaderRange(ci"X-a", ci"X-b"))
      preflightFor(exampleOrigin, Method.GET, "x-A") ~> route(headers) ~> check {
        header("Access-Control-Allow-Headers") shouldBe Some(allowHeaders("X-a, X-b"))
      }
      preflight(exampleOrigin) ~> route(settings.withAllowedHeaders(HttpHeaderRange())) ~> check {
        header("Access-Control-Allow-Headers") shouldBe None
      }
    }

    "return the allowed methods and the max age of the settings to a pre-flight request" in {
      val custom = settings.withAllowedMethods(Seq(Method.PUT, Method.DELETE))
      preflight(exampleOrigin, Method.PUT) ~> route(custom.withMaxAge(Some(1.day))) ~> check {
        header("Access-Control-Allow-Methods").map(_.value) shouldBe Some("PUT, DELETE")
        header("Access-Control-Max-Age").map(_.value) shouldBe Some("86400")
      }
      preflight(exampleOrigin, Method.PUT) ~> route(custom.withMaxAge(None)) ~> check {
        header("Access-Control-Max-Age") shouldBe None
      }
    }

    "accept actual requests with the OPTIONS method" in {
      Options() ~> addHeader(exampleOrigin) ~> route(withCredentials) ~> check {
        responseAs[String] shouldBe actual
        status shouldBe exampleStatus
        corsHeaders shouldBe List(vary, allowOrigin("http://example.com"), allowCredentials)
      }
    }

    "reject actual requests with an invalid origin without running the inner route" in {
      for (origin <- Seq(nullOrigin, invalidOrigin))
        get(origin) ~> cors(onlyExample) { _ => fail("the inner route ran") } ~> check {
          rejection shouldBe CorsRejection(InvalidOrigin(origin))
        }
    }

    "reject pre-flight requests with an invalid origin" in {
      preflight(invalidOrigin) ~> route(onlyExample) ~> check {
        rejection shouldBe CorsRejection(InvalidOrigin(invalidOrigin))
      }
    }

    "reject pre-flight requests with an invalid method" in {
      preflight(exampleOrigin, Method.PATCH) ~> route(settings) ~> check {
        rejection shouldBe CorsRejection(InvalidMethod(Method.PATCH))
      }
    }

    "reject pre-flight requests with invalid headers" in {
      preflightFor(exampleOrigin, Method.GET, "X-ok, X-header") ~> {
        route(settings.withAllowedHeaders(HttpHeaderRange(ci"X-ok")))
      } ~> check {
        rejection shouldBe CorsRejection(InvalidHeaders(Seq(ci"X-header")))
      }
    }

    "reject pre-flight requests with multiple origins" in {
      preflight(originOf(ip("10.0.0.1"), ip("10.0.0.1"))) ~> {
        route(settings.withAllowGenericHttpRequests(false))
      } ~> check {
        rejection shouldBe CorsRejection(Malformed)
      }
    }

    "reject once for each cause" in {
      preflightFor(invalidOrigin, Method.PATCH, "X-a") ~> {
        route(onlyExample.withAllowedHeaders(HttpHeaderRange()))
      } ~> check {
        rejections shouldBe Seq(CorsRejection(InvalidOrigin(invalidOrigin)), CorsRejection(InvalidMethod(Method.PATCH)),
          CorsRejection(InvalidHeaders(Seq(ci"X-a"))))
      }
    }
  }

  "The default rejection handler" should {
    val sealedRoute = Route.seal(route(onlyExample.withAllowGenericHttpRequests(false).withAllowedHeaders(
      HttpHeaderRange())))

    def answer(request: Request[IO], message: String) =
      request ~> sealedRoute ~> check {
        status shouldBe Status.BadRequest
        responseAs[String] shouldBe message
      }

    "handle the malformed request cause" in {
      answer(Get(), "CORS: malformed request")
    }

    "handle a request with an invalid origin" in {
      answer(get(nullOrigin), "CORS: invalid origin 'null'")
      answer(get(invalidOrigin), "CORS: invalid origin 'http://invalid.com'")
      answer(get(originOf(ip("10.0.0.1"), ip("10.0.0.2"))), "CORS: invalid origin 'http://10.0.0.1 http://10.0.0.2'")
    }

    "handle a pre-flight request with an invalid method" in {
      answer(preflight(exampleOrigin, Method.PATCH), "CORS: invalid method 'PATCH'")
    }

    "handle a pre-flight request with invalid headers" in {
      answer(preflightFor(exampleOrigin, Method.GET, "X-a, X-b"), "CORS: invalid headers 'X-a X-b'")
    }

    "handle multiple CORS rejections" in {
      answer(preflightFor(invalidOrigin, Method.PATCH, "X-a, X-b"),
        "CORS: invalid origin 'http://invalid.com', invalid method 'PATCH', invalid headers 'X-a X-b'")
    }

    "name the CORS rejection when an alternative rejects the request too" in {
      get(invalidOrigin) ~> Route.seal(route(onlyExample) ~ post(complete("post"))) ~> check {
        status shouldBe Status.BadRequest
        responseAs[String] shouldBe "CORS: invalid origin 'http://invalid.com'"
      }
    }
  }
}
