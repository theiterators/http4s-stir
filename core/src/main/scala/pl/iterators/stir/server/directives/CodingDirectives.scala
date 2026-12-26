package pl.iterators.stir.server.directives

import cats.effect.IO
import fs2.Stream
import fs2.compression.{ Compression, DeflateParams, InflateParams, ZLibParams }
import fs2.io.compression.fs2ioCompressionForIO
import org.http4s.{ ContentCoding, EntityBody, QValue, Request, Response, Status, TransferCoding }
import org.http4s.headers.{ `Accept-Encoding`, `Content-Encoding`, `Content-Length`, `Transfer-Encoding` }
import pl.iterators.stir.impl.util._
import pl.iterators.stir.server._

import scala.util.control.NonFatal

/**
 * @groupname coding Coding directives
 * @groupprio coding 50
 */
trait CodingDirectives {
  import BasicDirectives._
  import CodingDirectives._
  import RouteDirectives._

  /**
   * Rejects the request with an [[UnacceptedResponseEncodingRejection]] if the given response encoding is not
   * accepted by the client.
   *
   * @group coding
   */
  def responseEncodingAccepted(encoding: ContentCoding): Directive0 =
    extractRequest.flatMap { request =>
      if (qValueFor(request, encoding).isAcceptable) pass
      else reject(UnacceptedResponseEncodingRejection(Set(encoding)))
    }

  /**
   * Encodes the response with the encoding that is requested by the client via the `Accept-Encoding` header,
   * choosing between identity, gzip and deflate by the rules of http://tools.ietf.org/html/rfc7231#section-5.3.4.
   * If the header is missing, or none of gzip and deflate is acceptable, no encoding is used. Responses that are
   * already encoded, have no entity, or have a non-compressible media type are left alone.
   *
   * @group coding
   */
  def encodeResponse: Directive0 = _encodeResponse(DefaultEncodeResponseEncoders)

  /**
   * Encodes the response with the first of the given encoders the client accepts (all of them when the
   * `Accept-Encoding` header is missing; the first one wins ties). Rejects with an
   * [[UnacceptedResponseEncodingRejection]] when the client accepts none of them. Throws an
   * `IllegalArgumentException` for a coding other than gzip (or its old name x-gzip), deflate and identity; nested in
   * another directive it does so for each request, as inner routes are created per request.
   *
   * @group coding
   */
  def encodeResponseWith(first: ContentCoding, more: ContentCoding*): Directive0 =
    _encodeResponse((first +: more).toList.map(requireSupported))

  /**
   * Decodes the incoming request with the given coding (gzip, deflate or identity). Requests encoded differently
   * are rejected with an [[UnsupportedRequestEncodingRejection]]; requests known to carry no body (`Content-Length:
   * 0`, or HTTP/1.x with neither a length nor chunking) pass through untouched. The decoded request carries `Transfer-Encoding: chunked` instead of its `Content-Length`,
   * since the decoded size is unknown, and its decoded body is bounded to [[CodingDirectives.DefaultDecodeMaxBytes]]
   * unless a nested `withSizeLimit` / `withoutSizeLimit` says otherwise. A corrupt compressed body fails the entity
   * stream with a `400` ([[IllegalRequestException]]); `entity` turns that into a [[MalformedRequestContentRejection]]
   * so alternatives still apply. Throws an `IllegalArgumentException` for any other coding, like
   * `encodeResponseWith`.
   *
   * @group coding
   */
  def decodeRequestWith(decoder: ContentCoding): Directive0 = {
    requireSupported(decoder)
    val applyDecoder: Directive0 =
      if (isIdentity(decoder)) pass
      else mapRequest { request =>
        request.withBodyStream(decodeBody(decoder, request.body))
          .removeHeader[`Content-Encoding`]
          .removeHeader[`Content-Length`]
          .putHeaders(`Transfer-Encoding`(TransferCoding.chunked))
      } & MiscDirectives.withSizeLimit(DefaultDecodeMaxBytes) // nested withSizeLimit / withoutSizeLimit override it

    knownEmptyRequest |
    (requestEncodedWith(decoder) & applyDecoder &
    cancelRejections(classOf[UnsupportedRequestEncodingRejection]))
  }

  /**
   * Rejects the request with an [[UnsupportedRequestEncodingRejection]] if its `Content-Encoding` (identity when
   * absent) does not match the given one. One that lists several codings matches none.
   *
   * @group coding
   */
  def requestEncodedWith(encoding: ContentCoding): Directive0 =
    extract(ctx => requestEncoding(ctx.request)).flatMap { actual =>
      if (actual.exists(sameCoding(_, encoding))) pass else reject(UnsupportedRequestEncodingRejection(encoding))
    }

  /**
   * Decodes the incoming request if it is encoded with one of the given codings (gzip, deflate and identity when
   * none are given). A request encoded differently is rejected with one
   * [[UnsupportedRequestEncodingRejection]] per coding. Throws an `IllegalArgumentException` for a coding other than
   * these three, like `encodeResponseWith`.
   *
   * @group coding
   */
  def decodeRequestWith(decoders: ContentCoding*): Directive0 =
    theseOrDefault(decoders).map(decodeRequestWith(_: ContentCoding)).reduce(_ | _)

  /**
   * Decompresses the incoming request if it is `gzip` or `deflate` compressed; uncompressed requests pass through.
   *
   * @group coding
   */
  def decodeRequest: Directive0 = decodeRequestWith(DefaultCoders: _*)

  /**
   * Inspects the response and adds a `Content-Encoding: gzip` header if it was served by `getFromFile`,
   * `getFromDirectory`, `getFromResource` or `getFromResourceDirectory` from a `.svgz` or `name.ext.gz` file whose
   * content type is not an archive (`application/gzip`) and no `Content-Encoding` is present yet. Those directives
   * already do this when their [[ContentTypeResolver]] typed the file, so this is only needed around a file served
   * with an explicit content type (for example `logo.svgz` as `image/svg+xml`).
   *
   * @group coding
   */
  def withPrecompressedMediaTypeSupport: Directive0 =
    mapResponse { response =>
      val servedGzipped = response.attributes.lookup(FileAndResourceDirectives.ServedNameKey)
        .exists(name => FileAndResourceDirectives.isPrecompressed(name, response.contentType))
      if (servedGzipped && response.headers.get[`Content-Encoding`].isEmpty)
        response.putHeaders(`Content-Encoding`(ContentCoding.gzip))
      else response
    }
}

object CodingDirectives extends CodingDirectives {
  import BasicDirectives._
  import RouteDirectives._

  /** The codings `decodeRequest` understands, in order. */
  val DefaultCoders: Seq[ContentCoding] = Seq(ContentCoding.gzip, ContentCoding.deflate, ContentCoding.identity)

  /** Pekko's `decode-max-size`: the most bytes a decoded request body may expand to (8 MiB). */
  val DefaultDecodeMaxBytes: Long = 8L * 1024 * 1024

  // same entries as DefaultCoders but in different order
  private val DefaultEncodeResponseEncoders =
    Seq(ContentCoding.identity, ContentCoding.gzip, ContentCoding.deflate)

  private val compression: Compression[IO] = fs2ioCompressionForIO

  // each chunk is flushed, as Pekko's encoders flush every chunk: a streamed response (server-sent events, a slow
  // producer) reaches the client as it is produced instead of when zlib's internal buffer fills or the stream ends
  // (scala-native's Deflater ignores the flush mode, so on Native the output is still buffered)
  private val GzipParams =
    DeflateParams(header = ZLibParams.Header.GZIP, flushMode = DeflateParams.FlushMode.SYNC_FLUSH)
  private val DeflateZlibParams =
    DeflateParams(header = ZLibParams.Header.ZLIB, flushMode = DeflateParams.FlushMode.SYNC_FLUSH)
  private val InflateZlibParams = InflateParams(header = ZLibParams.Header.ZLIB)

  private def theseOrDefault(these: Seq[ContentCoding]): Seq[ContentCoding] =
    if (these.isEmpty) DefaultCoders else these

  private def sameName(a: ContentCoding, b: ContentCoding): Boolean = a.coding.equalsIgnoreCase(b.coding)
  private def isGzip(coding: ContentCoding): Boolean =
    sameName(coding, ContentCoding.gzip) || coding.coding.equalsIgnoreCase("x-gzip")

  /** `x-gzip` is an old name of gzip and to be treated as the same coding (RFC 9110, section 8.4.1.3). */
  private def sameCoding(a: ContentCoding, b: ContentCoding): Boolean = sameName(a, b) || (isGzip(a) && isGzip(b))
  private def isIdentity(coding: ContentCoding): Boolean = sameCoding(coding, ContentCoding.identity)

  /** Fails for a coding whose body would otherwise be deflated or inflated under its name. */
  private def requireSupported(coding: ContentCoding): ContentCoding = {
    require(isGzip(coding) || sameCoding(coding, ContentCoding.deflate) || isIdentity(coding),
      s"unsupported content coding '${coding.coding}', expected one of gzip, deflate, identity")
    coding
  }

  /** A response served from a `.svgz` or `.gz` file is already gzipped; never compress it again. */
  private def isPrecompressed(response: Response[IO]): Boolean =
    response.attributes.lookup(FileAndResourceDirectives.ServedNameKey).exists { name =>
      val lower = name.toRootLowerCase
      lower.endsWith(".svgz") || lower.endsWith(".gz")
    }

  /**
   * Passes requests known to carry no body: `Content-Length: 0`, or an HTTP/1.x request with neither a length nor
   * chunking (RFC 7230 3.3.3). A length-less HTTP/2 body is not taken as empty here (`requestEntityEmpty` reads its
   * first chunk to find out, which must not happen here before the decoder), because skipping the decoder would hand compressed bytes to the route.
   */
  private val knownEmptyRequest: Directive0 =
    extract { ctx =>
      val request = ctx.request
      request.contentLength.contains(0L) ||
      (request.httpVersion.major < 2 && request.contentLength.isEmpty && !request.isChunked)
    }.flatMap(if (_) pass else reject)

  /**
   * The request's one content coding, `identity` without any. `None` for several codings or an invalid value, both of
   * which http4s' `Content-Encoding` can't express: taking them as `identity` would hand on a body that is still encoded.
   */
  private def requestEncoding(request: Request[IO]): Option[ContentCoding] = {
    val lines = request.headers.headers.filter(_.name == `Content-Encoding`.headerInstance.name)
    lines.flatMap(_.value.split(',')).map(_.trim).filter(_.nonEmpty) match {
      case Nil           => Some(ContentCoding.identity)
      case coding :: Nil => ContentCoding.parse(coding).toOption
      case _             => None
    }
  }

  /** Without an `Accept-Encoding` header every coding is acceptable; otherwise the header's q-value (`*` included). */
  private def qValueFor(request: Request[IO], coding: ContentCoding): QValue =
    request.headers.get[`Accept-Encoding`].fold(QValue.One) { accepted =>
      // http4s compares names only, so a header without the coding's own name is searched for its alias first
      if (accepted.values.exists(sameName(_, coding))) accepted.qValue(coding)
      else accepted.values.find(sameCoding(_, coding)).fold(accepted.qValue(coding))(_.qValue)
    }

  private def hasMatchingFor(request: Request[IO], coding: ContentCoding): Boolean =
    request.headers.get[`Accept-Encoding`].exists(_.values.exists(v => sameCoding(v, coding) || v.coding == "*"))

  private def _encodeResponse(encoders: Seq[ContentCoding]): Directive0 =
    extractRequest.flatMap { request =>
      val acceptable = encoders.map(encoder => encoder -> qValueFor(request, encoder)).filter(_._2.isAcceptable)
      acceptable.maxByOption(_._2.thousandths) match {
        case Some((encoder, _)) => mapResponse(encodeResponse(encoder))
        case None               =>
          // identity is acceptable unless the client explicitly refused it (RFC 7231 5.3.4)
          if (encoders.exists(isIdentity) && !hasMatchingFor(request, ContentCoding.identity)) pass
          else reject(UnacceptedResponseEncodingRejection(encoders.toSet))
      }
    }

  private def encodeResponse(coding: ContentCoding)(response: Response[IO]): Response[IO] =
    if (isIdentity(coding) || !isCompressible(response)) response
    else
      response.withBodyStream(encodeBody(coding, response.body))
        .removeHeader[`Content-Length`]
        .putHeaders(`Content-Encoding`(coding))

  private def isCompressible(response: Response[IO]): Boolean =
    response.status.isEntityAllowed &&
    !isPrecompressed(response) &&
    !MiscDirectives.isKnownEmpty(response) &&
    !response.headers.contains[`Content-Encoding`] && // `get` finds no list of several codings
    response.contentType.forall(_.mediaType.compressible)

  // fs2 moves to the next chunk once the deflater has taken all input, which can leave part of a large chunk's flush
  // pending until the next chunk arrives; chunks below the deflater's buffer are flushed whole
  private val MaxChunkToFlush = 16 * 1024

  private def encodeBody(coding: ContentCoding, body: EntityBody[IO]): EntityBody[IO] = {
    val bounded = body.chunkLimit(MaxChunkToFlush).unchunks
    if (isGzip(coding))
      bounded.through(compression.gzip(fileName = None, modificationTime = None, comment = None,
        deflateParams = GzipParams))
    else bounded.through(compression.deflate(DeflateZlibParams))
  }

  private def decodeBody(coding: ContentCoding, body: EntityBody[IO]): EntityBody[IO] = {
    val decoded =
      if (isGzip(coding)) body.through(compression.gunzip()).flatMap(_.content)
      else body.through(compression.inflate(InflateZlibParams))
    decoded.handleErrorWith {
      case e: EntityStreamSizeException => Stream.raiseError[IO](e)
      case NonFatal(_)                  =>
        Stream.raiseError[IO](IllegalRequestException(Status.BadRequest, "The request's encoding is corrupt"))
    }
  }
}
