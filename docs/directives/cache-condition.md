---
id: directives-cache-condition
title: Cache Condition Directives
sidebar_position: 22
---

# Cache Condition Directives

## conditional

Wraps the inner route with support for conditional requests as defined by
[RFC 9110](https://www.rfc-editor.org/rfc/rfc9110.html#section-13). Given the resource's `EntityTag` and/or
`Last-Modified` date, the directive evaluates `If-Match`, `If-Unmodified-Since`, `If-None-Match`, `If-Modified-Since`
and `If-Range` and answers `304 Not Modified` or `412 Precondition Failed` without running the inner route when the
preconditions say so. The `ETag` and `Last-Modified` headers are added to every response except a 412, unless the
inner route set them. A successful response to a `PUT` does not get them either: they describe the resource before the
write, so let the inner route set the new ones. The preconditions of `OPTIONS`, `TRACE` and `CONNECT` requests are
ignored. A `QUERY` request is evaluated like a `GET`, as
[RFC 10008](https://www.rfc-editor.org/rfc/rfc10008.html#section-2.6) defines.

```scala
import org.http4s.{ EntityTag, HttpDate }

val tag = EntityTag("v42")
val modified = HttpDate.unsafeFromEpochSecond(1700000000L)

val route: Route = path("resource") {
  conditional(tag, modified) {
    complete("the resource")
  }
}
```

Three overloads exist: `conditional(eTag)`, `conditional(lastModified)` and
`conditional(eTag: Option[EntityTag], lastModified: Option[HttpDate])`. Entity tags are compared strongly for
`If-Match` and `If-Range` and weakly for `If-None-Match`, as the RFC requires. The date of an `If-Range` has to be
exactly `lastModified`. With only a date, `If-None-Match: *` matches, so a `PUT` that must not replace an existing
resource gets a `412`, but `If-Match` is ignored, as in Pekko: give the directive an entity tag to protect a resource
from lost updates with it.
