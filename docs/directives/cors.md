---
id: directives-cors
title: CORS Directives
sidebar_position: 27
---

# CORS Directives

A browser doesn't let a page read a response from another origin (scheme, host and port) unless the server allows it with the headers of the [CORS protocol](https://fetch.spec.whatwg.org/#http-cors-protocol). For requests other than simple ones, such as a `PUT` or one with a JSON body, the browser first asks for permission with a pre-flight `OPTIONS` request.

## cors

Answers pre-flight requests and adds the CORS headers to the responses of the inner route. `cors()` lets the pages of any origin use the route, but without credentials such as cookies. To choose who may do what, pass `CorsSettings`:

```scala
import org.http4s.{ Method, Uri }
import org.http4s.headers.Origin
import pl.iterators.stir.server._
import pl.iterators.stir.server.Directives._

val app = Origin.Host(Uri.Scheme.https, Uri.RegName("app.example.com"))

val settings = CorsSettings.default
  .withAllowedOrigins(HttpOriginMatcher(app))
  .withAllowedMethods(Seq(Method.GET, Method.PUT))
  .withAllowCredentials(true)

val route: Route =
  cors(settings) {
    Route.seal {
      path("items") {
        get {
          complete("the items")
        } ~
        put {
          complete("saved")
        }
      }
    }
  }
// A page of https://app.example.com can read the 200 of /items and the 404 of /nope.
// A request from https://evil.com gets a 400 when the outer route is sealed.
```

| Request | What happens |
|---|---|
| Pre-flight: `OPTIONS` with `Origin` and `Access-Control-Request-Method` | Answered with an empty 200 that lists what is allowed. The inner route doesn't run. |
| Any other request with `Origin` | Runs the inner route. CORS headers that the inner route set are replaced. |
| A request without a valid `Origin` | Runs the inner route and gets no CORS headers, or is rejected with `allowGenericHttpRequests = false`. |
| A request the settings don't allow | Rejected with a `CorsRejection`. The inner route doesn't run. |

Four things to keep in mind when placing the directive:

- Put it outside `get`, `post` and the other method directives. They reject the `OPTIONS` pre-flight request before `cors` sees it.
- Only the responses of the inner route get the headers. Without `Route.seal` (or `handleRejections` and `handleExceptions`) inside `cors`, a page can't read the status or the body of a 404 or a 500.
- Browsers also send `Origin` with a `POST`, `PUT`, `PATCH` or `DELETE` to the page's own origin. If the application serves pages that call the route, add its own origin to the allowed ones.
- Don't nest `cors`. The outer one answers every pre-flight request and replaces the headers of the inner one. For different settings per path, put them next to each other.

### Settings

| Setting | Default | Meaning |
|---|---|---|
| `allowedOrigins` | `HttpOriginMatcher.*` | The origins a request may come from. |
| `allowCredentials` | `false` | Whether a page may read the response to a request with cookies, HTTP authentication or client certificates, and send such a request if it needs a pre-flight. |
| `allowedMethods` | `GET`, `POST`, `HEAD`, `OPTIONS` | The methods a pre-flight request may ask for. |
| `allowedHeaders` | `HttpHeaderRange.*` | The request headers a pre-flight request may ask for, for example `HttpHeaderRange(ci"Content-Type", ci"X-Token")`. |
| `exposedHeaders` | none | The response headers a page may read besides the [safelisted ones](https://fetch.spec.whatwg.org/#cors-safelisted-response-header-name). |
| `maxAge` | 30 minutes | How long a browser may cache the pre-flight response. `None` leaves it to the browser. |
| `allowGenericHttpRequests` | `true` | Whether requests that are not CORS requests reach the inner route. |

`CorsSettings.default` holds the defaults, and each setting has a `with...` method that returns a changed copy.

### Allowed origins

`HttpOriginMatcher(origins...)` allows the given origins. A host name that starts with `*.` allows every sub-domain, but not the domain itself. The scheme and the port always have to be the same. `HttpOriginMatcher.strict(origins...)` gives `*.` no special meaning. For other rules write the function yourself:

```scala
val anyLocalPort: HttpOriginMatcher =
  origin => origin.scheme == Uri.Scheme.http && origin.host == Uri.RegName("localhost")
```

The `null` origin, which sandboxed frames and local files send, is only allowed by `HttpOriginMatcher.*`.

:::warning
Don't combine `withAllowCredentials(true)` with `HttpOriginMatcher.*`. The response then repeats whatever origin asked, so every website a user visits can read what that user can.
:::

### Caching

Every response of the inner route gets `Vary: Origin`, including the ones to requests without an `Origin`, because the CORS headers depend on it. The header is not added when the response already varies by `Origin` or `*`.

### Rejections

A request that isn't allowed is rejected with a `CorsRejection` for each cause: `Malformed`, `InvalidOrigin`, `InvalidMethod` or `InvalidHeaders`. The default rejection handler answers `400 Bad Request` and names the causes. `route.toHttpRoutes` passes a rejected request on to the next http4s routes, so seal the route if they must not get it. To answer differently, handle the rejection outside `cors`:

```scala
import org.http4s.Status

val corsHandler = RejectionHandler.newBuilder()
  .handleAll[CorsRejection] { rejections =>
    complete(Status.Forbidden, rejections.map(_.cause.description).mkString(", "))
  }
  .result()

val route: Route = handleRejections(corsHandler) {
  cors(settings) {
    complete("the items")
  }
}
```

### http4s' CORS middleware

http4s has a [CORS middleware](https://http4s.org/v0.23/docs/cors.html) that wraps a whole `HttpApp` or `HttpRoutes`, so it also works on `route.toHttpApp`. The main difference is a request from an origin that isn't allowed: the middleware runs the route and leaves out the CORS headers, while `cors` rejects the request first. Use `cors` for a part of the route tree or for different settings per path, and the middleware when stir routes are served together with other http4s routes. Don't use both for the same route.
