package pl.iterators.stir.server.directives

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import fs2.{ Pipe, Stream }
import fs2.text.utf8
import fs2.compression.{ Compression, DeflateParams, InflateParams, ZLibParams }
import org.http4s.{
  Charset,
  ContentCoding,
  Header,
  Headers,
  HttpVersion,
  MediaType,
  Method,
  QValue,
  Request,
  Response,
  Status,
  TransferCoding
}
import org.scalatest.Inside
import org.http4s.headers.{ `Accept-Encoding`, `Content-Encoding`, `Content-Type`, `Transfer-Encoding` }
import org.typelevel.ci.CIString
import pl.iterators.stir.server._

import java.io.File
import java.nio.file.{ Files => NioFiles }
import scala.concurrent.duration._

class CodingDirectivesSpec extends RoutingSpec with Inside {
  override implicit def runtime: IORuntime = IORuntime.global

  val text = "Hello, compression! " * 50
  val textRoute: Route = complete(text)
  val echo: Route = entity(as[String]) { s => complete(s) }

  def gzipped(s: String): Array[Byte] =
    Stream.emits(s.getBytes("UTF-8")).covary[IO]
      .through(Compression[IO].gzip(fileName = None, modificationTime = None, comment = None,
        deflateParams = DeflateParams(header = ZLibParams.Header.GZIP)))
      .compile.to(Array).unsafeRunSync()

  def deflated(s: String): Array[Byte] =
    Stream.emits(s.getBytes("UTF-8")).covary[IO]
      .through(Compression[IO].deflate(DeflateParams(header = ZLibParams.Header.ZLIB)))
      .compile.to(Array).unsafeRunSync()

  def gunzipped: String =
    responseEntity.through(Compression[IO].gunzip()).flatMap(_.content)
      .through(utf8.decode).compile.string.unsafeRunSync()

  def inflated: String =
    responseEntity.through(Compression[IO].inflate(InflateParams(header = ZLibParams.Header.ZLIB)))
      .through(utf8.decode).compile.string.unsafeRunSync()

  def contentEncodings(lines: String*): Headers =
    Headers(lines.map(Header.Raw(CIString("Content-Encoding"), _)).toList)

  val refuseIdentity = `Accept-Encoding`(ContentCoding.identity.withQValue(QValue.Zero))

  "a (decodeRequestWith(gzip) | decodeRequestWith(identity)) compound directive" should {
    val decodeWithGzipOrIdentity = decodeRequestWith(ContentCoding.gzip) | decodeRequestWith(ContentCoding.identity)
    "decode the request content if it has encoding 'gzip'" in {
      Post("/", gzipped("Hello"))       ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~>
      decodeWithGzipOrIdentity { echo } ~> check { responseAs[String] shouldEqual "Hello" }
    }
    "decode the request content if it has encoding 'identity'" in {
      Post("/", "yes") ~> addHeader(`Content-Encoding`(ContentCoding.identity)) ~> decodeWithGzipOrIdentity { echo } ~>
      check { responseAs[String] shouldEqual "yes" }
    }
    "decode the request content if no Content-Encoding header is present" in {
      Post("/", "yes") ~> decodeWithGzipOrIdentity { echo } ~> check { responseAs[String] shouldEqual "yes" }
    }
    "reject the request content if it has encoding 'deflate'" in {
      Post("/", "yes") ~> addHeader(`Content-Encoding`(ContentCoding.deflate)) ~> decodeWithGzipOrIdentity { echo } ~>
      check {
        rejections shouldEqual Seq(UnsupportedRequestEncodingRejection(ContentCoding.gzip),
          UnsupportedRequestEncodingRejection(ContentCoding.identity))
      }
    }
  }

  "the encodeResponseWith(identity) directive" should {
    "produce a response if no Accept-Encoding is present in the request" in {
      Get() ~> encodeResponseWith(ContentCoding.identity) { textRoute } ~> check {
        header[`Content-Encoding`] shouldEqual None
        responseAs[String] shouldEqual text
      }
    }
    "produce a not encoded response if the client only accepts non matching encodings" in {
      Get() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponseWith(ContentCoding.identity) {
        textRoute
      } ~> check {
        header[`Content-Encoding`] shouldEqual None
        responseAs[String] shouldEqual text
      }
    }
    "reject the request if the request has an 'Accept-Encoding: identity; q=0' header" in {
      Get() ~> addHeader(refuseIdentity) ~> encodeResponseWith(ContentCoding.identity) { textRoute } ~> check {
        rejection shouldEqual UnacceptedResponseEncodingRejection(Set(ContentCoding.identity))
      }
    }
  }

  "a (encodeResponseWith(gzip) | encodeResponseWith(identity)) compound directive" should {
    val encodeGzipOrIdentity = encodeResponseWith(ContentCoding.gzip) | encodeResponseWith(ContentCoding.identity)
    "produce a GZIP encoded response if the request has no Accept-Encoding header" in {
      Get() ~> encodeGzipOrIdentity { textRoute } ~> check {
        header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(ContentCoding.gzip))
        gunzipped shouldEqual text
      }
    }
    "produce a GZIP encoded response if the request has an `Accept-Encoding: deflate;q=0.5, gzip` header" in {
      Get()                  ~> addHeader(`Accept-Encoding`(ContentCoding.deflate.withQValue(QValue.unsafeFromString("0.5")),
        ContentCoding.gzip)) ~> encodeGzipOrIdentity { textRoute } ~> check {
        header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(ContentCoding.gzip))
        gunzipped shouldEqual text
      }
    }
    "produce a non-encoded response if the request has an `Accept-Encoding: identity` header" in {
      Get() ~> addHeader(`Accept-Encoding`(ContentCoding.identity)) ~> encodeGzipOrIdentity { textRoute } ~> check {
        header[`Content-Encoding`] shouldEqual None
        responseAs[String] shouldEqual text
      }
    }
    "produce a non-encoded response if the request has an `Accept-Encoding: deflate` header" in {
      Get() ~> addHeader(`Accept-Encoding`(ContentCoding.deflate)) ~> encodeGzipOrIdentity { textRoute } ~> check {
        header[`Content-Encoding`] shouldEqual None
        responseAs[String] shouldEqual text
      }
    }
    "reject the request if it refuses identity and does not accept gzip" in {
      Get()                              ~> addHeader(`Accept-Encoding`(ContentCoding.deflate, ContentCoding.identity.withQValue(QValue.Zero))) ~>
      encodeGzipOrIdentity { textRoute } ~> check {
        rejections shouldEqual Seq(UnacceptedResponseEncodingRejection(Set(ContentCoding.gzip)),
          UnacceptedResponseEncodingRejection(Set(ContentCoding.identity)))
      }
    }
  }

  "the encodeResponse directive" should {
    "not encode when the request has no Accept-Encoding" in {
      Get() ~> encodeResponse(textRoute) ~> check {
        header[`Content-Encoding`] shouldEqual None
        responseAs[String] shouldEqual text
      }
    }
    "produce a GZIP encoded response if the request has an `Accept-Encoding: gzip, deflate` header" in {
      Get()                        ~> addHeader(`Accept-Encoding`(ContentCoding.gzip, ContentCoding.deflate)) ~>
      encodeResponse { textRoute } ~>
      check {
        header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(ContentCoding.gzip))
        gunzipped shouldEqual text
      }
    }
    "gzip the response when the client accepts gzip" in {
      Get() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponse(textRoute) ~> check {
        header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(ContentCoding.gzip))
        header("Content-Length") shouldEqual None
        gunzipped shouldEqual text
      }
    }
    "deflate the response when the client accepts only deflate" in {
      Get() ~> addHeader(`Accept-Encoding`(ContentCoding.deflate)) ~> encodeResponse(textRoute) ~> check {
        header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(ContentCoding.deflate))
        inflated shouldEqual text
      }
    }
    "prefer identity on a tie" in {
      Get() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip, ContentCoding.identity)) ~> encodeResponse(textRoute) ~>
      check { header[`Content-Encoding`] shouldEqual None }
    }
    "reject with UnacceptedResponseEncodingRejection when nothing is acceptable" in {
      Get() ~> addHeader(refuseIdentity) ~> encodeResponse(textRoute) ~> check {
        rejection shouldEqual UnacceptedResponseEncodingRejection(
          Set(ContentCoding.identity, ContentCoding.gzip, ContentCoding.deflate))
      }
    }
    "complete with 406 when sealed and nothing is acceptable" in {
      Get() ~> addHeader(refuseIdentity) ~> Route.seal(encodeResponse(textRoute)) ~> check {
        status shouldEqual Status.NotAcceptable
      }
    }
    "not encode a precompressed svgz file whatever the nesting" in {
      val file = File.createTempFile("stirHttpTest", ".svgz")
      try {
        NioFiles.write(file.toPath, "123".getBytes("UTF-8"))
        Get() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> {
          withPrecompressedMediaTypeSupport { encodeResponse { getFromFile(file) } }
        } ~> check {
          header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(ContentCoding.gzip))
          responseAs[String] shouldEqual "123"
        }
      } finally {
        file.delete
        ()
      }
    }
    "not encode a response without entity" in {
      Get() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponse(complete(Status.Ok)) ~> check {
        header[`Content-Encoding`] shouldEqual None
        responseAs[String] shouldEqual ""
      }
    }
    "not encode a response that is already encoded" in {
      val preEncoded = mapResponse(_.putHeaders(`Content-Encoding`(ContentCoding.gzip))) { complete("raw") }
      Get() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponse(preEncoded) ~> check {
        responseAs[String] shouldEqual "raw"
      }
    }
    "not encode a response that already has several codings" in {
      val preEncoded = mapResponse(_.withHeaders(contentEncodings("br, gzip"))) { complete("raw") }
      Get() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponse(preEncoded) ~> check {
        header("Content-Encoding").map(_.value) shouldEqual Some("br, gzip")
        responseAs[String] shouldEqual "raw"
      }
    }
  }

  "the encodeResponse directive on a streamed response" should {
    // Pekko's encoders flush every chunk, so a reader gets each chunk's bytes as it is produced
    def firstBytes(coding: ContentCoding, decode: Pipe[IO, Byte, Byte]): String = {
      val slow = (Stream("hello") ++ Stream.sleep_[IO](10.seconds) ++ Stream("world")).through(utf8.encode)
      Get() ~> addHeader(`Accept-Encoding`(coding)) ~> encodeResponseWith(coding) {
        complete(Response[IO]().withBodyStream(slow).withContentType(`Content-Type`(MediaType.text.plain)))
      } ~> check {
        chunksStream.flatMap(Stream.chunk).through(decode).through(utf8.decode).take(1).compile.string
          .timeout(3.seconds)
          .unsafeRunSync()
      }
    }
    "send a gzipped chunk without waiting for the rest of the stream" in {
      firstBytes(ContentCoding.gzip, Compression[IO].gunzip().andThen(_.flatMap(_.content))) shouldEqual "hello"
    }
    "send all of a large chunk without waiting for the rest of the stream" in {
      // a chunk whose compressed form exceeds the deflater's buffer is still flushed whole
      val random = new scala.util.Random(7)
      val big = Array.fill(60000)(('!' + random.nextInt(90)).toByte)
      val slow = Stream.chunk(fs2.Chunk.array(big)) ++ Stream.sleep_[IO](10.seconds) ++ Stream.emit('!'.toByte)
      Get() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponseWith(ContentCoding.gzip) {
        complete(Response[IO]().withBodyStream(slow).withContentType(`Content-Type`(MediaType.text.plain)))
      } ~> check {
        chunksStream.flatMap(Stream.chunk).through(Compression[IO].gunzip()).flatMap(_.content).take(60000L)
          .compile.count.timeout(3.seconds).unsafeRunSync() shouldEqual 60000L
      }
    }
    "send a deflated chunk without waiting for the rest of the stream" in {
      firstBytes(ContentCoding.deflate,
        Compression[IO].inflate(InflateParams(header = ZLibParams.Header.ZLIB))) shouldEqual
      "hello"
    }
  }

  "the encodeResponseWith directive" should {
    "use the first encoder when the request has no Accept-Encoding" in {
      Get() ~> encodeResponseWith(ContentCoding.gzip)(textRoute) ~> check {
        header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(ContentCoding.gzip))
        gunzipped shouldEqual text
      }
    }
    "reject when the client does not accept any of the given encoders" in {
      Get()                                             ~> addHeader(`Accept-Encoding`(ContentCoding.identity)) ~>
      encodeResponseWith(ContentCoding.gzip)(textRoute) ~>
      check { rejection shouldEqual UnacceptedResponseEncodingRejection(Set(ContentCoding.gzip)) }
    }
  }

  "the encodeResponseWith and decodeRequestWith directives" should {
    val unsupported =
      Seq(ContentCoding.br, ContentCoding.zstd, ContentCoding.compress, ContentCoding.`*`,
        ContentCoding.unsafeFromString("custom"))

    "refuse a coding stir cannot encode" in {
      unsupported.foreach { coding =>
        withClue(coding) {
          an[IllegalArgumentException] should be thrownBy encodeResponseWith(coding)
          an[IllegalArgumentException] should be thrownBy encodeResponseWith(ContentCoding.gzip, coding)
        }
      }
    }
    "refuse a coding stir cannot decode" in {
      unsupported.foreach { coding =>
        withClue(coding) {
          an[IllegalArgumentException] should be thrownBy decodeRequestWith(coding)
          an[IllegalArgumentException] should be thrownBy decodeRequestWith(ContentCoding.gzip, coding)
        }
      }
    }
    "name the refused coding and the supported ones" in {
      val error = the[IllegalArgumentException] thrownBy encodeResponseWith(ContentCoding.br)
      error.getMessage should (include("'br'") and include("gzip, deflate, identity"))
    }
    "refuse an unsupported coding in lazy arguments" in {
      an[IllegalArgumentException] should be thrownBy encodeResponseWith(ContentCoding.gzip,
        LazyList(ContentCoding.br): _*)
      an[IllegalArgumentException] should be thrownBy decodeRequestWith(LazyList(ContentCoding.br): _*)
    }
    "answer 500 for an unsupported coding in a nested directive, which is created per request" in {
      val route = Route.seal(pathPrefix("api")(encodeResponseWith(ContentCoding.br)(completeOk)) ~ completeOk)
      Get("/api")   ~> route ~> check { status shouldEqual Status.InternalServerError }
      Get("/other") ~> route ~> check { status shouldEqual Status.Ok }
    }
    "take the supported codings in any letter case and with a q-value" in {
      Seq(ContentCoding.unsafeFromString("GZIP"), ContentCoding.gzip.withQValue(QValue.unsafeFromString("0.5")),
        ContentCoding.unsafeFromString("X-GZIP")).foreach { coding =>
        withClue(coding) {
          Get()                           ~> encodeResponseWith(coding)(textRoute)             ~> check { gunzipped shouldEqual text }
          Post("/", gzipped(text))        ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~>
          decodeRequestWith(coding)(echo) ~> check { responseAs[String] shouldEqual text }
        }
      }
    }
  }

  "the coding directives" should {
    val xGzip = ContentCoding.unsafeFromString("x-gzip")
    val acceptXGzip = Header.Raw(CIString("Accept-Encoding"), "x-gzip")
    val xGzipBody = Header.Raw(CIString("Content-Encoding"), "x-gzip")

    // RFC 9110, section 8.4.1.3
    "decode a request body named x-gzip as gzip" in {
      Seq(decodeRequest, decodeRequestWith(ContentCoding.gzip), decodeRequestWith(xGzip)).foreach { decode =>
        Post("/", gzipped(text)) ~> addHeader(xGzipBody) ~> decode(echo) ~> check {
          responseAs[String] shouldEqual text
        }
      }
      Post("/", gzipped(text)) ~> addHeader(xGzipBody) ~> requestEncodedWith(ContentCoding.gzip)(completeOk) ~> check {
        status shouldEqual Status.Ok
      }
    }
    "encode a response as gzip for a client that accepts x-gzip" in {
      Seq(encodeResponse, encodeResponseWith(ContentCoding.gzip)).foreach { encode =>
        Get() ~> addHeader(acceptXGzip) ~> encode(textRoute) ~> check {
          header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(ContentCoding.gzip))
          gunzipped shouldEqual text
        }
      }
      Get() ~> addHeader(acceptXGzip) ~> responseEncodingAccepted(ContentCoding.gzip)(completeOk) ~> check {
        status shouldEqual Status.Ok
      }
    }
    "encode a response as x-gzip for a client that accepts gzip" in {
      Get() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponseWith(xGzip)(textRoute) ~> check {
        header[`Content-Encoding`] shouldEqual Some(`Content-Encoding`(xGzip))
        gunzipped shouldEqual text
      }
    }
    "not encode a response as x-gzip for a client that refuses gzip" in {
      Get()                                ~> addHeader(Header.Raw(CIString("Accept-Encoding"), "gzip;q=0, *")) ~>
      encodeResponseWith(xGzip)(textRoute) ~> check {
        rejection shouldEqual UnacceptedResponseEncodingRejection(Set(xGzip))
      }
    }
    "prefer the q-value of a coding's own name over its alias" in {
      Get()                                             ~> addHeader(Header.Raw(CIString("Accept-Encoding"), "x-gzip;q=0, gzip")) ~>
      encodeResponseWith(ContentCoding.gzip)(textRoute) ~> check { gunzipped shouldEqual text }
    }
  }

  "the responseEncodingAccepted directive" should {
    "pass when the encoding is accepted" in {
      Get()                                                    ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~>
      responseEncodingAccepted(ContentCoding.gzip)(completeOk) ~>
      check { status shouldEqual Status.Ok }
    }
    "reject when the encoding is not accepted" in {
      Get()                                                    ~> addHeader(`Accept-Encoding`(ContentCoding.identity)) ~>
      responseEncodingAccepted(ContentCoding.gzip)(completeOk) ~>
      check { rejection shouldEqual UnacceptedResponseEncodingRejection(Set(ContentCoding.gzip)) }
    }
  }

  "the decodeRequest directive" should {
    "gunzip a gzip-encoded request" in {
      Post("/", gzipped(text)) ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~> decodeRequest(echo) ~> check {
        responseAs[String] shouldEqual text
      }
    }
    "inflate a deflate-encoded request" in {
      Post("/", deflated(text)) ~> addHeader(`Content-Encoding`(ContentCoding.deflate)) ~> decodeRequest(echo) ~>
      check {
        responseAs[String] shouldEqual text
      }
    }
    "pass an unencoded request through" in {
      Post("/", "plain") ~> decodeRequest(echo) ~> check { responseAs[String] shouldEqual "plain" }
    }
    "pass an empty request through whatever its Content-Encoding" in {
      Post("/", "")             ~> addHeader(`Content-Encoding`(ContentCoding.unsafeFromString("br"))) ~>
      decodeRequest(completeOk) ~>
      check { status shouldEqual Status.Ok }
    }
    "pass a bodiless request without Content-Length through decodeRequestWith(gzip), as Pekko does" in {
      Request[IO](method = Method.POST) ~> decodeRequestWith(ContentCoding.gzip)(completeOk) ~> check {
        status shouldEqual Status.Ok
      }
    }
    "pass a bodiless request without Content-Length through whatever its Content-Encoding" in {
      Request[IO](method = Method.POST).putHeaders(`Content-Encoding`(ContentCoding.deflate)) ~>
      decodeRequestWith(ContentCoding.gzip)(completeOk)                                       ~> check { status shouldEqual Status.Ok }
    }
    "decode a length-less HTTP/2 gzip body instead of assuming it empty" in {
      Request[IO](method = Method.POST, httpVersion = HttpVersion.`HTTP/2`,
        body = Stream.emits(gzipped(text)).covary[IO])
        .putHeaders(`Content-Encoding`(ContentCoding.gzip)) ~> decodeRequest(echo) ~> check {
        responseAs[String] shouldEqual text
      }
    }
    "decode a chunked HTTP/1.1 gzip body without Content-Length" in {
      Request[IO](method = Method.POST, body = Stream.emits(gzipped(text)).covary[IO])
        .putHeaders(`Content-Encoding`(ContentCoding.gzip), `Transfer-Encoding`(TransferCoding.chunked)) ~>
      decodeRequest(echo)                                                                                ~> check { responseAs[String] shouldEqual text }
    }
    "reject a request with several codings, which it cannot decode" in {
      Seq(Seq("br, gzip"), Seq("gzip, deflate"), Seq("gzip,gzip"), Seq("gzip", "br"), Seq("br", "gzip"),
        Seq("identity", "gzip")).foreach { lines =>
        withClue(lines) {
          val request = Post("/", gzipped(text))
          val encoded = request.withHeaders(request.headers ++ contentEncodings(lines: _*))
          encoded ~> decodeRequest(echo) ~> check {
            rejections shouldEqual CodingDirectives.DefaultCoders.map(UnsupportedRequestEncodingRejection(_))
          }
          encoded ~!> Route.seal(decodeRequest(echo)) ~> check {
            responseAs[String] should include("The request's Content-Encoding is not supported")
          }
        }
      }
    }
    "reject a request whose Content-Encoding is not valid instead of taking it as unencoded" in {
      val request = Post("/", gzipped(text))
      request.withHeaders(request.headers ++ contentEncodings("gzip deflate")) ~> decodeRequest(echo) ~> check {
        rejections shouldEqual CodingDirectives.DefaultCoders.map(UnsupportedRequestEncodingRejection(_))
      }
    }
    // RFC 9110, section 5.6.1.2
    "ignore empty elements in the list of codings" in {
      Seq(Seq("gzip,"), Seq(" , gzip"), Seq("", "gzip")).foreach { lines =>
        withClue(lines) {
          val request = Post("/", gzipped(text))
          request.withHeaders(request.headers ++ contentEncodings(lines: _*)) ~> decodeRequest(echo) ~> check {
            responseAs[String] shouldEqual text
            header("Content-Encoding") shouldEqual None
          }
        }
      }
      val unencoded = Post("/", "plain")
      unencoded.withHeaders(unencoded.headers ++ contentEncodings("")) ~> decodeRequest(echo) ~> check {
        responseAs[String] shouldEqual "plain"
      }
    }
    "reject with UnsupportedRequestEncodingRejection for an unknown encoding" in {
      Post("/", "body") ~> addHeader(`Content-Encoding`(ContentCoding.unsafeFromString("br"))) ~> decodeRequest(echo) ~>
      check {
        rejections shouldEqual Seq(UnsupportedRequestEncodingRejection(ContentCoding.gzip),
          UnsupportedRequestEncodingRejection(ContentCoding.deflate),
          UnsupportedRequestEncodingRejection(ContentCoding.identity))
      }
    }
    "complete with 415 and the supported codings when sealed and the encoding is unknown" in {
      Post("/", "body")               ~> addHeader(`Content-Encoding`(ContentCoding.unsafeFromString("br"))) ~>
      Route.seal(decodeRequest(echo)) ~>
      check {
        status shouldEqual Status.UnsupportedMediaType
        header("Accept-Encoding").map(_.value) shouldEqual Some("gzip, deflate, identity")
        responseAs[String] shouldEqual
        "The request's Content-Encoding is not supported. Expected:\ngzip or deflate or identity"
      }
    }
    "say that an unencoded body is not accepted when the route requires an encoded one" in {
      val gzipOnly = Route.seal(decodeRequestWith(ContentCoding.gzip)(echo))
      Post("/", "plain") ~> gzipOnly ~> check {
        status shouldEqual Status.UnsupportedMediaType
        header("Accept-Encoding").map(_.value) shouldEqual Some("gzip, identity;q=0")
      }
      Post("/", gzipped(text)) ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~> gzipOnly ~> check {
        responseAs[String] shouldEqual text
        header("Accept-Encoding") shouldEqual None
      }
    }
    "name each supported coding once, without its q-value and without a wildcard" in {
      def accepts(name: String) = requestEncodedWith(ContentCoding.unsafeFromString(name))(completeOk)
      val halfDeflate = requestEncodedWith(ContentCoding.deflate.withQValue(QValue.unsafeFromString("0.5")))(completeOk)
      Post("/", "plain") ~> Route.seal(accepts("Example") ~ accepts("*") ~ accepts("DEFLATE") ~ halfDeflate) ~> check {
        status shouldEqual Status.UnsupportedMediaType
        header("Accept-Encoding").map(_.value) shouldEqual Some("example, deflate, identity;q=0")
      }
      Post("/", "plain") ~> Route.seal(accepts("*")) ~> check {
        status shouldEqual Status.UnsupportedMediaType
        header("Accept-Encoding") shouldEqual None
      }
    }
    "complete with 400 when the compressed body is corrupt" in {
      Post("/", "not gzip at all")    ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~>
      Route.seal(decodeRequest(echo)) ~>
      check {
        status shouldEqual Status.BadRequest
        responseAs[String] should include("The request's encoding is corrupt")
      }
    }
    "leave a decoded request visible to requestEntityPresent" in {
      Post("/", gzipped(text)) ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~> {
        decodeRequest { requestEntityPresent { echo } }
      } ~> check { responseAs[String] shouldEqual text }
    }
    "let a nested withSizeLimit limit the decoded body instead of the compressed one" in {
      Post("/", gzipped(text)) ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~> {
        withSizeLimit(100000) { decodeRequest { withSizeLimit(50000) { echo } } }
      } ~> check { responseAs[String] shouldEqual text }
    }
    "bound the decoded body to CodingDirectives.DefaultDecodeMaxBytes unless a nested directive says otherwise" in {
      val nineMiB = Stream.constant(0.toByte).take(9L * 1024 * 1024).covary[IO]
        .through(Compression[IO].gzip(fileName = None, modificationTime = None, comment = None,
          deflateParams = DeflateParams(header = ZLibParams.Header.GZIP)))
        .compile.to(Array).unsafeRunSync()
      val count: Route = extractRequest { request =>
        onSuccess(request.body.chunks.compile.fold(0L)((n, chunk) => n + chunk.size)) { n => complete(n.toString) }
      }
      Post("/", nineMiB) ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~> Route.seal(decodeRequest(count)) ~>
      check { status shouldEqual Status.PayloadTooLarge }
      Post("/", nineMiB)                                 ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~>
      Route.seal(decodeRequest(withoutSizeLimit(count))) ~>
      check { responseAs[String] shouldEqual (9L * 1024 * 1024).toString }
      Post("/", nineMiB)                                                 ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~>
      Route.seal(decodeRequest(withSizeLimit(10L * 1024 * 1024)(count))) ~>
      check { responseAs[String] shouldEqual (9L * 1024 * 1024).toString }
    }
    "reject with MalformedRequestContentRejection when entity reads a corrupt compressed body" in {
      Post("/", "definitely not gzip") ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~> decodeRequest(echo) ~>
      check {
        inside(rejection) { case MalformedRequestContentRejection(message, _) =>
          message shouldEqual "The request's encoding is corrupt"
        }
      }
    }
    "let an alternative handle a corrupt compressed body that entity rejected" in {
      Post("/", "definitely not gzip")             ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~>
      (decodeRequest(echo) ~ complete("fallback")) ~> check { responseAs[String] shouldEqual "fallback" }
    }
    "fail with 400 when a corrupt compressed body is read outside entity" in {
      val drain: Route = extractRequest { request => onSuccess(request.body.compile.drain)(completeOk) }
      Post("/", "definitely not gzip") ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~>
      Route.seal(decodeRequest(drain)) ~> check {
        status shouldEqual Status.BadRequest
        responseAs[String] should include("The request's encoding is corrupt")
      }
    }
    "gunzip over a real server" in {
      Post("/", gzipped(text)) ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~!> decodeRequest(echo) ~> check {
        responseAs[String] shouldEqual text
      }
    }
  }

  "the decodeRequestWith directive" should {
    "reject a request encoded differently" in {
      Post("/", deflated(text))                   ~> addHeader(`Content-Encoding`(ContentCoding.deflate)) ~>
      decodeRequestWith(ContentCoding.gzip)(echo) ~>
      check { rejection shouldEqual UnsupportedRequestEncodingRejection(ContentCoding.gzip) }
    }
  }

  "the requestEncodedWith directive" should {
    "reject a request without Content-Encoding when gzip is required" in {
      Post("/", "body") ~> requestEncodedWith(ContentCoding.gzip)(completeOk) ~> check {
        rejection shouldEqual UnsupportedRequestEncodingRejection(ContentCoding.gzip)
      }
    }
    "reject a request that has other codings besides the given one" in {
      for {
        lines <- Seq(Seq("gzip, br"), Seq("gzip", "br"))
        coding <- Seq(ContentCoding.gzip, ContentCoding.br, ContentCoding.identity)
      } withClue((lines, coding)) {
        Post("/", "body").withHeaders(contentEncodings(lines: _*)) ~> requestEncodedWith(coding)(completeOk) ~> check {
          rejection shouldEqual UnsupportedRequestEncodingRejection(coding)
        }
      }
    }
  }

  "Pekko's coding cases" when {
    // Pekko's CodingDirectivesSpec, case by case; compressed bytes differ between compressors, so the bodies are
    // compared after decompression
    val yeah: Route = complete("Yeah!")
    val nope: Route = complete(Status.NotFound, "Nope!")
    val drain: Route = extractRequest { request => onSuccess(request.body.compile.drain)(completeOk) }
    val textPlain = `Content-Type`(MediaType.text.plain, Charset.`UTF-8`)
    def acceptEncoding(value: String) = Header.Raw(CIString("Accept-Encoding"), value)

    "the identity (NoEncoding) decoder" should {
      val decode = decodeRequestWith(ContentCoding.identity)
      "decode the request content if it has a `Content-Encoding: identity` header and the content is not encoded" in {
        Post("/", "yes") ~> addHeader(`Content-Encoding`(ContentCoding.identity)) ~> decode(echo) ~> check {
          responseAs[String] shouldEqual "yes"
        }
      }
      "reject requests with content encoded with 'deflate'" in {
        Post("/", "yes") ~> addHeader(`Content-Encoding`(ContentCoding.deflate)) ~> decode(echo) ~> check {
          rejection shouldEqual UnsupportedRequestEncodingRejection(ContentCoding.identity)
        }
      }
      "decode the request content if no Content-Encoding header is present" in {
        Post("/", "yes") ~> decode(echo) ~> check { responseAs[String] shouldEqual "yes" }
      }
      "leave request without content unchanged" in {
        Post() ~> decode(completeOk) ~> check { status shouldEqual Status.Ok }
      }
      val echoBytes: Route = extractRequest { request =>
        onSuccess(request.body.compile.to(Array)) { bytes =>
          complete(
            request.contentType.fold("")(c => s"${c.mediaType.mainType}/${c.mediaType.subType}:") + bytes.mkString(","))
        }
      }
      "leave a strict request entity unchanged" in {
        val data = Array.fill[Byte](10000)(42.toByte)
        Post("/", data) ~> addHeader(`Content-Type`(MediaType.application.`octet-stream`)) ~> decode(echoBytes) ~>
        check { responseAs[String] shouldEqual "application/octet-stream:" + data.mkString(",") }
      }
      "leave a streamed request entity unchanged" in {
        val chunks = Stream("abc", "def", "ghi").through(utf8.encode).covary[IO]
        Post().withBodyStream(chunks) ~> addHeader(`Content-Type`(MediaType.application.`octet-stream`)) ~>
        decode(echoBytes)             ~> check {
          responseAs[String] shouldEqual "application/octet-stream:" + "abcdefghi".getBytes("UTF-8").mkString(",")
        }
      }
    }

    "the gzip decoder" should {
      val decode = decodeRequestWith(ContentCoding.gzip)
      "decode the request content if it has a `Content-Encoding: gzip` header and the content is gzip encoded" in {
        Post("/", gzipped("Hello")) ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~> decode(echo) ~> check {
          responseAs[String] shouldEqual "Hello"
        }
      }
      "reject the request content if it has encoding 'gzip' but is corrupt" in {
        Post("/", Array[Byte](0, 1, 2)) ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~>
        Route.seal(decode(drain))       ~> check {
          status shouldEqual Status.BadRequest
          responseAs[String] shouldEqual "The request's encoding is corrupt"
        }
      }
      "reject truncated gzip request content" in {
        Post("/", gzipped("Hello").dropRight(2)) ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~>
        Route.seal(decode(drain))                ~> check {
          status shouldEqual Status.BadRequest
          responseAs[String] shouldEqual "The request's encoding is corrupt"
        }
      }
      "reject requests without Content-Encoding header" in {
        Post("/", "yes") ~> decode(echo) ~> check {
          rejection shouldEqual UnsupportedRequestEncodingRejection(ContentCoding.gzip)
        }
      }
      "leave request without content unchanged" in {
        Post() ~> decode(completeOk) ~> check { status shouldEqual Status.Ok }
      }
    }

    "the encoder" should {
      "encode the response content with gzip if the response is not a success and request has no Accept-Encoding header" in {
        Post() ~> encodeResponseWith(ContentCoding.gzip)(nope) ~> check {
          status shouldEqual Status.NotFound
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.gzip)
          header[`Content-Type`] shouldEqual Some(textPlain)
          gunzipped shouldEqual "Nope!"
        }
      }
      "encode the response content with deflate if the response is not a success and request has no Accept-Encoding header" in {
        Post() ~> encodeResponseWith(ContentCoding.deflate)(nope) ~> check {
          status shouldEqual Status.NotFound
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.deflate)
          inflated shouldEqual "Nope!"
        }
      }
      "not encode the response content with gzip if the response is of status not allowing entity" in {
        Post() ~> encodeResponseWith(ContentCoding.gzip)(complete(Status.NoContent)) ~> check {
          status shouldEqual Status.NoContent
          header[`Content-Encoding`] shouldEqual None
          responseAs[Array[Byte]] shouldBe empty
        }
      }
      "allow compressed responses with no body for informational messages" in {
        Post() ~> encodeResponseWith(ContentCoding.deflate)(complete(Status.Continue, "Let's continue!")) ~> check {
          status shouldEqual Status.Continue
          header[`Content-Encoding`] shouldEqual None
          responseAs[Array[Byte]] shouldBe empty
        }
      }
    }

    "the gzip encoder" should {
      "encode the response content with gzip if the client accepts it with a dedicated Accept-Encoding header" in {
        Post() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponseWith(ContentCoding.gzip)(yeah) ~>
        check {
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.gzip)
          header[`Content-Type`] shouldEqual Some(textPlain)
          gunzipped shouldEqual "Yeah!"
        }
      }
      "leave responses with an already set Content-Encoding header unchanged" in {
        Post() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponseWith(ContentCoding.gzip) {
          respondWithHeader(Header.Raw(CIString("Content-Encoding"), "identity"))(completeOk)
        } ~> check {
          status shouldEqual Status.Ok
          headers.headers.filter(_.name == CIString("Content-Encoding")).map(_.value) shouldEqual List("identity")
          responseAs[Array[Byte]] shouldBe empty
        }
      }
      "correctly encode the chunk stream produced by a chunked response" in {
        val lengthy = "This is a somewhat lengthy text that is being chunked by the autochunk directive!"
        val chunked = Stream.emits(lengthy.getBytes("UTF-8")).chunkN(8).flatMap(Stream.chunk).covary[IO]
        Post() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponseWith(ContentCoding.gzip) {
          complete(Response[IO]().withBodyStream(chunked).withContentType(textPlain))
        } ~> check {
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.gzip)
          gunzipped shouldEqual lengthy
        }
      }
      "correctly encode the chunk stream produced by an empty chunked response" in {
        Post() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponseWith(ContentCoding.gzip) {
          // a streamed body without bytes: `Stream.empty` itself is http4s' known-empty `EmptyBody`
          complete(Response[IO]().withBodyStream(Stream.exec(IO.unit)).withContentType(textPlain))
        } ~> check {
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.gzip)
          gunzipped shouldEqual ""
        }
      }
    }

    "the encodeResponseWith(identity) directive" should {
      "produce a non-encoded response if the request has an `Accept-Encoding: gzip, identity` header" in {
        Post()                                           ~> addHeader(`Accept-Encoding`(ContentCoding.gzip, ContentCoding.identity)) ~>
        encodeResponseWith(ContentCoding.identity)(yeah) ~> check {
          header[`Content-Encoding`] shouldEqual None
          responseAs[String] shouldEqual "Yeah!"
        }
      }
      "produce a non-encoded response from (deflate, identity) for a request accepting gzip" in {
        Post()                                                                  ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~>
        encodeResponseWith(ContentCoding.deflate, ContentCoding.identity)(yeah) ~> check {
          header[`Content-Encoding`] shouldEqual None
          responseAs[String] shouldEqual "Yeah!"
        }
      }
    }

    "the encodeResponseWith directive" should {
      "produce a response encoded with the specified encoder if the request has a matching Accept-Encoding header" in {
        Post() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponseWith(ContentCoding.gzip)(yeah) ~>
        check {
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.gzip)
          gunzipped shouldEqual "Yeah!"
        }
      }
      "produce a response encoded with one of the specified encoders if the request has a matching Accept-Encoding header" in {
        Post()                                                              ~> addHeader(`Accept-Encoding`(ContentCoding.deflate)) ~>
        encodeResponseWith(ContentCoding.gzip, ContentCoding.deflate)(yeah) ~> check {
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.deflate)
          inflated shouldEqual "Yeah!"
        }
      }
      "produce a response encoded with the first of the specified encoders if the request has no Accept-Encoding header" in {
        Post() ~> encodeResponseWith(ContentCoding.gzip, ContentCoding.deflate)(yeah) ~> check {
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.gzip)
          gunzipped shouldEqual "Yeah!"
        }
      }
      "produce a response with no encoding if the request has an empty Accept-Encoding header" in {
        val encoders = encodeResponseWith(ContentCoding.gzip, ContentCoding.deflate, ContentCoding.identity)
        Post() ~> addHeader(acceptEncoding("")) ~> encoders(completeOk) ~> check {
          status shouldEqual Status.Ok
          header[`Content-Encoding`] shouldEqual None
        }
        // with a body, Pekko too picks the first encoder: an empty header leaves every coding at q=1
        Post() ~> addHeader(acceptEncoding("")) ~> encoders(yeah) ~> check {
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.gzip)
        }
      }
      "negotiate the correct content encoding" in {
        Post()                                                                                      ~> addHeader(acceptEncoding("identity;q=0.5, deflate;q=0, gzip")) ~>
        encodeResponseWith(ContentCoding.identity, ContentCoding.deflate, ContentCoding.gzip)(yeah) ~> check {
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.gzip)
          gunzipped shouldEqual "Yeah!"
        }
        Post()                                                              ~> addHeader(acceptEncoding("*, deflate;q=0.2")) ~>
        encodeResponseWith(ContentCoding.deflate, ContentCoding.gzip)(yeah) ~> check {
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.gzip)
        }
      }
      "reject the request if it has an Accept-Encoding header with an encoding that matches but is blacklisted" in {
        Post() ~> addHeader(acceptEncoding("gzip;q=0")) ~> encodeResponseWith(ContentCoding.gzip)(yeah) ~> check {
          rejection shouldEqual UnacceptedResponseEncodingRejection(Set(ContentCoding.gzip))
        }
      }
    }

    "the decodeRequest directive" should {
      "decode the request content if it has a `Content-Encoding: identity` header and the content is not encoded" in {
        Post("/", "yes") ~> addHeader(`Content-Encoding`(ContentCoding.identity)) ~> decodeRequest(echo) ~> check {
          responseAs[String] shouldEqual "yes"
        }
      }
      "reject the request if it has a `Content-Encoding: deflate` header but the request is encoded with gzip" in {
        Post("/", gzipped("Hello"))      ~> addHeader(`Content-Encoding`(ContentCoding.deflate)) ~>
        Route.seal(decodeRequest(drain)) ~> check {
          status shouldEqual Status.BadRequest
          responseAs[String] shouldEqual "The request's encoding is corrupt"
        }
      }
    }

    "the (decodeRequest & encodeResponse) compound directive" should {
      val decodeEncode = decodeRequest & encodeResponse
      "decode a gzip encoded request and produce a none encoded response if the request has no Accept-Encoding header" in {
        Post("/", gzipped("Hello")) ~> addHeader(`Content-Encoding`(ContentCoding.gzip)) ~> decodeEncode(echo) ~>
        check {
          header[`Content-Encoding`] shouldEqual None
          header[`Content-Type`] shouldEqual Some(textPlain)
          responseAs[String] shouldEqual "Hello"
        }
      }
      "decode a gzip encoded request and produce a deflate encoded response if the request has an `Accept-Encoding: deflate` header" in {
        Post("/", gzipped("Hello"))                 ~> addHeaders(`Content-Encoding`(ContentCoding.gzip),
          `Accept-Encoding`(ContentCoding.deflate)) ~> decodeEncode(echo) ~> check {
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.deflate)
          inflated shouldEqual "Hello"
        }
      }
      "decode an unencoded request and produce a gzip encoded response if the request has an `Accept-Encoding: gzip` header" in {
        Post("/", "Hello") ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> decodeEncode(echo) ~> check {
          header[`Content-Encoding`].map(_.contentCoding) shouldEqual Some(ContentCoding.gzip)
          gunzipped shouldEqual "Hello"
        }
      }
    }

    "the default marshaller" should {
      "allow compressed responses with no body for informational messages" in {
        Get() ~> addHeader(`Accept-Encoding`(ContentCoding.compress)) ~> encodeResponse(complete(Status.Continue)) ~>
        check { status shouldEqual Status.Continue }
      }
      "allow gzipped responses with no body for 204 messages" in {
        Get() ~> addHeader(`Accept-Encoding`(ContentCoding.gzip)) ~> encodeResponse(complete(Status.NoContent)) ~>
        check { status shouldEqual Status.NoContent }
      }
    }
  }
}
