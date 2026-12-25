package pl.iterators.stir.server

import org.scalatest.Inspectors
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.typelevel.ci._

/** Pekko's `HttpHeaderRangeSpec`, on http4s' case-insensitive header names. */
class HttpHeaderRangeSpec extends AnyWordSpec with Matchers with Inspectors {
  "The `*` range" should {
    "match any header" in {
      forAll(Seq(ci"Content-Type", ci"Accept", ci"x-any-random-header-name")) { h =>
        HttpHeaderRange.*.matches(h) shouldBe true
      }
    }

    "be printed as `*`" in {
      HttpHeaderRange.*.toString shouldBe "*"
    }
  }

  "The default range" should {
    val range = HttpHeaderRange(ci"Content-Type", ci"Accept")

    "match headers ignoring case" in {
      forAll(Seq(ci"Content-Type", ci"conTent-tyPe", ci"Accept", ci"aCcepT")) { h => range.matches(h) shouldBe true }
    }

    "not match other headers" in {
      forAll(Seq(ci"Content-Type2", ci"Content-Typ", ci"x-any-random-header-name")) { h =>
        range.matches(h) shouldBe false
      }
    }
  }

  "Concatenation of ranges" should {
    "match both ranges" in {
      val combined = HttpHeaderRange(ci"Content-Type") ++ HttpHeaderRange(ci"Accept")
      forAll(Seq(ci"Content-Type", ci"Accept")) { h => combined.matches(h) shouldBe true }
      combined.matches(ci"x-any-random-header-name") shouldBe false
    }

    "combine with the `*` range" in {
      val range = HttpHeaderRange(ci"Content-Type")
      (range ++ HttpHeaderRange.*) shouldBe HttpHeaderRange.*
      (HttpHeaderRange.* ++ range) shouldBe HttpHeaderRange.*
    }
  }
}
