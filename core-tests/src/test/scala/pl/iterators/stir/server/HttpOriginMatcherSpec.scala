package pl.iterators.stir.server

import org.http4s.Uri
import org.http4s.headers.Origin
import org.scalatest.Inspectors
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** Pekko's `HttpOriginMatcherSpec`, on http4s' `Origin.Host`. */
class HttpOriginMatcherSpec extends AnyWordSpec with Matchers with Inspectors {
  private def host(origin: String): Origin.Host = Origin.parse(origin) match {
    case Right(Origin.HostList(hosts)) if hosts.tail.isEmpty => hosts.head
    case other                                               => fail(s"$origin is not one origin: $other")
  }

  "The `*` matcher" should {
    "match any origin" in {
      val origins = Seq(
        "http://localhost",
        "http://192.168.1.1",
        "http://test.com",
        "http://test.com:8080",
        "https://test.com",
        "https://test.com:4433").map(host)

      forAll(origins) { o => HttpOriginMatcher.*.matches(o) shouldBe true }
    }

    "be printed as `*`" in {
      HttpOriginMatcher.*.toString shouldBe "*"
    }
  }

  "The strict() method" should {
    "build a strict matcher, comparing exactly the origins" in {
      val positives = Seq(
        "http://localhost",
        "http://test.com",
        "https://test.ch:12345",
        "https://*.test.uk.co").map(host)

      val negatives = Seq(
        "http://localhost:80",
        "https://localhost",
        "http://test.com:8080",
        "https://test.ch",
        "https://abc.test.uk.co").map(host)

      val matcher = HttpOriginMatcher.strict(positives: _*)

      forAll(positives) { o => matcher.matches(o) shouldBe true }
      forAll(negatives) { o => matcher.matches(o) shouldBe false }
    }

    "build a matcher with a toString() method that is a valid range" in {
      HttpOriginMatcher.strict(host("http://test.com"), host("https://test.ch:12345")).toString shouldBe
      "http://test.com https://test.ch:12345"
    }
  }

  "The apply() method" should {
    "build a matcher accepting sub-domains with wildcards" in {
      val matcher = HttpOriginMatcher(
        Seq(
          "http://test.com",
          "https://test.ch:12345",
          "https://*.test.uk.co",
          "http://*.abc.com:8080",
          "http://*abc.com", // must start with `*.`
          "http://abc.*.middle.com" // the wildcard can't be in the middle
        ).map(host): _*)

      val positives = Seq(
        "http://test.com",
        "https://test.ch:12345",
        "https://sub.test.uk.co",
        "https://sub1.sub2.test.uk.co",
        "http://sub.abc.com:8080").map(host)

      val negatives = Seq(
        "http://test.com:8080",
        "http://sub.test.uk.co", // must compare the scheme
        "http://sub.abc.com", // must compare the port
        "http://abc.test.com", // no wildcard
        "https://test.uk.co", // the domain itself is not a sub-domain
        "https://.test.uk.co",
        "https://eviltest.uk.co", // the suffix starts at a dot
        "https://sub.test.uk.co.evil.com",
        "http://subabc.com",
        "http://abc.sub.middle.com",
        "http://abc.middle.com").map(host)

      forAll(positives) { o => matcher.matches(o) shouldBe true }
      forAll(negatives) { o => matcher.matches(o) shouldBe false }
    }

    "ignore the case of host names" in {
      val matcher = HttpOriginMatcher(host("https://Test.com"), host("https://*.Example.com"))
      matcher.matches(host("https://test.COM")) shouldBe true
      matcher.matches(host("https://API.example.COM")) shouldBe true
    }

    "match an IP address that is given as a name" in {
      Seq("127.0.0.1" -> "http://127.0.0.1", "[::1]" -> "http://[::1]", "[0:0::1]" -> "http://[::1]").foreach {
        case (name, origin) =>
          withClue(name) {
            val allowed = Origin.Host(Uri.Scheme.http, Uri.RegName(name))
            HttpOriginMatcher(allowed).matches(host(origin)) shouldBe true
            HttpOriginMatcher.strict(allowed).matches(host(origin)) shouldBe true
          }
      }
    }

    "not match a wildcard against an IP address" in {
      val matcher = HttpOriginMatcher(Origin.Host(Uri.Scheme.http, Uri.RegName("*.0.0.1")))
      matcher.matches(host("http://127.0.0.1")) shouldBe false
    }

    "build a matcher with a toString() method that is a valid range" in {
      HttpOriginMatcher(host("http://test.com"), host("https://*.test.ch:12345")).toString shouldBe
      "http://test.com https://*.test.ch:12345"
    }
  }
}
