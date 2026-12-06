// Outside Iris's package, so that streams are derived as for a user.
package com.alecdorrington.example

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import com.alecdorrington.iris.*
import com.alecdorrington.iris.agent.*
import com.alecdorrington.iris.anthropic.*
import com.alecdorrington.iris.api.*
import com.alecdorrington.iris.prompt.*
import com.alecdorrington.iris.query.*
import fs2.Stream
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import scala.concurrent.Future
import scala.concurrent.duration.DurationInt
import sttp.client4.impl.cats.CatsMonadAsyncError
import sttp.client4.testing.{BackendStub, ResponseStub}

final case class Word(text: String, gloss: Option[String] = None)

final case class Page(title: String, words: Stream[IO, Word])

final case class Card
  (
    title: String,
    note: Option[String] = None,
    words: Stream[IO, Word],
    count: Int = 0,
  )

final case class Verse
  (
    heading: String,
    lines: Stream[IO, String],
  )

final case class Two
  (
    first: Stream[IO, Int],
    second: Stream[IO, Int],
  )

final case class Limb(name: String, limbs: Stream[IO, Limb])

/** A stream under a name of its own, as a host may wrap one. */
final case class Words(stream: Stream[IO, Word])

object Words:

  given Schema[Words] = Schema[Stream[IO, Word]].imap(Words(_))(_.stream)

final case class Lookup(word: String)

sealed trait Listing

final case class Listed(items: Stream[IO, Int]) extends Listing

final case class Refused(why: String) extends Listing

class LiveValueSuite extends FunSuite:

  /** A reply written `size` characters at a time, ending as said. */
  private def written
    (
      text: String,
      size: Int = 1,
      stop: StopReason = StopReason.Completed,
    )
    : Stream[IO, PromptEvent] = part(text, size) ++ Stream.emit(ended(stop))

  /** Part of a reply, written `size` characters at a time. */
  private def part(text: String, size: Int): Stream[IO, PromptEvent] = Stream
    .emits(text.grouped(size).map(wrote).toList)

  /** More of a reply's text. */
  private def wrote(fragment: String): PromptEvent =
    PromptEvent.Written(PromptEvent.Part.Text, fragment)

  /** A tool the model asks to have run, as its call arrives whole. */
  private def called(call: MessagePart.ToolCall): PromptEvent = PromptEvent
    .Written(
      PromptEvent.Part.Call(call.id, call.tool, call.signature),
      call.arguments,
    )

  /**
    * The end of a reply, stopping as said, of which a scripted service fills in
    * the text and calls before it.
    */
  private def ended(stop: StopReason, usage: Usage = Usage()): PromptEvent =
    PromptEvent.Ended(PromptResponse("", stop, usage))

  /** A reply's events, its end holding all before it, as a service gives it. */
  private def gathered
    (events: Stream[IO, PromptEvent])
    : Stream[IO, PromptEvent] = events
    .mapAccumulate(PromptResponse("")):
      case (so, event @ PromptEvent.Written(PromptEvent.Part.Text, text)) =>
        (so.copy(text = so.text + text), event)
      case (
          so,
          event @ PromptEvent.Written(
            PromptEvent.Part.Call(id, tool, signature),
            arguments,
          ),
        ) => (
          so.copy(toolCalls =
            so.toolCalls :+ MessagePart.ToolCall(id, tool, arguments, signature),
          ),
          event,
        )
      case (so, PromptEvent.Ended(end)) =>
        val whole = so.copy(
          stopReason = end.stopReason,
          usage = end.usage,
          cost = end.cost,
        )
        (whole, PromptEvent.Ended(whole))
    .map(_._2)

  /**
    * A prompt service streaming each reply in turn, keeping each conversation
    * it was sent. A type holding no stream is sent whole: the next reply,
    * gathered.
    */
  private def streamer
    (replies: Stream[IO, PromptEvent]*)
    : IO[(PromptService[IO], IO[List[Conversation]])] = (
    Ref.of[IO, List[Stream[IO, PromptEvent]]](replies.toList),
    Ref.of[IO, List[Conversation]](Nil),
  ).mapN((left, sent) =>
    val scripted: PromptService[IO] = request =>
      Stream
        .eval(
          sent.update(_ :+ sending(request)) *>
            left.modify(all => (all.tail, all.head)),
        )
        .flatten
        .through(gathered)
    (scripted, sent.get),
  )

  /**
    * The conversation a provider is sent, closed with a breakpoint where the
    * request caches it all, as a prompt service closes it.
    */
  private def sending(request: PromptRequest): Conversation =
    val messages = request.conversation.messages
    if !request.cacheAll then request.conversation
    else
      request
        .conversation
        .copy(messages =
          messages.init :+
            (messages.last match
              case Message.User(parts) =>
                Message.User(parts :+ MessagePart.CacheBreakpoint)
              case Message.Model(parts) =>
                Message.Model(parts :+ MessagePart.CacheBreakpoint)
              case Message.Tool(parts) =>
                Message.Tool(parts :+ MessagePart.CacheBreakpoint)),
        )

  /** Runs a test's effect, giving up on one that waits for good. */
  private def run[A](effect: IO[A]): Future[A] = effect
    .timeout(10.seconds)
    .unsafeToFuture()

  private def word(text: String): Json =
    Json.obj("text" -> Json.fromString(text))

  /** A stream's handle, as the model writes it in the stream's place. */
  private def handle(name: String): Json = Json.fromString(s"$$$name")

  private def page(title: String, words: String): Json = Json.obj(
    "title" -> Json.fromString(title),
    "words" -> handle(words),
  )

  /** A call giving a stream its next elements. */
  private def emits(stream: String, elements: Json*): PromptEvent =
    called(MessagePart.ToolCall(
      s"emit-$stream-${ elements.map(_.noSpaces).mkString }",
      "emit",
      Json
        .obj(
          "stream"   -> Json.fromString(stream),
          "elements" -> Json.arr(elements*),
        )
        .noSpaces,
    ))

  /** A call giving the answer's own stream a word. */
  private def emit(text: String, id: String = ""): PromptEvent =
    called(MessagePart.ToolCall(
      if id.isEmpty then s"emit-$text" else id,
      "emit",
      Json
        .obj(
          "stream"   -> Json.fromString("root"),
          "elements" -> Json.arr(word(text)),
        )
        .noSpaces,
    ))

  /** An emitted word that cannot be read, its text a number. */
  private def garbled(id: String): PromptEvent = called(MessagePart.ToolCall(
    id,
    "emit",
    Json
      .obj(
        "stream"   -> Json.fromString("root"),
        "elements" -> Json.arr(Json.obj("text" -> Json.fromInt(5))),
      )
      .noSpaces,
  ))

  /** A call saying every element has been emitted. */
  private val done: PromptEvent =
    called(MessagePart.ToolCall("done-1", "done", "{}"))

  /** A call saying one stream has been given its last element. */
  private def ends(stream: String): PromptEvent = called(MessagePart.ToolCall(
    s"done-$stream",
    "done",
    Json.obj("stream" -> Json.fromString(stream)).noSpaces,
  ))

  private val stop     = Stream(ended(StopReason.Completed))
  private val toolStop = Stream(ended(StopReason.ToolCall))

  /** What the tools told the model before a conversation was sent. */
  private def told(conversation: Conversation): List[String] = conversation
    .messages
    .last
    .parts
    .collect { case result: MessagePart.ToolResult => result.output }

  /** The answer asked of a service giving each reply in turn, as it is read. */
  private def unfolded[A : Schema, B]
    (replies: Stream[IO, PromptEvent]*)
    (read: A => IO[B])
    : IO[B] = streamer(replies*).flatMap((llm, _) =>
    llm
      .query
      .send[A](Conversation.userSays("Translate."))
      .flatMap(answer => read(answer.value)),
  )

  test("a stream's elements arrive while the reply is still being written"):
    run(
      for
        gate <- Deferred[IO, Unit]
        // The rest of the reply is written only once the first word is read.
        reply = Stream(
          emits("root", page("Hi", "w")),
          emits("w", word("a")),
        ) ++ Stream.exec(gate.get) ++ Stream(
          emits(
            "w",
            Json.obj(
              "text"  -> "b".asJson,
              "gloss" -> "be".asJson,
            ),
          ),
          done,
        ) ++ toolStop
        (llm, sent) <- streamer(reply)
        read        <- llm
          .query
          .send[Page](Conversation.userSays("Translate."))
          .flatMap: answering =>
            answering
              .value
              .words
              .evalTap(_ => gate.complete(()))
              .compile
              .toList
              .map(answering.value.title -> _)
              .product(answering.attempts.map(_.size))
        conversations <- sent
      yield
        assertEquals(
          read,
          ("Hi" -> List(Word("a"), Word("b", Some("be"))), 1),
        )
        assertEquals(conversations.size, 1),
    )

  test("a stream is given wherever its handle is, each under its own name"):
    def read[A : Schema]
      (root: Json, emitted: PromptEvent*)
      (elements: A => Stream[IO, Any])
      : IO[List[Any]] = unfolded[A, List[Any]](
      Stream(emits("root", root)) ++ Stream.emits(emitted) ++ Stream(done) ++
        toolStop,
    )(elements(_).compile.toList)
    val one  = emits("s", 1.asJson)
    val more = emits("s", 2.asJson, 3.asJson)
    run(
      List(
        read[Option[Stream[IO, Int]]](handle("s"), one, more)(_.getOrElse(
          Stream.empty,
        )) -> List(1, 2, 3),
        read[Option[Stream[IO, Int]]](Json.Null)(_.getOrElse(Stream.emit(0))) ->
          List(0),
        read[Either[String, Stream[IO, Int]]](
          Json.obj("Right" -> handle("s")),
          one,
        )(_.getOrElse(Stream.empty)) -> List(1),
        read[Listing](
          Json.obj("Listed" -> Json.obj("items" -> handle("s"))),
          one,
          more,
        ) {
          case Listed(items) => items
          case Refused(_)    => Stream.empty
        } -> List(1, 2, 3),
        read[(String, Stream[IO, Int])](Json.arr("x".asJson, handle("s")), one)(
          _._2,
        ) -> List(1),
        read[Two](
          Json.obj(
            "first"  -> handle("s"),
            "second" -> handle("t"),
          ),
          emits("t", 9.asJson),
          one,
          emits("t", 8.asJson),
        )(two => two.first ++ two.second) -> List(1, 9, 8),
        // Within a list or a map too, as each handle is a value like any.
        read[List[Stream[IO, Int]]](
          Json.arr(handle("s"), handle("t")),
          emits("t", 9.asJson),
          one,
        )(_.foldLeft[Stream[IO, Any]](Stream.empty)(_ ++ _)) -> List(1, 9),
        read[Map[String, Stream[IO, Int]]](Json.obj("odd" -> handle("s")), one)(
          _("odd"),
        ) -> List(1),
      ).traverse_((read, expected) => read.map(assertEquals(_, expected))),
    )

  test("a stream within a stream is given under the handle its element holds"):
    def verse(heading: String, lines: String): Json = Json.obj(
      "heading" -> heading.asJson,
      "lines"   -> handle(lines),
    )
    run(
      unfolded[
        Stream[IO, Verse],
        List[(String, List[String])],
      ](
        Stream(
          emits("root", verse("One", "one")),
          emits("one", "a".asJson),
          emits(
            "root",
            verse("Two", "two"),
            verse("Three", "three"),
          ),
          emits("three", "c".asJson),
          emits("one", "b".asJson),
          done,
        ) ++ toolStop,
      )(
        _.compile
          .toList
          .flatMap(_.traverse(verse =>
            verse.lines.compile.toList.map(verse.heading -> _),
          )),
      ).map(read =>
        assertEquals(
          read,
          List(
            "One"   -> List("a", "b"),
            "Two"   -> Nil,
            "Three" -> List("c"),
          ),
        ),
      ),
    )

  test("a type holding streams of itself is given breadth first, by handle"):
    def limb(name: String, limbs: String): Json = Json.obj(
      "name"  -> name.asJson,
      "limbs" -> handle(limbs),
    )
    def names(limb: Limb): IO[List[String]] = limb
      .limbs
      .compile
      .toList
      .flatMap(_.flatTraverse(names))
      .map(limb.name :: _)
    run(
      unfolded[Limb, List[String]](
        Stream(
          emits("root", limb("trunk", "trunk")),
          emits(
            "trunk",
            limb("left", "left"),
            limb("right", "right"),
          ),
          emits("right", limb("twig", "twig")),
          done,
        ) ++ toolStop,
      )(names).map(assertEquals(_, List("trunk", "left", "right", "twig"))),
    )

  test("a field left out is read as left out, before a stream or after it"):
    run(
      List(
        page("Hi", "w") -> ("Hi", None, 0),
        page("Hi", "w").deepMerge(
          Json.obj("note" -> "N".asJson, "count" -> 3.asJson),
        ) -> ("Hi", Some("N"), 3),
      ).traverse_((root, expected) =>
        unfolded[
          Card,
          ((String, Option[String], Int), List[Word]),
        ](
          Stream(
            emits("root", root),
            emits("w", word("a")),
            done,
          ) ++ toolStop,
        )(card =>
          card
            .words
            .compile
            .toList
            .map((card.title, card.note, card.count) -> _),
        ).map(read => assertEquals(read, expected -> List(Word("a")))),
      ),
    )

  test("a stream under a name of its own is given as the stream is"):
    run(
      unfolded[Words, List[Word]](
        Stream(emit("a"), emit("b"), done) ++ toolStop,
      )(_.stream.compile.toList).map(assertEquals(
        _,
        List(Word("a"), Word("b")),
      )),
    )

  test("a stream is named in emit by its name, or by its handle"):
    run(
      unfolded[Page, List[Word]](
        Stream(
          emits("$root", page("Hi", "w")),
          emits("$w", word("a")),
          emits("w", word("b")),
          done,
        ) ++ toolStop,
      )(_.words.compile.toList).map(assertEquals(_, List(Word("a"), Word("b")))),
    )

  test("a reply giving no answer through emit is asked again, then fails"):
    run(
      for
        (llm, sent) <- streamer(
          written("""{"title":"Hi","words":[]}"""),
          Stream(emits("root", page("Hi", "w")), done) ++ toolStop,
        )
        read <- llm
          .query
          .send[Page](Conversation.userSays("Translate."))
          .flatMap(answering =>
            answering
              .value
              .words
              .compile
              .toList
              .product(answering.attempts.map(_.size)),
          )
        conversations <- sent
        (never, _)    <- streamer(List.fill(2)(written("Hi.", 3))*)
        failed        <- never
          .query
          .send[Page](QueryRequest(
            PromptRequest(Conversation.userSays("Translate.")),
            Some(2),
          ))
          .attempt
      yield
        assertEquals(read, (Nil, 2))
        assert(
          conversations.last.messages.last.text.contains("could not be read"),
          conversations.last,
        )
        failed match
          case Left(QueryError.Unreadable(detail, responses)) =>
            assert(detail.contains("no answer"), detail)
            assertEquals(responses.size, 2)
          case other => fail(s"Not unreadable: $other"),
    )

  test("an emission that cannot be taken is told why, and what follows it"):
    val bad = Json.obj("text" -> 5.asJson)
    run(
      for
        (llm, sent) <- streamer(
          // Before its handle is written, then twice to the answer.
          Stream(
            emits("w", word("a")),
            emits("root", page("Hi", "w")),
          ) ++ toolStop,
          Stream(
            emits("root", page("Hi", "w")),
            emits("root", page("Ho", "v")),
          ) ++ toolStop,
          // One element in three unreadable, and a call after it.
          Stream(
            emits("w", word("a"), bad, word("c")),
            emits("w", word("d")),
          ) ++ toolStop,
          // Arguments that are none.
          Stream(called(MessagePart.ToolCall("emit-x", "emit", "[]"))) ++
            toolStop,
          Stream(emits("w", word("b")), done) ++ toolStop,
        )
        read <- llm
          .query
          .send[Page](Conversation.userSays("Translate."))
          .flatMap(answer =>
            answer.value.words.compile.toList.map(answer.value.title -> _),
          )
        conversations <- sent
      yield
        assertEquals(read, "Hi" -> List(Word("a"), Word("b")))
        conversations.drop(1).map(told) match
          case List(
              List(unnamed, skipped),
              List(taken, twice),
              List(refused, after),
              List(garbled),
            ) =>
            assert(
              unnamed.contains("no stream named `w`"),
              unnamed,
            )
            assert(
              skipped.contains("emit again from that one"),
              skipped,
            )
            assertEquals(taken, "ok")
            assert(
              twice.contains("`root` has ended"),
              twice,
            )
            assert(
              refused.contains("index 1 could not be read"),
              refused,
            )
            assert(
              after.contains("emit again from that one"),
              after,
            )
            assert(
              garbled.contains("arguments could not be read"),
              garbled,
            )
          case other => fail(s"Not told of each: $other"),
    )

  test("a handle naming a stream as another does is refused"):
    run(
      for
        (llm, sent) <- streamer(
          Stream(emits(
            "root",
            Json.obj(
              "first"  -> handle("n"),
              "second" -> handle("n"),
            ),
          )) ++ toolStop,
          Stream(emits(
            "root",
            Json.obj(
              "first"  -> handle("root"),
              "second" -> handle("m"),
            ),
          )) ++ toolStop,
          Stream(
            emits(
              "root",
              Json.obj(
                "first"  -> handle("n"),
                "second" -> handle("m"),
              ),
            ),
            emits("m", 2.asJson),
            done,
          ) ++ toolStop,
        )
        read <- llm
          .query
          .send[Two](Conversation.userSays("Count."))
          .flatMap(two => (two.value.first ++ two.value.second).compile.toList)
        conversations <- sent
      yield
        assertEquals(read, List(2))
        conversations
          .drop(1)
          .map(told)
          .foreach:
            case List(refused) => assert(
                refused.contains("another stream's already"),
                refused,
              )
            case other => fail(s"Not refused: $other"),
    )

  test("a reply that cannot go on fails its streams and attempts"):
    val begun = Stream(
      emits("root", page("Hi", "w")),
      emits("w", word("a")),
    )
    run(
      List(
        begun ++ Stream(ended(StopReason.MaxTokens))        -> "token limit",
        begun ++ Stream(ended(StopReason.Other("refusal"))) -> "refusal",
        // No end, as from a service of the host's own.
        begun -> "before it said it was over",
      ).traverse_((reply, why) =>
        streamer(reply)
          .flatMap((llm, _) =>
            llm
              .query
              .send[Page](Conversation.userSays("Translate."))
              .flatMap(answering =>
                (
                  answering.value.words.attempt.compile.toList,
                  answering.attempts.attempt,
                  answering.value.words.attempt.compile.toList,
                ).tupled,
              ),
          )
          .map((words, answer, again) =>
            assertEquals(
              words.take(1),
              List(Right(Word("a"))),
              why,
            )
            assertEquals(words.size, 2, why)
            assertEquals(again, words, why)
            List(words.last, answer).foreach:
              case Left(QueryError.Unreadable(detail, _)) =>
                assert(detail.contains(why), detail)
              case other => fail(s"Not unreadable: $other"),
          ),
      ),
    )

  test("a type holding no stream is answered once its reply ends"):
    run(
      unfolded[Person, Person](written(
        "Here:\n```json\n{\"name\":\"Ada\",\"age\":36}\n```",
        5,
      ))(IO.pure).map(read => assertEquals(read, Person("Ada", 36, None))),
    )

  test("a request failing after its answer is handed over fails as it does"):
    val timedOut = ApiError.TimedOut("Anthropic", 1.second)
    run(
      streamer(
        Stream(
          emits("root", page("Hi", "w")),
          emits("w", word("a")),
        ) ++ Stream.raiseError[IO](timedOut),
      ).flatMap((llm, _) =>
        llm
          .query
          .send[Page](Conversation.userSays("Translate."))
          .flatMap(answering =>
            (
              answering.value.words.attempt.compile.toList,
              answering.attempts.attempt,
            ).tupled,
          )
          .map((words, answer) =>
            assertEquals(
              words,
              List(Right(Word("a")), Left(timedOut)),
            )
            assertEquals(answer.left.toOption, Some(timedOut)),
          ),
      ),
    )

  test("a stream reads alike however often, at once, later, or after its end"):
    run(
      for
        gate <- Deferred[IO, Unit]
        reply = Stream(
          emits("root", page("Hi", "w")),
          emits("w", word("a")),
        ) ++ Stream.exec(gate.get) ++ Stream(emits("w", word("b")), done) ++
          toolStop
        (llm, _) <- streamer(reply)
        read     <- llm
          .query
          .send[Page](Conversation.userSays("Translate."))
          .flatMap: answering =>
            val words = answering.value.words
            for
              both <- (
                words.evalTap(_ => gate.complete(())).compile.toList,
                words.take(1).compile.toList,
              ).parTupled
              ended <- answering.attempts.as(answering.value.title)
              again <- words.compile.toList
            yield (both, ended, again)
      yield assertEquals(
        read,
        (
          (List(Word("a"), Word("b")), List(Word("a"))),
          "Hi",
          List(Word("a"), Word("b")),
        ),
      ),
    )

  test("a query runs no tool, so a call of one is told there is none"):
    val look = MessagePart.ToolCall("call_1", "look", "{}")
    run(
      for
        (llm, sent) <- streamer(
          Stream(called(look)) ++ toolStop,
          Stream(emits("root", page("Hi", "w")), done) ++ toolStop,
        )
        answer    <- llm.query.send[Page](Conversation.userSays("Translate."))
        responses <- answer.attempts
        conversations <- sent
      yield
        assertEquals(
          (answer.value.title, responses.size),
          ("Hi", 2),
        )
        assertEquals(
          told(conversations.last),
          List("No tool is named `look`."),
        ),
    )

  test("a reply is read to its end though nothing reads its streams"):
    run(
      streamer(
        Stream(emits("root", page("Hi", "w"))) ++ toolStop,
        Stream(emits("w", word("a"), word("b")), done) ++ toolStop,
      ).flatMap((llm, _) =>
          llm
            .query
            .send[Page](Conversation.userSays("Translate."))
            .flatMap(answer =>
              (
                answer.attempts,
                answer.conversation,
                answer.value.words.compile.toList,
              ).tupled,
            ),
        )
        .map((responses, conversation, words) =>
          assertEquals(
            (responses.size, words),
            (2, List(Word("a"), Word("b"))),
          )
          // As the model saw it last, with the response that ended it.
          assertEquals(
            conversation.messages.map(_.parts.size),
            List(2, 1, 1, 2),
          ),
        ),
    )

  /** Claude Haiku 4.5 over a backend that answers every request with the body. */
  private def haiku(body: String): PromptService[IO] = AnthropicModel
    .ClaudeHaiku4_5
    .prompt(
      Anthropic.api(
        ApiConfig(key = Some("key")),
        BackendStub(CatsMonadAsyncError[IO]())
          .whenAnyRequest
          .thenRespond(ResponseStub.adjust(Fixtures.streamed(Anthropic, body))),
      ),
      PromptConfig(maxTokens = 512),
    )

  /** Anthropic's events of a tool call, its arguments in one piece. */
  private def calling(index: Int, tool: String, arguments: Json): String = List(
    Json.obj(
      "type"          -> "content_block_start".asJson,
      "index"         -> index.asJson,
      "content_block" -> Json.obj(
        "type"  -> "tool_use".asJson,
        "id"    -> s"call_$index".asJson,
        "name"  -> tool.asJson,
        "input" -> Json.obj(),
      ),
    ),
    Json.obj(
      "type"  -> "content_block_delta".asJson,
      "index" -> index.asJson,
      "delta" -> Json.obj(
        "type"         -> "input_json_delta".asJson,
        "partial_json" -> arguments.noSpaces.asJson,
      ),
    ),
    Json.obj(
      "type"  -> "content_block_stop".asJson,
      "index" -> index.asJson,
    ),
  ).map(event => s"data: ${ event.noSpaces }\n\n").mkString

  test("a backend that cannot stream gives a streamed type's answer at once"):
    // Its events are read all at once, as the body is.
    val whole = haiku(
      calling(
        0,
        "emit",
        Json.obj(
          "stream"   -> "root".asJson,
          "elements" -> Json.arr(page("Hi", "w")),
        ),
      ) + calling(
        1,
        "emit",
        Json.obj(
          "stream"   -> "w".asJson,
          "elements" -> Json.arr(word("a"), word("b")),
        ),
      ) + calling(2, "done", Json.obj()) +
        "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"}}\n\n",
    )
    run(
      whole
        .query
        .send[Page](Conversation.userSays("Translate."))
        .flatMap(_.value.words.compile.toList)
        .map(words => assertEquals(words, List(Word("a"), Word("b")))),
    )

  test("an ask cancelled before its answer is given stops reading"):
    run(
      for
        begun <- Deferred[IO, Unit]
        ended <- Deferred[IO, Boolean]
        reply =
          (part("Let me think.", 4) ++ Stream.exec(begun.complete(()).void) ++
            Stream.never[IO]).onFinalizeCase(exit =>
            ended.complete(exit == Resource.ExitCase.Canceled).void,
          )
        (llm, _) <- streamer(reply)
        asking   <-
          llm.query.send[Page](Conversation.userSays("Translate.")).start
        _         <- begun.get
        _         <- asking.cancel
        cancelled <- ended.get
      yield assert(cancelled),
    )

  test("a cancelled answer stops reading, failing what it had still to give"):
    run(
      for
        ended <- Deferred[IO, Boolean]
        reply =
          (Stream(
            emits("root", page("Hi", "w")),
            emits("w", word("a")),
          ) ++ Stream.never[IO]).onFinalizeCase(exit =>
            ended.complete(exit == Resource.ExitCase.Canceled).void,
          )
        (llm, _) <- streamer(reply)
        answer   <- llm.query.send[Page](Conversation.userSays("Translate."))
        _        <- answer.cancel
        words    <- answer.value.words.attempt.compile.toList
        whole    <- answer.attempts.attempt
        stopped  <- ended.get
      yield
        assert(stopped)
        List(words.last, whole).foreach:
          case Left(error: IllegalStateException) => assert(
              error.getMessage.contains("cancelled"),
              error,
            )
          case other => fail(s"Not cancelled: $other"),
    )

  test("a type holding no stream is asked of a service with one request"):
    val anthropic = haiku(
      """{"content":[{"type":"text","text":"{\"name\":\"Ada\",\"age\":36}"}],
        "stop_reason":"end_turn","usage":{"input_tokens":3,"output_tokens":2}}""",
    )
    run(
      anthropic
        .query
        .send[Person](Conversation.userSays("Invent a person."))
        .flatMap(answer => answer.usage.map(answer.value -> _.outputTokens))
        .map(read => assertEquals(read, (Person("Ada", 36, None), 2))),
    )

  /** A tool looking a word up, which says each word it was asked about. */
  private def dictionary(asked: Ref[IO, List[String]]): RunnableTool[IO] =
    RunnableTool.of[IO, Lookup]("look", "Looks up a word.")(lookup =>
      asked.update(_ :+ lookup.word).as(s"${ lookup.word }, as looked up"),
    )

  private def look(word: String, id: String = ""): PromptEvent =
    called(MessagePart.ToolCall(
      if id.isEmpty then s"look-$word" else id,
      "look",
      Json.obj("word" -> Json.fromString(word)).noSpaces,
    ))

  /** A prompt service ending each answer at once, keeping the tools offered. */
  private def offering(offered: Ref[IO, List[List[Tool]]]): PromptService[IO] =
    request =>
      Stream.exec(offered.update(_ :+ request.tools)) ++
        (Stream(done) ++ toolStop).through(gathered)

  /** Asks for a stream of words given through emit, the dictionary run. */
  private def emitted
    (llm: PromptService[IO], attempts: Int = 3)
    : IO[AgentResponse[IO, Stream[IO, Word]]] = Ref
    .of[IO, List[String]](Nil)
    .flatMap(asked =>
      llm
        .agent(dictionary(asked))
        .send[Stream[IO, Word]](QueryRequest(
          PromptRequest(Conversation.userSays("Translate.")),
          Some(attempts),
        )),
    )

  test("a stream given through emit runs the tools asked for between elements"):
    run(
      for
        asked       <- Ref.of[IO, List[String]](Nil)
        gate        <- Deferred[IO, Unit]
        (llm, sent) <- streamer(
          Stream(emit("a"), emit("b"), look("c")) ++ toolStop,
          // Not written until the first element has been read.
          Stream.exec(gate.get) ++ Stream(emit("c")) ++ toolStop,
          stop,
        )
        read <- llm
          .agent(dictionary(asked))
          .send[Stream[IO, Word]](Conversation.userSays("Translate."))
          .flatMap(answer =>
            answer
              .value
              .evalTap(_ => gate.complete(()))
              .compile
              .toList
              .product(answer.responses.map(_.size)),
          )
        looked        <- asked.get
        conversations <- sent
      yield
        assertEquals(
          read,
          (List(Word("a"), Word("b"), Word("c")), 3),
        )
        assertEquals(looked, List("c"))
        assertEquals(
          told(conversations(1)),
          List("ok", "ok", "c, as looked up"),
        ),
    )

  test("a value holding a stream runs the tools asked for before and within"):
    run(
      for
        asked    <- Ref.of[IO, List[String]](Nil)
        (llm, _) <- streamer(
          Stream(look("Hi")) ++ toolStop,
          Stream(
            emits("root", page("Hi", "w")),
            look("a"),
          ) ++ toolStop,
          Stream(emits("w", word("a")), done) ++ toolStop,
        )
        answer <- llm
          .agent(dictionary(asked))
          .send[Page](Conversation.userSays("Translate."))
        words  <- answer.value.words.compile.toList
        rounds <- answer.iterations
        sizes  <- rounds.traverse(_.attempts.map(_.size))
        looked <- asked.get
      yield
        assertEquals(
          (answer.value.title, words),
          ("Hi", List(Word("a"))),
        )
        assertEquals(looked, List("Hi", "a"))
        assertEquals(sizes, List(1, 1, 1)),
    )

  test("an emitted element that cannot be read is told, and emitted again"):
    run(
      for
        asked       <- Ref.of[IO, List[String]](Nil)
        (llm, sent) <- streamer(
          Stream(garbled("emit-1")) ++ toolStop,
          Stream(emit("a")) ++ toolStop,
          stop,
        )
        words <- llm
          .agent(dictionary(asked))
          .send[Stream[IO, Word]](Conversation.userSays("Translate."))
          .flatMap(_.value.compile.toList)
        conversations <- sent
      yield
        assertEquals(words, List(Word("a")))
        assert(
          told(conversations(1)).head.contains("could not be read"),
          conversations(1),
        ),
    )

  test("tools given are run for a type holding no stream before its answer"):
    run(
      for
        asked       <- Ref.of[IO, List[String]](Nil)
        (llm, sent) <- streamer(
          Stream(look("Ada")) ++ toolStop,
          written("""{"name":"Ada","age":36}"""),
        )
        person <- llm
          .agent(dictionary(asked))
          .send[Person](Conversation.userSays("Invent a person."))
          .flatMap(answer => answer.responses.map(answer.value -> _.size))
        looked        <- asked.get
        conversations <- sent
      yield
        assertEquals(person, (Person("Ada", 36, None), 2))
        assertEquals(looked, List("Ada"))
        assertEquals(
          conversations(1)
            .messages
            .last
            .parts
            .collect { case result: MessagePart.ToolResult => result }
            .map(_.output),
          List("Ada, as looked up"),
        ),
    )

  test(
    "a tool named emit or done is refused beside a stream given through them",
  ):
    run(List("emit", "done").traverse_(name =>
      Ref
        .of[IO, List[String]](Nil)
        .flatMap(asked =>
          streamer().flatMap((llm, _) =>
            llm
              .agent(
                dictionary(asked),
                RunnableTool[IO](
                  Tool(name, "Clashes.", Json.obj()),
                  _ => IO.pure("ok"),
                ),
              )
              .send[Stream[IO, Word]](Conversation.userSays("Translate."))
              .attempt,
          ),
        )
        .map:
          case Left(error: IllegalArgumentException) => assert(
              error.getMessage.contains(s"named `$name`"),
              error,
            )
          case other => fail(s"Not refused: $other"),
    ))

  test(
    "a tool for the host to run is refused beside a stream given through emit",
  ):
    val offered = PromptRequest(
      Conversation.userSays("Translate."),
      tools = List(Tool(
        "weather",
        "Says the weather.",
        Json.obj(),
      )),
    )
    run(
      Ref
        .of[IO, List[String]](Nil)
        .flatMap(asked =>
          streamer().flatMap((llm, _) =>
            List(
              llm.agent(dictionary(asked)).send[Stream[IO, Word]](offered).void,
              llm.query.send[Page](offered).void,
            ).traverse(_.attempt),
          ),
        )
        .map(
          _.foreach:
            case Left(error: IllegalArgumentException) => assert(
                error.getMessage.contains("host"),
                error,
              )
            case other => fail(s"Not refused: $other"),
        ),
    )

  test("emit is offered beside the tools run, taking any stream's elements"):
    run(
      for
        offered <- Ref.of[IO, List[List[Tool]]](Nil)
        words   <- emitted(offering(offered)).flatMap(_.value.compile.toList)
        _       <- offering(offered)
          .query
          .send[Stream[IO, Verse]]("Recite.")
          .flatMap(_.attempts)
        tools <- offered.get
      yield
        assertEquals(words, Nil)
        assertEquals(
          tools.map(_.map(_.name)),
          List(
            List("look", "emit", "done"),
            List("emit", "done"),
          ),
        )
        def items(tool: Tool): Option[Json] = tool
          .parameters
          .hcursor
          .downField("properties")
          .downField("elements")
          .downField("items")
          .focus
        def titled[A : Schema as A](title: String): Json =
          A.json.deepMerge(Json.obj("title" -> title.asJson))
        assertEquals(
          items(tools.head(1)),
          Some(titled[Word]("Word")),
        )
        // Any of its streams' elements, each under its title.
        assertEquals(
          items(tools(1).head),
          Some(Json.obj(
            "anyOf" -> Json.arr(
              titled[Verse]("Verse"),
              titled[String]("String"),
            ),
          )),
        ),
    )

  test("an element refused is emitted again before those after it are read"):
    run(
      for
        (llm, sent) <- streamer(
          Stream(emit("a"), garbled("emit-b"), emit("c")) ++ toolStop,
          Stream(emit("b"), emit("c")) ++ toolStop,
          stop,
        )
        words         <- emitted(llm).flatMap(_.value.compile.toList)
        conversations <- sent
      yield
        assertEquals(
          words,
          List(Word("a"), Word("b"), Word("c")),
        )
        told(conversations(1)) match
          case List(taken, refused, skipped) =>
            assertEquals(taken, "ok")
            assert(
              refused.contains("could not be read"),
              refused,
            )
            assert(
              skipped.contains("emit again from that one"),
              skipped,
            )
          case other => fail(s"Not told of each: $other"),
    )

  /**
    * Where each conversation sent holds a breakpoint: its message, and its
    * part.
    */
  private def breakpoints
    (conversations: List[Conversation])
    : List[List[(Int, Int)]] = conversations.map(conversation =>
    for
      (message, at) <- conversation.messages.zipWithIndex
      (part, index) <- message.parts.zipWithIndex
      if part == MessagePart.CacheBreakpoint
    yield at -> index,
  )

  test("each request after a round of tools closes with a breakpoint alone"):
    run(
      for
        asked       <- Ref.of[IO, List[String]](Nil)
        (llm, sent) <- streamer(
          Stream(emit("a"), look("b")) ++ toolStop,
          Stream(emit("b")) ++ toolStop,
          stop,
        )
        words           <- emitted(llm).flatMap(_.value.compile.toList)
        (whole, wholly) <- streamer(
          Stream(look("Ada")) ++ toolStop,
          written("""{"name":"Ada","age":36}"""),
        )
        person <- whole
          .agent(dictionary(asked))
          .send[Person](Conversation.userSays("Invent a person."))
          .map(_.value)
        streamed <- sent
        read     <- wholly
      yield
        assertEquals(
          (words, person),
          (List(Word("a"), Word("b")), Person("Ada", 36, None)),
        )
        // After the results of each round: the first has two, the next one.
        assertEquals(
          breakpoints(streamed),
          List(Nil, List(2 -> 2), List(4 -> 1)),
        )
        assertEquals(
          breakpoints(read),
          List(Nil, List(2 -> 1)),
        ),
    )

  test("calls sharing an id are each answered, in order"):
    run(
      for
        asked       <- Ref.of[IO, List[String]](Nil)
        (llm, sent) <- streamer(
          Stream(
            emit("a", "emit"),
            emit("b", "emit"),
            look("c", "look"),
            look("d", "look"),
          ) ++ toolStop,
          stop,
        )
        words <- llm
          .agent(dictionary(asked))
          .send[Stream[IO, Word]](Conversation.userSays("Translate."))
          .flatMap(_.value.compile.toList)
        looked        <- asked.get
        conversations <- sent
      yield
        assertEquals(words, List(Word("a"), Word("b")))
        assertEquals(looked, List("c", "d"))
        assertEquals(
          told(conversations(1)),
          List(
            "ok",
            "ok",
            "c, as looked up",
            "d, as looked up",
          ),
        ),
    )

  test("a reply calling done ends the stream, with no request after it"):
    run(
      for
        (llm, sent) <- streamer(Stream(emit("a"), emit("b"), done) ++ toolStop)
        read        <- emitted(llm).flatMap(answer =>
          answer.value.compile.toList.product(answer.responses),
        )
        conversations <- sent
      yield
        val (words, responses) = read
        assertEquals(words, List(Word("a"), Word("b")))
        assertEquals(conversations.size, 1)
        assertEquals(
          responses.map(response =>
            (response.stopReason, response.toolCalls.map(_.tool)),
          ),
          List((StopReason.ToolCall, List("emit", "emit", "done"))),
        ),
    )

  test("done alone, with no element emitted, ends the stream empty"):
    run(
      for
        (llm, sent)   <- streamer(Stream(done) ++ toolStop)
        words         <- emitted(llm).flatMap(_.value.compile.toList)
        conversations <- sent
      yield
        assertEquals(words, Nil)
        assertEquals(conversations.size, 1),
    )

  test("a stream done by name ends alone, before the rest of the answer"):
    run(
      for
        gate <- Deferred[IO, Unit]
        // The second stream is written only once the first is read to its end.
        reply = Stream(
          emits(
            "root",
            Json.obj(
              "first"  -> handle("s"),
              "second" -> handle("t"),
            ),
          ),
          emits("s", 1.asJson, 2.asJson),
          ends("$s"),
        ) ++ Stream.exec(gate.get) ++ Stream(emits("t", 9.asJson), ends("t")) ++
          toolStop
        (llm, sent) <- streamer(reply)
        read        <- llm
          .query
          .send[Two](Conversation.userSays("Count."))
          .flatMap: answering =>
            (
              answering.value.first.compile.toList <* gate.complete(()),
              answering.value.second.compile.toList,
              answering.attempts.map(_.size),
            ).tupled
        conversations <- sent
      yield
        assertEquals(read, (List(1, 2), List(9), 1))
        // With no stream left going, the answer is over, though none said so.
        assertEquals(conversations.size, 1),
    )

  test("a stream that has ended takes no more, and is done however often"):
    run(
      for
        (llm, sent) <- streamer(
          // Before its handle is written, and the answer before it is given.
          Stream(ends("w")) ++ toolStop,
          Stream(ends("root")) ++ toolStop,
          Stream(
            emits("root", page("Hi", "w")),
            emits("w", word("a")),
            ends("w"),
            ends("w"),
            emits("w", word("b")),
            done,
          ) ++ toolStop,
          Stream(called(MessagePart.ToolCall("done-x", "done", "[]"))) ++
            toolStop,
          stop,
        )
        read <- llm
          .query
          .send[Page](Conversation.userSays("Translate."))
          .flatMap(answer =>
            answer.value.words.compile.toList <* answer.attempts,
          )
        conversations <- sent
      yield
        assertEquals(read, List(Word("a")))
        conversations.drop(1).map(told) match
          case List(
              List(unnamed),
              List(early),
              List("ok", "ok", "ok", "ok", over, skipped),
              List(garbled),
            ) =>
            assert(
              unnamed.contains("no stream named `w`"),
              unnamed,
            )
            assert(
              early.contains("has yet to emit to `root`"),
              early,
            )
            assert(over.contains("`w` has ended"), over)
            assert(
              skipped.contains("emit again from that one"),
              skipped,
            )
            assert(
              garbled.contains("arguments could not be read"),
              garbled,
            )
          case other => fail(s"Not told of each: $other"),
    )

  test("a stream done before its answer failed ends as it was given"):
    run(
      streamer(
        Stream(
          emits("root", page("Hi", "w")),
          emits("w", word("a")),
          ends("w"),
        ) ++ Stream(ended(StopReason.MaxTokens)),
      ).flatMap((llm, _) =>
        llm
          .query
          .send[Page](Conversation.userSays("Translate."))
          .flatMap(answering =>
            (answering.attempts.attempt, answering.value.words.compile.toList)
              .tupled,
          )
          .map((attempts, words) =>
            assert(attempts.isLeft, attempts)
            assertEquals(words, List(Word("a"))),
          ),
      ),
    )

  test("done before the answer is emitted is not taken, and the answer comes"):
    run(
      for
        (llm, sent) <- streamer(
          Stream(done) ++ toolStop,
          Stream(emits("root", page("Hi", "w")), done) ++ toolStop,
        )
        title <- llm
          .query
          .send[Page](Conversation.userSays("Translate."))
          .map(_.value.title)
        conversations <- sent
      yield
        assertEquals(title, "Hi")
        assert(
          told(conversations(1)).head.contains("call `done` again"),
          conversations(1),
        ),
    )

  test("done beside a tool to run is not taken, and the stream goes on"):
    run(
      for
        asked       <- Ref.of[IO, List[String]](Nil)
        (llm, sent) <- streamer(
          Stream(emit("a"), look("b"), done) ++ toolStop,
          Stream(emit("b"), done) ++ toolStop,
        )
        words <- llm
          .agent(dictionary(asked))
          .send[Stream[IO, Word]](Conversation.userSays("Translate."))
          .flatMap(_.value.compile.toList)
        looked        <- asked.get
        conversations <- sent
      yield
        assertEquals(words, List(Word("a"), Word("b")))
        assertEquals(looked, List("b"))
        assertEquals(conversations.size, 2)
        told(conversations(1)) match
          case List(taken, found, untaken) =>
            assertEquals(taken, "ok")
            assertEquals(found, "b, as looked up")
            assert(
              untaken.contains("call `done` again"),
              untaken,
            )
          case other => fail(s"Not told of each: $other"),
    )

  test("done beside an element refused is not taken, before it or after"):
    run(
      List(
        Stream(emit("a"), garbled("emit-b"), done) ->
          "emit again from that one",
        Stream(emit("a"), done, garbled("emit-b")) -> "call `done` again",
      ).traverse_((first, untaken) =>
        for
          (llm, sent) <- streamer(
            first ++ toolStop,
            Stream(emit("b"), done) ++ toolStop,
          )
          words         <- emitted(llm).flatMap(_.value.compile.toList)
          conversations <- sent
        yield
          assertEquals(words, List(Word("a"), Word("b")))
          assertEquals(conversations.size, 2)
          val results = conversations(1)
            .messages
            .last
            .parts
            .collect { case result: MessagePart.ToolResult => result }
          assert(
            results.find(_.tool == "done").exists(_.output.contains(untaken)),
            results,
          ),
      ),
    )

  test("an element emitted wrong as often as attempts allow fails the stream"):
    run(
      for
        (llm, _) <- streamer(
          Stream(garbled("emit-1")) ++ toolStop,
          // Read, so that the next element has its own attempts.
          Stream(emit("a")) ++ toolStop,
          Stream(garbled("emit-2")) ++ toolStop,
          Stream(garbled("emit-3")) ++ toolStop,
        )
        words <-
          emitted(llm, attempts = 2).flatMap(_.value.attempt.compile.toList)
      yield words match
        case List(
            Right(word),
            Left(error: QueryError.Unreadable),
          ) =>
          assertEquals(word, Word("a"))
          assertEquals(error.responses.size, 4)
          assert(
            error.detail.contains("2 times in a row"),
            error.detail,
          )
        case other => fail(s"Not failed: $other"),
    )

  test(
    "a stream given through emit fails still calling tools in its last round",
  ):
    run(
      for
        asked    <- Ref.of[IO, List[String]](Nil)
        (llm, _) <- streamer(
          Stream(emit("a"), look("b")) ++ toolStop,
          Stream(emit("b"), look("c")) ++ toolStop,
          stop,
        )
        words <- llm
          .agent(AgentConfig(
            List(dictionary(asked)),
            maxIterations = Some(2),
          ))
          .send[Stream[IO, Word]](Conversation.userSays("Translate."))
          .flatMap(_.value.attempt.compile.toList)
        looked <- asked.get
      yield
        assertEquals(looked, List("b"))
        words match
          case List(
              Right(first),
              Right(second),
              Left(error: QueryError.Unreadable),
            ) =>
            assertEquals(
              List(first, second),
              List(Word("a"), Word("b")),
            )
            assertEquals(error.responses.size, 2)
            assert(
              error.detail.contains("after 2 rounds"),
              error.detail,
            )
          case other => fail(s"Not failed: $other"),
    )

  test("a reply cut off after its elements were read fails the stream"):
    run(
      (
        List(
          StopReason.MaxTokens,
          StopReason.Other("refusal"),
        ),
        List(
          Stream(emit("a")),
          Stream(emit("a"), done),
        ),
      ).tupled
        .traverse_((stopped, calls) =>
          for
            (llm, _) <- streamer(calls ++ Stream(ended(stopped, Usage())))
            read     <- emitted(llm).flatMap(answer =>
              answer
                .value
                .attempt
                .compile
                .toList
                .product(answer.responses.attempt),
            )
          yield read match
            case (
                List(
                  Right(word),
                  Left(_: QueryError.Unreadable),
                ),
                Left(_: QueryError.Unreadable),
              ) => assertEquals(word, Word("a"))
            case other => fail(s"Not failed on $stopped: $other"),
        ),
    )

  test("a tool failing as it runs fails the stream and reply, untold"):
    val broken = RunnableTool[IO](
      Tool("look", "Looks up a word.", Json.obj()),
      _ => IO.raiseError(IllegalStateException("Broken.")),
    )
    run(
      for
        (llm, sent) <- streamer(Stream(emit("a"), look("b")) ++ toolStop)
        read        <- llm
          .agent(broken)
          .send[Stream[IO, Word]](Conversation.userSays("Translate."))
          .flatMap(answer =>
            answer
              .value
              .attempt
              .compile
              .toList
              .product(answer.responses.attempt),
          )
        conversations <- sent
      yield
        read match
          case (
              List(
                Right(word),
                Left(error: IllegalStateException),
              ),
              Left(same: IllegalStateException),
            ) =>
            assertEquals(word, Word("a"))
            assertEquals(error.getMessage, "Broken.")
            assertEquals(same.getMessage, "Broken.")
          case other => fail(s"Not failed: $other")
        assertEquals(conversations.size, 1),
    )

  test("a cancelled answer stops a tool running between its elements"):
    run(
      for
        started <- Deferred[IO, Unit]
        stopped <- Deferred[IO, Unit]
        waiting = RunnableTool[IO](
          Tool("look", "Looks up a word.", Json.obj()),
          _ =>
            (started.complete(()) *> IO.never[String]).onCancel(
              stopped.complete(()).void,
            ),
        )
        (llm, _) <- streamer(Stream(emit("a"), look("b")) ++ toolStop)
        answer   <- llm
          .agent(waiting)
          .send[Stream[IO, Word]](Conversation.userSays("Translate."))
        _     <- started.get
        _     <- answer.cancel
        _     <- stopped.get
        words <- answer.value.attempt.compile.toList
      yield words match
        case List(
            Right(word),
            Left(error: IllegalStateException),
          ) =>
          assertEquals(word, Word("a"))
          assert(
            error.getMessage.contains("cancelled"),
            error,
          )
        case other => fail(s"Not cancelled: $other"),
    )

  test("a stream written as JSON, not given through emit, is asked again"):
    run(
      for
        (llm, sent) <- streamer(
          written("""[{"text":"a"}]"""),
          Stream(emit("a"), done) ++ toolStop,
        )
        words         <- emitted(llm).flatMap(_.value.compile.toList)
        conversations <- sent
      yield
        assertEquals(words, List(Word("a")))
        assert(
          conversations(1).messages.last.text.contains("could not be read"),
          conversations(1),
        ),
    )

  test("a reply saying nothing, through emit or else, fails the stream"):
    run(
      for
        (llm, _) <- streamer(written(""))
        read     <- emitted(llm).flatMap(answer =>
          answer.value.compile.toList.attempt.product(answer.responses.attempt),
        )
      yield read match
        case (
            Left(error: QueryError.Unreadable),
            Left(_: QueryError.Unreadable),
          ) => assert(
            error.detail.contains("said nothing"),
            error.detail,
          )
        case other => fail(s"Not failed: $other"),
    )

  test("a stream given through emit is summed over every reply asked for"):
    run(
      for
        (llm, _) <- streamer(
          Stream(
            emit("a"),
            ended(
              StopReason.ToolCall,
              Usage(uncachedTokens = 3),
            ),
          ),
          Stream(ended(
            StopReason.Completed,
            Usage(uncachedTokens = 7, visibleTokens = 2),
          )),
        )
        answer    <- emitted(llm)
        usage     <- answer.usage
        responses <- answer.responses
      yield assertEquals(
        (usage, responses.size),
        (Usage(uncachedTokens = 10, visibleTokens = 2), 2),
      ),
    )

  test("a stream is asked for as a handle, and never read from JSON alone"):
    assertEquals(
      Schema[Stream[IO, Word]].json,
      Json.obj(
        "type"        -> "string".asJson,
        "description" -> "The handle of a stream of `Word`.".asJson,
      ),
    )
    // A type met again only through a stream is not within its own JSON.
    assertEquals(
      Schema[Limb].json.hcursor.downField("properties").keys.map(_.toList),
      Some(List("name", "limbs")),
    )
    intercept[UnsupportedOperationException](
      Schema[Stream[IO, Word]].encoder(Stream.emit(Word("a"))),
    )
    List(
      handle("w"),
      Json.arr(word("a")),
      "w".asJson,
    ).foreach(words =>
      assert(
        Schema[Page]
          .decoder
          .decodeJson(Json.obj("title" -> "Hi".asJson, "words" -> words))
          .isLeft,
        words,
      ),
    )

  test("the model is told how to emit, and of handles only where it has any"):
    run(
      for
        (llm, sent) <- streamer(
          Stream(done) ++ toolStop,
          Stream(emits("root", page("Hi", "w")), done) ++ toolStop,
        )
        // Given before its request is sent, so waited for to its end.
        _ <- llm.query.send[Stream[IO, Word]]("Translate.").flatMap(_.attempts)
        _ <- llm.query.send[Page]("Translate.").flatMap(_.attempts)
        conversations <- sent
      yield conversations.map(_.messages.last.text) match
        case List(flat, nested) =>
          assert(
            flat.startsWith("Translate.\n\nGive your answer"),
            flat,
          )
          assert(
            flat.contains("Your answer is the stream `root`"),
            flat,
          )
          assert(
            flat.contains("the schema titled `Word`"),
            flat,
          )
          assert(!flat.contains("handle"), flat)
          assert(
            nested.contains("as its one element"),
            nested,
          )
          assert(
            nested.contains("the schema titled `Page`"),
            nested,
          )
          assert(
            nested.contains("Where an element holds a stream's handle"),
            nested,
          )
          // The schema is in the tool alone.
          List(flat, nested).foreach(text => assert(!text.contains("{"), text))
        case other => fail(s"Not asked twice: $other"),
    )

  test("a request is what the user says, a conversation, or a lower layer's"):
    val person       = """{"name":"Ada","age":36}"""
    val conversation = Conversation.userSays("Invent a person.")
    val prompt       = PromptRequest(conversation)
    val query        = QueryRequest[Person](prompt)
    run(
      for
        (llm, sent) <- streamer(List.fill(12)(written(person, 8))*)
        prompted    <- List(
          llm.send("Invent a person."),
          llm.send(conversation),
          llm.send(prompt),
        ).sequence
        queried <- List(
          llm.query.send[Person]("Invent a person."),
          llm.query.send[Person](conversation),
          llm.query.send[Person](prompt),
          llm.query.send[Person](query),
        ).traverse(_.map(_.value))
        agent = llm.agent()
        acted <- List(
          agent.send[Person]("Invent a person."),
          agent.send[Person](conversation),
          agent.send[Person](prompt),
          agent.send[Person](query),
          agent.send[Person](AgentRequest[IO, Person](query)),
        ).traverse(_.map(_.value))
        conversations <- sent
      yield
        assertEquals(
          prompted.map(_.text),
          List.fill(3)(person),
        )
        assertEquals(
          queried ++ acted,
          List.fill(9)(Person("Ada", 36, None)),
        )
        // Each was sent what the user says, closed by the schema for a value.
        assertEquals(conversations.size, 12)
        assert(
          conversations.forall(
            _.messages
              .map(_.text)
              .headOption
              .exists(_.startsWith("Invent a person.")),
          ),
          conversations,
        ),
    )

  test("an agent's iterations are its rounds, each closed by the tools it ran"):
    run(
      for
        asked    <- Ref.of[IO, List[String]](Nil)
        (llm, _) <- streamer(
          Stream(look("Ada")) ++ toolStop,
          // Unreadable, so asked again within the round.
          written("Ada, 36."),
          written("""{"name":"Ada","age":36}"""),
        )
        answer <- llm
          .agent(dictionary(asked))
          .send[Person](Conversation.userSays("Invent a person."))
        rounds <- answer.iterations
        sizes  <- rounds.traverse(_.attempts.map(_.size))
        all    <- answer.responses
      yield
        assertEquals(answer.value, Person("Ada", 36, None))
        assertEquals(sizes, List(1, 2))
        assertEquals(
          rounds.map(_.value),
          List(None, Some(Person("Ada", 36, None))),
        )
        assertEquals(
          all.map(_.stopReason),
          List(
            StopReason.ToolCall,
            StopReason.Completed,
            StopReason.Completed,
          ),
        ),
    )
