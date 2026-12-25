package pl.iterators.stir.server.directives

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import org.http4s.{ EntityTag, Header, Headers, HttpDate, Method, Request, Response, Status }
import org.http4s.headers._
import org.typelevel.ci.CIString
import pl.iterators.stir.server._

import java.util.concurrent.atomic.AtomicBoolean

class CacheConditionDirectivesSpec extends RoutingSpec {
  override implicit def runtime: IORuntime = IORuntime.global

  val timestamp = HttpDate.unsafeFromEpochSecond(System.currentTimeMillis() / 1000 - 3600)
  val ifUnmodifiedSince = `If-Unmodified-Since`(timestamp)
  val ifModifiedSince = `If-Modified-Since`(timestamp)
  val tag = EntityTag("fresh")

  def taggedAndTimestamped: Route = conditional(tag, timestamp) { completeOk }

  "the conditional directive" should {
    "return OK and the expected headers for an unconditional GET" in {
      Get() ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.Ok
        header[ETag] shouldEqual Some(ETag(tag))
        header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
      }
    }
    "return 304 for a GET whose If-None-Match matches" in {
      Get() ~> addHeader(`If-None-Match`(tag)) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.NotModified
        header[ETag] shouldEqual Some(ETag(tag))
      }
    }
    "return 304 for a GET whose If-None-Match matches weakly" in {
      Get() ~> addHeader(`If-None-Match`(EntityTag("fresh", EntityTag.Weak))) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.NotModified
      }
    }
    "return 304 for a GET with If-None-Match: *" in {
      Get() ~> addHeader(`If-None-Match`.`*`) ~> taggedAndTimestamped ~> check { status shouldEqual Status.NotModified }
    }
    "return 412 for a PUT whose If-None-Match matches" in {
      Put() ~> addHeader(`If-None-Match`(tag)) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.PreconditionFailed
      }
    }
    "return OK when If-None-Match does not match" in {
      Get() ~> addHeader(`If-None-Match`(EntityTag("stale"))) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.Ok
      }
    }
    "return 304 for a GET whose If-Modified-Since is not older than Last-Modified" in {
      Get() ~> addHeader(ifModifiedSince) ~> taggedAndTimestamped ~> check { status shouldEqual Status.NotModified }
    }
    "return OK when the resource changed after If-Modified-Since" in {
      val earlier = HttpDate.unsafeFromEpochSecond(timestamp.epochSecond - 60)
      Get() ~> addHeader(`If-Modified-Since`(earlier)) ~> taggedAndTimestamped ~> check { status shouldEqual Status.Ok }
    }
    "treat an If-Modified-Since of the current second as valid" in {
      val now = HttpDate.unsafeFromEpochSecond(System.currentTimeMillis() / 1000)
      Get() ~> addHeader(`If-Modified-Since`(now)) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.NotModified
      }
    }
    "ignore If-Modified-Since on a PUT" in {
      Put() ~> addHeader(ifModifiedSince) ~> taggedAndTimestamped ~> check { status shouldEqual Status.Ok }
    }
    // RFC 10008, section 2.6: a conditional QUERY is evaluated like a GET
    "return 304 for a QUERY whose If-None-Match matches" in {
      Query("/", "select *") ~> addHeader(`If-None-Match`(tag)) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.NotModified
        header[ETag] shouldEqual Some(ETag(tag))
      }
    }
    "return 304 for a QUERY whose If-Modified-Since is not older than Last-Modified" in {
      Query("/", "select *") ~> addHeader(ifModifiedSince) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.NotModified
      }
    }
    "return 304 for a QUERY with If-None-Match: *" in {
      Query("/", "select *") ~> addHeader(`If-None-Match`.`*`) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.NotModified
      }
    }
    "return 412 for a POST whose If-None-Match matches" in {
      Post() ~> addHeader(`If-None-Match`(tag)) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.PreconditionFailed
      }
    }
    "ignore If-Modified-Since on a POST" in {
      Post() ~> addHeader(ifModifiedSince) ~> taggedAndTimestamped ~> check { status shouldEqual Status.Ok }
    }
    "return 412 when If-Match does not match" in {
      Get() ~> addHeader(`If-Match`(EntityTag("stale"))) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.PreconditionFailed
      }
    }
    "return 412 when If-Match matches only weakly" in {
      Get() ~> addHeader(`If-Match`(EntityTag("fresh", EntityTag.Weak))) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.PreconditionFailed
      }
    }
    "return OK when If-Match matches strongly" in {
      Get() ~> addHeader(`If-Match`(tag)) ~> taggedAndTimestamped ~> check { status shouldEqual Status.Ok }
    }
    "return 412 when the resource changed after If-Unmodified-Since" in {
      val earlier = HttpDate.unsafeFromEpochSecond(timestamp.epochSecond - 60)
      Get() ~> addHeader(`If-Unmodified-Since`(earlier)) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.PreconditionFailed
      }
    }
    "return OK when the resource is unchanged since If-Unmodified-Since" in {
      Get() ~> addHeader(ifUnmodifiedSince) ~> taggedAndTimestamped ~> check { status shouldEqual Status.Ok }
    }
    "not override headers the inner route already set" in {
      val other = EntityTag("inner")
      Get() ~> conditional(tag) { mapResponse(_.putHeaders(ETag(other))) { completeOk } } ~> check {
        header[ETag] shouldEqual Some(ETag(other))
      }
    }
    "work with only an ETag" in {
      Get() ~> addHeader(`If-None-Match`(tag)) ~> conditional(tag) { completeOk } ~> check {
        status shouldEqual Status.NotModified
        header[`Last-Modified`] shouldEqual None
      }
    }
    "work with only a Last-Modified date" in {
      Get() ~> addHeader(ifModifiedSince) ~> conditional(timestamp) { completeOk } ~> check {
        status shouldEqual Status.NotModified
        header[ETag] shouldEqual None
      }
    }
    // the cases below are Pekko's CacheConditionDirectivesSpec ones that had no counterpart yet
    val earlier = HttpDate.unsafeFromEpochSecond(timestamp.epochSecond - 60)
    val later = HttpDate.unsafeFromEpochSecond(timestamp.epochSecond + 60)
    def weak: Route = conditional(EntityTag("fresh", EntityTag.Weak), timestamp) { completeOk }
    def timestampedOnly: Route = conditional(timestamp) { completeOk }
    def rangeHeaderSeen: Route = (conditional(tag, timestamp) & optionalHeaderValueByType[Range]) { range =>
      complete(range.isDefined.toString)
    }

    "ignore If-Modified-Since if If-None-Match is defined" in {
      Get() ~> addHeaders(`If-None-Match`(tag), `If-Modified-Since`(earlier)) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.NotModified
      }
      Get() ~> addHeaders(`If-None-Match`(EntityTag("old")), ifModifiedSince) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.Ok
      }
    }
    "ignore If-Modified-Since on a QUERY if If-None-Match is defined" in {
      Query("/", "select *") ~> addHeaders(`If-None-Match`(tag), `If-Modified-Since`(earlier)) ~>
      taggedAndTimestamped   ~> check { status shouldEqual Status.NotModified }
      Query("/", "select *") ~> addHeaders(`If-None-Match`(EntityTag("old")), ifModifiedSince) ~>
      taggedAndTimestamped   ~> check { status shouldEqual Status.Ok }
    }
    "return NotModified for matching resources whatever else the If-None-Match lists" in {
      Get()                ~> addHeaders(`If-None-Match`(tag, EntityTag("some"), EntityTag("other")), ifModifiedSince) ~>
      taggedAndTimestamped ~> check {
        status shouldEqual Status.NotModified
        header[ETag] shouldEqual Some(ETag(tag))
        header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
      }
      Get() ~> addHeaders(`If-None-Match`(tag), `If-Modified-Since`(later)) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.NotModified
      }
    }
    "return NotModified for matching weak resources" in {
      val weakTag = EntityTag("fresh", EntityTag.Weak)
      Get() ~> addHeader(`If-None-Match`(tag)) ~> weak ~> check {
        status shouldEqual Status.NotModified
        header[ETag] shouldEqual Some(ETag(weakTag))
      }
      Get() ~> addHeader(`If-None-Match`(weakTag)) ~> weak ~> check {
        status shouldEqual Status.NotModified
        header[ETag] shouldEqual Some(ETag(weakTag))
      }
    }
    "return normally for If-Match: * and a matching If-Unmodified-Since on an unsafe method" in {
      Put() ~> addHeader(`If-Match`.`*`)    ~> taggedAndTimestamped ~> check { status shouldEqual Status.Ok }
      Put() ~> addHeader(`If-Match`(tag))   ~> taggedAndTimestamped ~> check { status shouldEqual Status.Ok }
      Put() ~> addHeader(ifUnmodifiedSince) ~> taggedAndTimestamped ~> check { status shouldEqual Status.Ok }
    }
    "return PreconditionFailed without validators for non-matching If-Match/If-Unmodified-Since on a PUT" in {
      Put() ~> addHeader(`If-Match`(EntityTag("old"))) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.PreconditionFailed
        header[ETag] shouldEqual None
        header[`Last-Modified`] shouldEqual None
      }
      Put() ~> addHeader(`If-Unmodified-Since`(earlier)) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.PreconditionFailed
      }
    }
    "ignore If-Unmodified-Since if If-Match is defined" in {
      Put() ~> addHeaders(`If-Match`(tag), `If-Unmodified-Since`(earlier)) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.Ok
      }
      Put() ~> addHeaders(`If-Match`(EntityTag("old")), ifModifiedSince) ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.PreconditionFailed
      }
    }
    "not filter out a Range header if If-Range does match the timestamp" in {
      Get() ~> addHeaders(`If-Range`.LastModified(timestamp): `If-Range`, Range(0, 10)) ~> rangeHeaderSeen ~> check {
        status shouldEqual Status.Ok
        responseAs[String] shouldEqual "true"
      }
    }
    "filter out a Range header if If-Range doesn't match the timestamp" in {
      Get() ~> addHeaders(`If-Range`.LastModified(earlier): `If-Range`, Range(0, 10)) ~> rangeHeaderSeen ~> check {
        status shouldEqual Status.Ok
        responseAs[String] shouldEqual "false"
      }
    }
    "not filter out a Range header if If-Range does match the ETag" in {
      Get() ~> addHeaders(`If-Range`.ETag(tag): `If-Range`, Range(0, 10)) ~> rangeHeaderSeen ~> check {
        status shouldEqual Status.Ok
        responseAs[String] shouldEqual "true"
      }
    }
    "filter out a Range header if If-Range doesn't match the ETag" in {
      Get() ~> addHeaders(`If-Range`.ETag(EntityTag("other")): `If-Range`, Range(0, 10)) ~> rangeHeaderSeen ~> check {
        status shouldEqual Status.Ok
        responseAs[String] shouldEqual "false"
      }
    }
    "filter out a Range header of a QUERY if If-Range doesn't match" in {
      Query("/", "select *") ~> addHeaders(`If-Range`.ETag(EntityTag("other")): `If-Range`, Range(0, 10)) ~>
      rangeHeaderSeen        ~> check { responseAs[String] shouldEqual "false" }
      Query("/", "select *") ~> addHeaders(`If-Range`.LastModified(earlier): `If-Range`, Range(0, 10))    ~>
      rangeHeaderSeen        ~> check { responseAs[String] shouldEqual "false" }
    }
    "not filter out a Range header of a QUERY if If-Range does match" in {
      Query("/", "select *") ~> addHeaders(`If-Range`.ETag(tag): `If-Range`, Range(0, 10)) ~> rangeHeaderSeen ~> check {
        responseAs[String] shouldEqual "true"
      }
    }
    "ignore If-Match if the ETag is omitted" in {
      Get() ~> addHeader(`If-Match`(EntityTag("old"))) ~> timestampedOnly ~> check {
        status shouldEqual Status.Ok
        header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
      }
    }
    "ignore If-None-Match if the ETag is omitted" in {
      Get() ~> addHeader(`If-None-Match`(EntityTag("old"))) ~> timestampedOnly ~> check {
        status shouldEqual Status.Ok
        header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
      }
    }
    "ignore If-Modified-Since if If-None-Match lists tags, also when the ETag is omitted" in {
      Seq(Method.GET, Method.HEAD, Method.QUERY).foreach { method =>
        withClue(method) {
          Request[IO](method) ~> addHeaders(`If-None-Match`(EntityTag("old")), ifModifiedSince) ~> timestampedOnly ~>
          check { status shouldEqual Status.Ok }
        }
      }
    }
    "match If-None-Match: * by the modification date when the ETag is omitted" in {
      Seq(Method.GET, Method.HEAD, Method.QUERY).foreach { method =>
        withClue(method) {
          Request[IO](method) ~> addHeaders(`If-None-Match`.`*`, `If-Modified-Since`(earlier)) ~> timestampedOnly ~>
          check {
            status shouldEqual Status.NotModified
            header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
          }
        }
      }
      val written = new AtomicBoolean(false)
      Seq(Method.PUT, Method.POST, Method.PATCH, Method.DELETE).foreach { method =>
        withClue(method) {
          Request[IO](method)                                               ~> addHeader(`If-None-Match`.`*`) ~>
          conditional(timestamp) { complete(IO(written.set(true)).as("")) } ~>
          check { status shouldEqual Status.PreconditionFailed }
        }
      }
      written.get shouldEqual false
    }
    "ignore If-None-Match: * when neither an ETag nor a modification date is known" in {
      Put() ~> addHeader(`If-None-Match`.`*`) ~> conditional(None, None) { completeOk } ~> check {
        status shouldEqual Status.Ok
      }
    }
    // the headers are appended one by one, since `putHeaders` would replace the first line
    def withLines(request: Request[IO], lines: (String, String)*): Request[IO] =
      request.withHeaders(Headers(lines.map { case (name, value) => Header.Raw(CIString(name), value) }.toList))

    "read the tags of every If-None-Match line" in {
      Seq(Seq("\"a\"", "\"fresh\""), Seq("\"a\", \"b\"", "\"c\", W/\"fresh\""), Seq("\"a\"", "*")).foreach { lines =>
        withClue(lines) {
          val headers = lines.map("If-None-Match" -> _)
          withLines(Get(), headers: _*)                          ~> taggedAndTimestamped ~> check { status shouldEqual Status.NotModified }
          withLines(Get(), headers: _*) ~!> taggedAndTimestamped ~> check { status shouldEqual Status.NotModified }
          withLines(Put(), headers: _*)                          ~> taggedAndTimestamped ~> check {
            status shouldEqual Status.PreconditionFailed
          }
        }
      }
      withLines(Get(), "If-None-Match" -> "\"a\"", "If-None-Match" -> "\"b\"") ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.Ok
      }
    }
    "read the tags of every If-Match line" in {
      withLines(Put(), "If-Match" -> "\"a\"", "If-Match" -> "\"fresh\"") ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.Ok
      }
      withLines(Put(), "If-Match" -> "\"a\"", "If-Match" -> "W/\"fresh\"") ~> taggedAndTimestamped ~> check {
        status shouldEqual Status.PreconditionFailed
      }
    }
    "not let an If-Match: * line override the tags of another line" in {
      Seq(Seq("\"old\"", "*"), Seq("*", "\"old\"")).foreach { lines =>
        withClue(lines) {
          withLines(Put(), lines.map("If-Match" -> _): _*) ~> taggedAndTimestamped ~> check {
            status shouldEqual Status.PreconditionFailed
          }
        }
      }
      Seq(Seq("\"fresh\"", "*"), Seq("*", "*")).foreach { lines =>
        withClue(lines) {
          withLines(Put(), lines.map("If-Match" -> _): _*) ~> taggedAndTimestamped ~> check {
            status shouldEqual Status.Ok
          }
        }
      }
    }
    "compare If-Unmodified-Since with the modification date only, also when it is in the future" in {
      val future = HttpDate.unsafeFromEpochSecond(System.currentTimeMillis() / 1000 + 86400)
      Seq(Method.GET, Method.HEAD, Method.PUT).foreach { method =>
        withClue(method) {
          Request[IO](method) ~> addHeader(`If-Unmodified-Since`(future)) ~> taggedAndTimestamped ~> check {
            status shouldEqual Status.Ok
          }
        }
      }
    }
    "filter out a Range header if the date of If-Range is not exactly the modification date" in {
      Seq(Get(), Query("/", "select *")).foreach { request =>
        withClue(request.method) {
          request ~> addHeaders(`If-Range`.LastModified(later): `If-Range`, Range(0, 10)) ~> rangeHeaderSeen ~> check {
            responseAs[String] shouldEqual "false"
          }
        }
      }
    }
    "filter out a Range header if the date of If-Range is the modification date but still in the future" in {
      val future = HttpDate.unsafeFromEpochSecond(System.currentTimeMillis() / 1000 + 86400)
      val route = (conditional(future) & optionalHeaderValueByType[Range]) { range =>
        complete(range.isDefined.toString)
      }
      Get() ~> addHeaders(`If-Range`.LastModified(future): `If-Range`, Range(0, 10)) ~> route ~> check {
        responseAs[String] shouldEqual "false"
      }
    }
    // RFC 9110, section 9.3.4: they describe the representation before the write
    "not add its validators to a successful response to a PUT" in {
      Seq(Status.Ok, Status.Created, Status.NoContent).foreach { result =>
        withClue(result) {
          Put() ~> addHeader(`If-Match`(tag)) ~> conditional(tag, timestamp) { complete(result) } ~> check {
            status shouldEqual result
            header[ETag] shouldEqual None
            header[`Last-Modified`] shouldEqual None
          }
        }
      }
    }
    "keep the validators that the inner route sets on a response to a PUT" in {
      val stored = Response[IO](Status.NoContent).putHeaders(ETag(EntityTag("stored")))
      Put() ~> conditional(tag, timestamp) { complete(stored) } ~> check {
        header[ETag] shouldEqual Some(ETag(EntityTag("stored")))
        header[`Last-Modified`] shouldEqual None
      }
    }
    "add its validators to other responses to a PUT and to successful responses to other methods" in {
      Seq(Status.SeeOther, Status.Conflict).foreach { result =>
        withClue(result) {
          Put() ~> conditional(tag, timestamp) { complete(result) } ~> check {
            header[ETag] shouldEqual Some(ETag(tag))
            header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
          }
        }
      }
      Seq(Method.GET, Method.HEAD, Method.PATCH, Method.DELETE).foreach { method =>
        withClue(method) {
          Request[IO](method) ~> taggedAndTimestamped ~> check { header[ETag] shouldEqual Some(ETag(tag)) }
        }
      }
    }
    // RFC 9110, section 13.2.1
    "ignore preconditions on methods that do not select a representation" in {
      Seq(Method.OPTIONS, Method.TRACE, Method.CONNECT).foreach { method =>
        Seq("If-None-Match" -> "*", "If-None-Match" -> "\"fresh\"", "If-Match" -> "\"old\"",
          "If-Unmodified-Since" -> "Thu, 01 Jan 1970 00:00:01 GMT").foreach { precondition =>
          withClue((method, precondition)) {
            withLines(Request[IO](method), precondition) ~> taggedAndTimestamped ~> check {
              status shouldEqual Status.Ok
              header[ETag] shouldEqual Some(ETag(tag))
              header[`Last-Modified`] shouldEqual Some(`Last-Modified`(timestamp))
            }
          }
        }
      }
    }
  }
}
