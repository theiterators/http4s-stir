package pl.iterators.stir.server

import org.typelevel.ci.CIString

/** The request headers the `cors` directive allows. */
sealed abstract class HttpHeaderRange {
  def matches(header: CIString): Boolean

  /** A range that matches the headers of both ranges. */
  def ++(other: HttpHeaderRange): HttpHeaderRange
}

object HttpHeaderRange {

  /** Matches every header. */
  case object `*` extends HttpHeaderRange {
    def matches(header: CIString): Boolean = true
    def ++(other: HttpHeaderRange): HttpHeaderRange = this
  }

  /** Matches the given headers. */
  final case class Default(headers: Seq[CIString]) extends HttpHeaderRange {
    def matches(header: CIString): Boolean = headers.contains(header)
    def ++(other: HttpHeaderRange): HttpHeaderRange = other match {
      case `*`            => `*`
      case Default(added) => Default(headers ++ added)
    }
  }

  def apply(headers: CIString*): HttpHeaderRange = Default(headers.toList)
}
