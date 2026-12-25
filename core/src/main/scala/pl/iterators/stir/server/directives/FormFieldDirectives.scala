package pl.iterators.stir.server.directives

import cats.effect.IO
import cats.implicits._
import org.http4s.{
  Charset,
  DecodeResult,
  EntityDecoder,
  Media,
  MediaRange,
  MediaType,
  MediaTypeMismatch,
  MediaTypeMissing,
  Status,
  Uri,
  UrlForm
}
import pl.iterators.stir.common._
import pl.iterators.stir.impl.util._
import pl.iterators.stir.server._
import pl.iterators.stir.server.directives.MarshallingDirectives._
import pl.iterators.stir.unmarshalling.Unmarshaller

import scala.annotation.{ tailrec, unused }
import scala.collection.immutable
import scala.concurrent.duration._
import scala.util.{ Failure, Success }

trait FormFieldDirectives extends FormFieldDirectivesInstances with ToNameReceptacleEnhancements {
  import FormFieldDirectives._

  /**
   * Extracts HTTP form fields from the request as a ``Map[String, String]``.
   *
   * @group form
   */
  def formFieldMap: Directive1[Map[String, String]] = _formFieldMap

  /**
   * Extracts HTTP form fields from the request as a ``Map[String, List[String]]``.
   *
   * @group form
   */
  def formFieldMultiMap: Directive1[Map[String, List[String]]] = _formFieldMultiMap

  /**
   * Extracts HTTP form fields from the request as a ``Seq[(String, String)]``.
   *
   * @group form
   */
  def formFieldSeq: Directive1[immutable.Seq[(String, String)]] = _formFieldSeq
}

object FormFieldDirectives {

  /** How long a field directive waits for the form body before failing the request with 408 (10 s, as Pekko). */
  private[stir] val StrictFormTimeout: FiniteDuration = 10.seconds

  // a body that fails while it is buffered is a MalformedRequestContentRejection, as Pekko's formFieldSeq rejects
  // every failure of its form unmarshaller; the timeout (408) and a body over the limit (413) still fail the request:
  // an alternative re-reading a partly consumed network body would wait for bytes that never come
  private val _formFieldSeq: Directive1[Seq[(String, String)]] =
    bufferedForm.tflatMap(_ => entity(formFieldsDecoder)).map(fields => fields: Seq[(String, String)])

  private def bufferedForm: Directive0 =
    Directive { inner => ctx =>
      BasicDirectives.strictRequest(ctx, StrictFormTimeout, BasicDirectives.DefaultMaxToStrictBytes).attempt.flatMap {
        case Right(strict)                                                         => inner(())(ctx.copy(request = strict))
        case Left(e: IllegalRequestException) if e.status == Status.RequestTimeout => IO.raiseError(e)
        case Left(e: EntityStreamSizeException)                                    => IO.raiseError(e)
        case Left(e)                                                               => ctx.reject(MalformedRequestContentRejection(e.getMessage.nullAsEmpty, e))
      }
    }
  private val _formFieldMap: Directive1[Map[String, String]] = _formFieldSeq.map(toMap)

  private val _formFieldMultiMap: Directive1[Map[String, List[String]]] = {
    @tailrec def append(
        map: Map[String, List[String]],
        fields: immutable.Seq[(String, String)]): Map[String, List[String]] = {
      if (fields.isEmpty) {
        map
      } else {
        val (key, value) = fields.head
        append(map.updated(key, value :: map.getOrElse(key, Nil)), fields.tail)
      }
    }

    _formFieldSeq.map { seq =>
      append(immutable.TreeMap.empty, seq)
    }
  }

  private def toMap(seq: Seq[(String, String)]): Map[String, String] = immutable.TreeMap(seq: _*)

  /**
   * Decodes the fields of either an `application/x-www-form-urlencoded` body or the text parts of a
   * `multipart/form-data` body (parts with a `filename` are files, not fields; see the upload directives), in the
   * order of the body, as Pekko's `StrictForm.fields`. Fields without a name are dropped, as Pekko drops them.
   */
  private[stir] lazy val formFieldsDecoder: EntityDecoder[IO, Vector[(String, String)]] =
    new EntityDecoder[IO, Vector[(String, String)]] {
      private val urlEncoded = urlEncodedFieldsDecoder
      private val multipart = multipartFieldsDecoder

      val consumes: Set[MediaRange] = urlEncoded.consumes ++ multipart.consumes

      def decode(media: Media[IO], strict: Boolean): DecodeResult[IO, Vector[(String, String)]] =
        if (media.contentType.exists(ct => multipart.matchesMediaType(ct.mediaType))) multipart.decode(media, strict)
        else
          urlEncoded.decode(media, strict).leftMap {
            case MediaTypeMismatch(actual, _) => MediaTypeMismatch(actual, consumes)
            case MediaTypeMissing(_)          => MediaTypeMissing(consumes)
            case other                        => other
          }
    }

  /** The fields as a `UrlForm`, for the single-field directives. */
  private[stir] lazy val formDecoder: EntityDecoder[IO, UrlForm] = formFieldsDecoder.map(fields => UrlForm(fields: _*))

  /** Url-encoded fields in wire order, decoded with the body's charset (`+` is a space); `name` alone is `name=`. */
  private def urlEncodedFieldsDecoder: EntityDecoder[IO, Vector[(String, String)]] =
    EntityDecoder.decodeBy(MediaType.application.`x-www-form-urlencoded`) { media =>
      DecodeResult.success(EntityDecoder.decodeText(media).map(body =>
        parseUrlEncoded(body, media.charset.getOrElse(Charset.`UTF-8`))))
    }

  private[stir] def parseUrlEncoded(body: String, charset: Charset): Vector[(String, String)] = {
    def decode(encoded: String): String = Uri.decode(encoded, charset.nioCharset, plusIsSpace = true)
    body.split('&').iterator.filter(_.nonEmpty).map { segment =>
      segment.indexOf('=') match {
        case -1    => decode(segment) -> ""
        case index => decode(segment.substring(0, index)) -> decode(segment.substring(index + 1))
      }
    }.filter(_._1.nonEmpty).toVector
  }

  private def multipartFieldsDecoder: EntityDecoder[IO, Vector[(String, String)]] =
    FileUploadDirectives.inMemoryMultipartDecoder.flatMapR { multipart =>
      val fields = multipart.parts.filter(part => part.filename.isEmpty && part.name.exists(_.nonEmpty)).toVector
      DecodeResult.success(fields.traverse(part => part.bodyText.compile.string.map(part.name.getOrElse("") -> _)))
    }

  trait FieldSpec {
    type Out

    def get: Directive1[Out]
  }

  object FieldSpec {
    type Aux[T] = FieldSpec { type Out = T }

    def apply[T](directive: Directive1[T]): FieldSpec.Aux[T] = new FieldSpec {
      type Out = T

      def get: Directive1[T] = BasicDirectives.toStrictEntity(StrictFormTimeout).tflatMap(_ => directive)
    }

    import Impl._

    type FSFFU[T] = Unmarshaller[String, T]
    type FSFFOU[T] = Unmarshaller[Option[String], T]

    implicit def forString(fieldName: String): FieldSpec.Aux[String] = forName(fieldName, stringFromStrictForm)

    implicit def forSymbol(symbol: Symbol): FieldSpec.Aux[String] = forName(symbol.name, stringFromStrictForm)

    implicit def forNR[T](r: NameReceptacle[T])(implicit fu: FSFFU[T]): FieldSpec.Aux[T] = forName(r.name, fu)

    implicit def forNUR[T](r: NameUnmarshallerReceptacle[T]): FieldSpec.Aux[T] = forName(r.name, r.um)

    implicit def forNOR[T](r: NameOptionReceptacle[T])(implicit fu: FSFFOU[T]): FieldSpec.Aux[Option[T]] =
      forName(r.name, fu)

    implicit def forNDR[T](r: NameDefaultReceptacle[T])(implicit fu: FSFFOU[T]): FieldSpec.Aux[T] =
      forName(r.name, fu.withDefaultValue(r.default))

    implicit def forNOUR[T](r: NameOptionUnmarshallerReceptacle[T]): FieldSpec.Aux[Option[T]] =
      forName(r.name, r.um: FSFFOU[T])

    implicit def forNDUR[T](r: NameDefaultUnmarshallerReceptacle[T]): FieldSpec.Aux[T] =
      forName(r.name, r.um.withDefaultValue(r.default))

    //////////////////// required formField support ////////////////////

    implicit def forRVR[T](r: RequiredValueReceptacle[T])(implicit fu: FSFFU[T]): FieldSpec.Aux[Unit] =
      forNameRequired(r.name, fu, r.requiredValue)

    implicit def forRVDR[T](r: RequiredValueUnmarshallerReceptacle[T]): FieldSpec.Aux[Unit] =
      forNameRequired(r.name, r.um, r.requiredValue)

    //////////////////// repeated formField support ////////////////////

    implicit def forRepVR[T](r: RepeatedValueReceptacle[T])(implicit fu: FSFFU[T]): FieldSpec.Aux[Iterable[T]] =
      forNameRepeated(r.name, fu)

    implicit def forRepVDR[T](r: RepeatedValueUnmarshallerReceptacle[T]): FieldSpec.Aux[Iterable[T]] =
      forNameRepeated(r.name, r.um)

    private def forName[T](name: String, fu: FSFFOU[T]): FieldSpec.Aux[T] = FieldSpec(filter(name, fu))

    private def forNameRequired[T](name: String, fsu: FSFFOU[T], requiredValue: T): FieldSpec.Aux[Unit] =
      FieldSpec(requiredFilter(name, fsu, requiredValue).tmap(_ => Tuple1(())))

    private def forNameRepeated[T](name: String, fsu: FSFFU[T]): FieldSpec.Aux[Iterable[T]] =
      FieldSpec(repeatedFilter(name, fsu))
  }

  private[stir] object Impl {

    import BasicDirectives._
    import IODirectives._
    import RouteDirectives._

    type FSFFU[T] = Unmarshaller[String, T]
    type SFU = EntityDecoder[IO, UrlForm]
    type FSFFOU[T] = Unmarshaller[Option[String], T]

    protected def handleFieldResult[T](fieldName: String, result: IO[T]): Directive1[T] = onComplete(result).flatMap {
      case Success(x)                               => provide(x)
      case Failure(Unmarshaller.NoContentException) => reject(MissingFormFieldRejection(fieldName))
      case Failure(x: MediaTypeMismatch)            => reject(MarshallingDirectives.rejectionFor(x))
      case Failure(x: MediaTypeMissing)             => reject(MarshallingDirectives.rejectionFor(x))
      case Failure(x)                               => reject(MalformedFormFieldRejection(fieldName, x.getMessage.nullAsEmpty, Option(x.getCause)))
    }

    private def strictFormUnmarshaller(@unused ctx: RequestContext): SFU = formDecoder

    val stringFromStrictForm: FSFFU[String] = Unmarshaller.identityUnmarshaller

    def fieldOfForm[T](fieldName: String, fu: Unmarshaller[Option[String], T]): RequestContext => IO[T] = { ctx =>
      strictFormUnmarshaller(ctx).decode(ctx.request, strict = ctx.request.contentType.isDefined).foldF(
        x => IO.raiseError(x),
        form => fu(form.getFirst(fieldName)))
    }

    def filter[T](fieldName: String, fu: FSFFOU[T]): Directive1[T] =
      extract(fieldOfForm(fieldName, fu)).flatMap(r => handleFieldResult(fieldName, r))

    def repeatedFilter[T](fieldName: String, fu: FSFFU[T]): Directive1[Iterable[T]] =
      extract { ctx =>
        strictFormUnmarshaller(ctx).decode(ctx.request, strict = ctx.request.contentType.isDefined).foldF(
          x => IO.raiseError(x),
          form => form.get(fieldName).toList.map(fu.apply).parSequence)
      }.flatMap { result =>
        handleFieldResult(fieldName, result)
      }

    def requiredFilter[T](fieldName: String, fu: Unmarshaller[Option[String], T], requiredValue: Any): Directive0 =
      extract(fieldOfForm(fieldName, fu)).flatMap {
        onComplete(_).flatMap {
          case Success(value) if value == requiredValue => pass
          case _                                        => reject
        }
      }
  }
}
