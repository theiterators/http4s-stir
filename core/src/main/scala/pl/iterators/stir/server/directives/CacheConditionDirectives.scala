package pl.iterators.stir.server.directives

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all._
import org.http4s.{ EntityTag, Headers, HttpDate, Method, Response, Status }
import org.http4s.headers._
import pl.iterators.stir.server._

/**
 * @groupname cachecondition Cache condition directives
 * @groupprio cachecondition 20
 */
trait CacheConditionDirectives {
  import BasicDirectives._
  import CacheConditionDirectives._
  import RouteDirectives._

  /**
   * Wraps its inner route with support for Conditional Requests as defined by
   * https://www.rfc-editor.org/rfc/rfc9110.html#section-13: the algorithm of section 13.2.2 decides between
   * `304 Not Modified`, `412 Precondition Failed` and running the inner route, and the `ETag` / `Last-Modified` headers
   * are added to the response unless the inner route set them itself. A `QUERY` request is evaluated like a `GET`
   * (https://www.rfc-editor.org/rfc/rfc10008.html#section-2.6).
   *
   * A successful response to a `PUT` does not get the headers, which describe the representation before the write; the
   * inner route can set the new ones. The preconditions of `OPTIONS`, `TRACE` and `CONNECT` requests are ignored.
   *
   * @group cachecondition
   */
  def conditional(eTag: EntityTag): Directive0 = conditional(Some(eTag), None)

  /**
   * @group cachecondition
   */
  def conditional(lastModified: HttpDate): Directive0 = conditional(None, Some(lastModified))

  /**
   * @group cachecondition
   */
  def conditional(eTag: EntityTag, lastModified: HttpDate): Directive0 = conditional(Some(eTag), Some(lastModified))

  /**
   * @group cachecondition
   */
  def conditional(eTag: Option[EntityTag], lastModified: Option[HttpDate]): Directive0 = {
    def addResponseHeaders: Directive0 = mapResponse(withDefaultHeaders(_, eTag, lastModified))
    def complete304: Route = addResponseHeaders(complete(Status.NotModified))
    def complete412: Route = complete(Status.PreconditionFailed)

    extractRequest.flatMap { request =>
      mapInnerRoute { route =>
        val headers = request.headers
        // a `*` line next to a line of tags is not valid; both headers then take the reading that refuses more writes
        val ifMatch = tagsOfAllLines(headers)(_.get[`If-Match`].map(_.tags))(_ |+| _)
        val ifNoneMatch =
          tagsOfAllLines(headers)(_.get[`If-None-Match`].map(_.tags))((a, b) => (a, b).mapN(_ concatNel _))
        // RFC 10008, sections 2.6 and 2.8: a conditional or range QUERY is evaluated like a GET
        def isGetOrQuery = request.method == Method.GET || request.method == MethodDirectives.QUERY
        def isGetHeadOrQuery = isGetOrQuery || request.method == Method.HEAD
        def unmodified(since: HttpDate): Boolean = lastModified.exists(lm => lm <= since && since <= now())
        def innerRouteWithRangeHeaderFilteredOut: Route = (mapRequest(_.removeHeader[Range]) & addResponseHeaders)(
          route)

        def step1: Route = ifMatch match {
          case Some(tags) if eTag.isDefined =>
            if (matchesRange(eTag.get, tags, weakComparison = false)) step3 else complete412
          case _ => step2
        }
        def step2: Route = headers.get[`If-Unmodified-Since`] match {
          case Some(`If-Unmodified-Since`(ius)) if lastModified.exists(_ > ius) => complete412
          case _                                                                => step3
        }
        def step3: Route = ifNoneMatch match {
          case Some(tags) if eTag.isDefined =>
            if (!matchesRange(eTag.get, tags, weakComparison = true)) step5
            else if (isGetHeadOrQuery) complete304
            else complete412
          // `*` matches any representation, and the date shows that there is one
          case Some(None) if lastModified.isDefined => if (isGetHeadOrQuery) complete304 else complete412
          // without an ETag no listed tag can match, but the header still takes precedence over If-Modified-Since
          case Some(_) => step5
          case None    => step4
        }
        def step4: Route =
          if (isGetHeadOrQuery) headers.get[`If-Modified-Since`] match {
            case Some(`If-Modified-Since`(ims)) if lastModified.isDefined && unmodified(ims) => complete304
            case _                                                                           => step5
          }
          else step5
        def step5: Route =
          if (isGetOrQuery && headers.get[Range].isDefined) headers.get[`If-Range`] match {
            case Some(`If-Range`.ETag(tag)) if eTag.isDefined && !matches(eTag.get, tag, weakComparison = false) =>
              innerRouteWithRangeHeaderFilteredOut
            // the date has to be the same one (RFC 9110, section 13.1.5)
            case Some(`If-Range`.LastModified(date))
                if lastModified.isDefined && !(lastModified.contains(date) && unmodified(date)) =>
              innerRouteWithRangeHeaderFilteredOut
            case _ => step6
          }
          else step6
        def step6: Route =
          if (request.method == Method.PUT) mapResponse { response =>
            // the validators describe the representation before the write (RFC 9110, section 9.3.4)
            if (response.status.responseClass == Status.Successful) response
            else withDefaultHeaders(response, eTag, lastModified)
          }(route)
          else addResponseHeaders(route)

        request.method match {
          case Method.OPTIONS | Method.TRACE | Method.CONNECT => step6 // RFC 9110, section 13.2.1
          case _                                              => step1
        }
      }
    }
  }
}

object CacheConditionDirectives extends CacheConditionDirectives {
  private def now(): HttpDate = HttpDate.unsafeFromEpochSecond(System.currentTimeMillis() / 1000)

  /**
   * The tags of all lines of an `If-Match` or `If-None-Match` header, which http4s reads only the first line of. `None`
   * tags stand for `*`.
   */
  private def tagsOfAllLines(headers: Headers)(tags: Headers => Option[Option[NonEmptyList[EntityTag]]])(
      combine: (Option[NonEmptyList[EntityTag]], Option[NonEmptyList[EntityTag]]) => Option[NonEmptyList[EntityTag]])
      : Option[Option[NonEmptyList[EntityTag]]] =
    headers.headers.flatMap(line => tags(Headers(line))).reduceOption(combine)

  private def withDefaultHeaders(response: Response[IO], eTag: Option[EntityTag],
      lastModified: Option[HttpDate]): Response[IO] = {
    val withETag =
      eTag.filter(_ => response.headers.get[ETag].isEmpty).fold(response)(tag => response.putHeaders(ETag(tag)))
    lastModified.filter(_ => withETag.headers.get[`Last-Modified`].isEmpty)
      .fold(withETag)(date => withETag.putHeaders(`Last-Modified`(date)))
  }

  private def matches(a: EntityTag, b: EntityTag, weakComparison: Boolean): Boolean =
    if (weakComparison) a.tag == b.tag
    else a.tag == b.tag && a.weakness == EntityTag.Strong && b.weakness == EntityTag.Strong

  /** `None` tags stand for `*`, which matches any entity tag. */
  private def matchesRange(tag: EntityTag, tags: Option[NonEmptyList[EntityTag]], weakComparison: Boolean): Boolean =
    tags.fold(true)(_.exists(matches(tag, _, weakComparison)))
}
