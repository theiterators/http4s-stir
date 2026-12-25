package pl.iterators.stir.server.directives

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import fs2.Stream
import org.http4s.{ MediaType, ServerSentEvent }
import org.http4s.ServerSentEvent.EventId
import pl.iterators.stir.server._

class ServerSentEventsSpec extends RoutingSpec {
  override implicit def runtime: IORuntime = IORuntime.global

  private def events(events: ServerSentEvent*): Route = complete(Stream.emits(events).covary[IO])

  "completing with a stream of server-sent events" should {
    "send them as text/event-stream" in {
      Get() ~> events(ServerSentEvent(Some("a")), ServerSentEvent(Some("b"), eventType = Some("update"))) ~> check {
        mediaType shouldEqual MediaType.`text/event-stream`
        responseAs[String] shouldEqual "data: a\n\ndata: b\nevent: update\n\n"
      }
    }
    "not let a line break in the data start another field or event" in {
      Seq("\n", "\r\n", "\r").foreach { lineBreak =>
        withClue(lineBreak.map(_.toInt)) {
          val text = Seq("hi", "event: admin", "", "data: forged").mkString(lineBreak)
          Get() ~> events(ServerSentEvent(Some(text))) ~> check {
            responseAs[String] shouldEqual "data: hi\ndata: event: admin\ndata: \ndata: data: forged\n\n"
          }
        }
      }
    }
    "fail the response for a line break in the event type or the id, or a NUL in the id" in {
      Seq(
        ServerSentEvent(Some("a"), eventType = Some("x\ndata: forged")),
        ServerSentEvent(Some("a"), id = Some(EventId("1\ndata: forged"))),
        ServerSentEvent(Some("a"), id = Some(EventId("1\u0000")))).foreach { event =>
        withClue(event) {
          Get() ~> events(event) ~> check { an[IllegalArgumentException] should be thrownBy responseAs[String] }
        }
      }
    }
  }
}
