package com.alecdorrington.iris
package query

import cats.Functor
import cats.effect.{Async, Deferred}
import cats.effect.syntax.all.*
import cats.syntax.all.*
import com.alecdorrington.iris.prompt.*
import fs2.Stream
import fs2.concurrent.SignallingRef
import io.circe.{Decoder, Json}
import io.circe.parser.parse
import scala.collection.mutable

/**
  * What an answer's streams have been given: each one's elements so far, by its
  * name, the streams that ended alone, and how the answer ended, once it has,
  * as every stream of it still going then does. Every element is kept for as
  * long as the answer is, so that a stream reads alike however often.
  */
private[iris] final case class Emitted
  (
    elements: Map[String, Vector[Any]] = Map.empty,
    closed: Set[String] = Set.empty,
    end: Option[Either[Throwable, Unit]] = None,
  ):

  def of(stream: String): Vector[Any] = elements.getOrElse(stream, Vector.empty)

  def fed(stream: String, element: Any): Emitted =
    copy(elements = elements.updated(stream, of(stream) :+ element))

  /** These ended, unless they have already. */
  def ended(outcome: Either[Throwable, Unit]): Emitted =
    if end.isDefined then this else copy(end = Some(outcome))

  /** Whether a stream takes no more, having ended alone or as the answer did. */
  def over(stream: String): Boolean = closed(stream) || end.isDefined

  /** What a stream fails with: what the answer did, unless it ended before. */
  def failure(stream: String): Option[Throwable] = end
    .flatMap(_.left.toOption)
    .filterNot(_ => closed(stream))

/**
  * What an answer's streams have been given, held in one cell, which the reader
  * of the answer's responses changes and its streams follow.
  */
private[iris] final class Emissions[F[_] : Async]
  (emitted: SignallingRef[F, Emitted]):

  def feed(stream: String, element: Any): F[Unit] =
    emitted.update(_.fed(stream, element))

  /** Ends one stream alone, the others going on. */
  def close(stream: String): F[Unit] =
    emitted.update(now => now.copy(closed = now.closed + stream))

  def end(outcome: Either[Throwable, Unit]): F[Unit] =
    emitted.update(_.ended(outcome))

  /**
    * The stream of a name: every element given it, from the first, however
    * often it is read, ending when it is closed, or else as the answer does.
    */
  def live(stream: String): Stream[F, Any] = emitted
    .discrete
    .takeThrough(!_.over(stream))
    .zipWithPrevious
    .flatMap((previous, now) =>
      Stream.emits(now.of(stream).drop(previous.fold(0)(_.of(stream).size))) ++
        Stream.fromOption(now.failure(stream)).flatMap(Stream.raiseError[F]),
    )

private[iris] object Emissions:

  def apply[F[_] : Async]: F[Emissions[F]] = SignallingRef
    .of[F, Emitted](Emitted())
    .map(new Emissions(_))

/**
  * The reading of a value holding a stream, which the model gives a piece at a
  * time through two tools of Iris's own. Each call of `emit` names a stream and
  * gives its next elements, each whole JSON: first `root`, whose elements are
  * the answer's own where it is a stream, and otherwise the answer alone. A
  * stream within an element is written as a handle, a name of the model's
  * choosing, to which later calls then emit. The answer is given as soon as
  * `root` is, and each stream fed as its calls arrive, in a fiber of its own,
  * round after round, the tools the model asks for between them run. A call of
  * `done` naming a stream ends that one alone, and the answer is over once a
  * response asking for nothing more calls `done` naming none, or leaves no
  * stream going, or the model stops calling tools.
  */
private[iris] final class Emitter[F[_] : Async, A]
  (
    prompt: PromptService[F],
    schema: Schema[A],
    asked: PromptRequest,
    run: MessagePart.ToolCall => F[MessagePart.ToolResult],
    attempts: Int,
    maxIterations: Option[Int],
    emissions: Emissions[F],
    ended: Deferred[
      F,
      Either[Throwable, List[Emitter.Round]],
    ],
  ):

  /**
    * How far the answer has come: the streams that take elements, by name, each
    * with its elements' schema, those that have ended, the elements taken, and
    * the refusals in a row since the last.
    */
  private final case class Progress
    (
      named: Map[String, Schema[?]],
      closed: Set[String] = Set.empty,
      taken: Int = 0,
      wrong: Int = 0,
    ):

    /** This with a stream ended, taking no more. */
    def closing(stream: String): Progress = copy(
      named = named - stream,
      closed = closed + stream,
    )

    /** Whether the model has begun its answer, by an element or an end. */
    def begun: Boolean = taken > 0 || closed.nonEmpty

    /** This after a call that could not be taken. */
    def mistaken: Progress = copy(wrong = wrong + 1)

  /**
    * One response's calls, as they arrive: what the model is told of each, or
    * `None` for a tool to run, whether a call of Iris's own in it was refused,
    * after which every later one is too, so that elements arrive in order, and
    * whether it called [[Emitter.done]] naming no stream.
    */
  private final case class Turn
    (
      told: Vector[(MessagePart.ToolCall, Option[String])] = Vector.empty,
      refused: Boolean = false,
      done: Boolean = false,
    ):

    def said(call: MessagePart.ToolCall, word: String): Turn =
      copy(told = told :+ (call -> Some(word)))

    /** This with a call refused, told why. */
    def refusing(call: MessagePart.ToolCall, why: String): Turn =
      said(call, why).copy(refused = true)

    /** Whether it leaves nothing to run or give again. */
    def settled: Boolean = !refused && told.forall(_._2.isDefined)

  /**
    * The answer: the stream `root` itself where it is one, given at once, and
    * otherwise the one element of `root`, once it is emitted.
    */
  def answer: F[A] =
    if schema.streamed then
      ValueReader
        .decoded(
          schema.reading((name, _) => Right(emissions.live(name))),
          Json.fromString(Schema.handle + Emitter.root),
        )
        .leftMap(IllegalStateException(_))
        .liftTo[F]
    else
      emissions
        .live(Emitter.root)
        .head
        .compile
        .lastOrError
        .map(_.asInstanceOf[A])

  /** Every round the answer took, oldest first, once the last ends. */
  def rounds: F[List[Emitter.Round]] = ended.get.rethrow

  /** Asks round after round, failing the answer where it cannot go on. */
  def read: F[Unit] = round(
    asked,
    Progress(Map(Emitter.root -> Emitter.rooted(schema))),
    Vector.empty,
    Vector.empty,
  ).handleErrorWith(failed(_).uncancelable)
    .onCancel(failed(
      IllegalStateException("The answer was cancelled before its reply ended."),
    ))

  /**
    * Sends a round's request, reading each call as it arrives, then goes on as
    * its response says, after those the round has `sent` already and the rounds
    * `done`.
    */
  private def round
    (
      request: PromptRequest,
      progress: Progress,
      sent: Vector[PromptResponse],
      done: Vector[Emitter.Round],
    )
    : F[Unit] = prompt
    .stream(request)
    .evalMapAccumulate((progress, Turn())):
      case (
          (progress, turn),
          PromptEvent.Written(
            PromptEvent.Part.Call(id, tool, signature),
            arguments,
          ),
        ) => called(
          progress,
          turn,
          MessagePart.ToolCall(id, tool, arguments, signature),
        ).map(_ -> none[PromptResponse])
      case (state, PromptEvent.Ended(response)) => (state -> response.some)
          .pure[F]
      case (state, _) => (state -> none[PromptResponse]).pure[F]
    .compile
    .last
    .flatMap:
      case Some(((progress, turn), Some(response))) => turned(
          request,
          progress,
          turn,
          sent :+ response,
          done,
        )
      case _ => unreadable(
          done,
          sent,
          "Its stream ended before it said it was over.",
        )

  /** Reads a call as it arrives, feeding the elements it emits. */
  private def called
    (
      progress: Progress,
      turn: Turn,
      call: MessagePart.ToolCall,
    )
    : F[(Progress, Turn)] = call.tool match
    case Emitter.name if turn.refused =>
      (progress, turn.said(call, Emitter.skipped)).pure[F]
    case Emitter.name => emitted(progress, call).map:
        case (progress, None)      => (progress, turn.said(call, Emitter.taken))
        case (progress, Some(why)) =>
          (progress.mistaken, turn.refusing(call, why))
    case Emitter.done if turn.refused =>
      (progress, turn.said(call, Emitter.skipped)).pure[F]
    case Emitter.done => Emitter.ending(call.arguments) match
        case Right(None) =>
          (progress, turn.said(call, Emitter.unfinished).copy(done = true))
            .pure[F]
        case Right(Some(stream)) => closed(progress, stream) match
            case Right(progress) => emissions
                .close(stream)
                .as((progress, turn.said(call, Emitter.taken)))
            case Left(why) => (progress.mistaken, turn.refusing(call, why))
                .pure[F]
        case Left(why) => (progress.mistaken, turn.refusing(call, why)).pure[F]
    case _ => (progress, turn.copy(told = turn.told :+ (call -> None))).pure[F]

  /**
    * The progress once a stream is said to have ended, or why it cannot be: a
    * stream no handle names yet, or `root` before it has the answer, where the
    * answer is no stream itself.
    */
  private def closed
    (progress: Progress, stream: String)
    : Either[String, Progress] =
    if progress.closed(stream) then Right(progress)
    else if !progress.named.contains(stream) then Left(Emitter.unnamed(stream))
    else if stream == Emitter.root && !schema.streamed then
      Left(Emitter.unfinished)
    else Right(progress.closing(stream))

  /**
    * Feeds a call's elements to the stream it names, in order, up to the first
    * that cannot be read, giving why where one cannot, or none of them can.
    */
  private def emitted
    (
      progress: Progress,
      call: MessagePart.ToolCall,
    )
    : F[(Progress, Option[String])] = Emitter
    .emission(call.arguments)
    .flatMap((stream, elements) =>
      progress
        .named
        .get(stream)
        .toRight(
          if progress.closed(stream) then Emitter.over(stream)
          else Emitter.unnamed(stream),
        )
        .map((stream, _, elements)),
    )
    .fold(
      why => (progress, why.some).pure[F],
      (stream, element, elements) =>
        elements
          .zipWithIndex
          .foldLeftM((progress, none[String])):
            case ((progress, None), (json, index)) => read(
                element,
                json,
                progress.named.keySet ++ progress.closed,
              ).fold(
                why => (progress, Emitter.refused(index, why).some).pure[F],
                (value, named) =>
                  emissions
                    .feed(stream, value)
                    .as(took(progress, stream, named) -> None),
              )
            case (refused, _) => refused.pure[F],
    )

  /**
    * An element read from its JSON, each stream in it one of this answer's,
    * under the name its handle gives, which no other stream may have, with each
    * of those names and its elements' schema. The names are gathered as the
    * decoder meets them, as a circe decoder gives a value alone.
    */
  private def read
    (
      element: Schema[?],
      json: Json,
      taken: Set[String],
    )
    : Either[String, (Any, Map[String, Schema[?]])] =
    val named = mutable.Map.empty[String, Schema[?]]
    def opened(name: String, of: Schema[?]): Either[String, Any] =
      if taken(name) || named.contains(name) then Left(Emitter.renamed(name))
      else
        named += name -> of
        Right(emissions.live(name))
    ValueReader.decoded(element.reading(opened), json).map(_ -> named.toMap)

  /**
    * The progress once a stream takes an element naming more: an answer that is
    * no stream itself is the one element `root` takes, which then ends.
    */
  private def took
    (
      progress: Progress,
      stream: String,
      named: Map[String, Schema[?]],
    )
    : Progress =
    val rest =
      if stream == Emitter.root && !schema.streamed then
        progress.closing(stream)
      else progress
    rest.copy(
      named = rest.named ++ named,
      taken = rest.taken + 1,
      wrong = 0,
    )

  /**
    * Goes on from a round's response as it and its calls say: failing, ending
    * the answer, asking again for one not begun, or telling each call its
    * result, the tools asked for run, in a round more.
    */
  private def turned
    (
      request: PromptRequest,
      progress: Progress,
      turn: Turn,
      sent: Vector[PromptResponse],
      done: Vector[Emitter.Round],
    )
    : F[Unit] =
    val response     = sent.last
    val conversation = request.conversation.modelSays(response)
    val rounds       = done :+ Emitter.Round(sent.toList, conversation)
    val silent       = turn.told.isEmpty
    // Over where it said so, its answer given, or left no stream going.
    val ends = turn.settled &&
      (turn.done && (schema.streamed || progress.taken > 0) ||
      progress.named.isEmpty)
    Option
      .when(progress.wrong >= attempts)(Emitter.hopeless(progress.wrong))
      .orElse(ValueReader.cut(response))
      .orElse(
        Option
          .when(silent && !progress.begun)(
            ValueReader
              .hopeless(response)
              .orElse(Option.when(sent.size >= attempts)(Emitter.unanswered)),
          )
          .flatten,
      )
      .orElse(
        Option.when(!silent && !ends && maxIterations.contains(rounds.size))(
          s"It was still calling tools after ${ rounds.size } rounds.",
        ),
      ) match
        case Some(why) => unreadable(done, sent, why)
        case None if ends || silent && progress.begun => finished(rounds)
        case None if silent                           =>
          round(
            request.copy(conversation =
              ValueReader.corrected(
                request.conversation,
                response,
                Emitter.unanswered,
              ),
            ),
            progress,
            sent,
            done,
          )
        case None => turn
            .told
            .traverse:
              case (call, Some(said)) =>
                MessagePart.ToolResult(call.id, call.tool, said).pure[F]
              case (call, None) => run(call)
            .flatMap(results =>
              round(
                request.copy(
                  conversation = conversation.toolSays(results*),
                  cacheAll = true,
                ),
                progress,
                Vector.empty,
                rounds,
              ),
            )

  /** Fails with every response the rounds before took, and this one's. */
  private def unreadable
    (
      done: Vector[Emitter.Round],
      sent: Vector[PromptResponse],
      why: String,
    )
    : F[Unit] = QueryError
    .Unreadable(
      why,
      (done.flatMap(_.responses) ++ sent).toList,
    )
    .raiseError

  /** Ends the answer's streams, and its rounds. */
  private def finished(rounds: Vector[Emitter.Round]): F[Unit] =
    emissions.end(Right(())) *> ended.complete(Right(rounds.toList)).void

  /** Fails the answer's streams, and its rounds. */
  private def failed(error: Throwable): F[Unit] = ended.complete(Left(error)) *>
    emissions.end(Left(error))

private[iris] object Emitter:

  /**
    * A round of an emitted answer.
    *
    * @param responses
    *   The responses the round took, oldest first, the last the one whose calls
    *   were read.
    *
    * @param conversation
    *   The conversation as the model saw it, with that last response.
    */
  final case class Round
    (
      responses: List[PromptResponse],
      conversation: Conversation,
    )

  /**
    * An emitted answer, as it is being read.
    *
    * @param value
    *   The answer, its streams fed as the model emits to them.
    *
    * @param rounds
    *   Every round the answer took, oldest first, once the last ends.
    *
    * @param cancel
    *   Stops reading the answer, failing its streams and rounds.
    */
  final case class Reading[F[_], A]
    (
      value: A,
      rounds: F[List[Round]],
      cancel: F[Unit],
    ):

    /** The answer as a query gives it, its rounds' responses its attempts. */
    def response(using Functor[F]): QueryResponse[F, A] = QueryResponse(
      value,
      rounds.map(_.flatMap(_.responses)),
      cancel,
      rounds.map(_.last.conversation),
    )

  /**
    * Asks for a value holding a stream through `emit`, given as soon as all of
    * it but its streams is, its rounds asked in a fiber of its own, which stops
    * early only where the request, or its value, is cancelled. The `tools` are
    * offered beside Iris's own, and a call of any other tool answered by `run`.
    */
  def read[F[_] : Async, A]
    (
      prompt: PromptService[F],
      schema: Schema[A],
      request: QueryRequest[A],
      tools: List[Tool],
      run: MessagePart.ToolCall => F[MessagePart.ToolResult],
      maxAttempts: Int,
      maxIterations: Option[Int],
    )
    : F[Reading[F, A]] =
    val attempts = request.maxAttempts.getOrElse(maxAttempts)
    val offered  = tools ++ Emitter.tools(schema)
    val asked    = request
      .prompt
      .copy(
        conversation = ValueReader.opening(
          request.prompt.conversation,
          request.instructions.getOrElse(Emitter.prompt(schema)),
        ),
        tools = offered,
      )
    (ValueReader.counted(attempts) *> unclaimed(request.prompt.tools, offered))
      .liftTo[F] *> (Emissions[F], Deferred[F, Either[Throwable, List[Round]]])
        .mapN(Emitter(
          prompt,
          schema,
          asked,
          run,
          attempts,
          maxIterations,
          _,
          _,
        ))
        .flatMap(started)

  /**
    * Starts an emitter reading, giving its answer once it has one: started and
    * watched at once, so that no cancel falls between.
    */
  private def started[F[_] : Async, A]
    (emitter: Emitter[F, A])
    : F[Reading[F, A]] = Async[F].uncancelable(poll =>
    emitter
      .read
      .start
      .flatMap(reading =>
        poll(emitter.answer)
          .onCancel(reading.cancel)
          .map(Reading(_, emitter.rounds, reading.cancel)),
      ),
  )

  /**
    * The name of the tool through which an answer holding a stream is given,
    * each call of it giving a stream its next elements, so that each arrives as
    * soon as it is written, and the model may call other tools between them;
    * [[done]] is that through which the model says it has given the last, so
    * that the response saying so ends the answer.
    */
  val name: String = "emit"

  /**
    * The name of the tool through which the model says a stream has been given
    * its last element, or, naming none, that every stream has.
    */
  val done: String = "done"

  /**
    * The name of the stream every answer begins with: the answer itself where
    * it is a stream, and otherwise a stream of the answer alone.
    */
  val root: String = "root"

  /** What the model is told of elements read. */
  val taken: String = "ok"

  /**
    * What the model is told of a call of [[done]] in a response after which the
    * answer goes on, as it also called other tools, gave an element that could
    * not be read, or has yet to give its answer.
    */
  val unfinished: String =
    "Not taken, as this reply also called other tools, gave an element that " +
      s"could not be read, or has yet to emit to `$root`: call `$done` again " +
      "once every element has been emitted."

  /** What the model is told of an element that could not be read. */
  def refused(index: Int, why: String): String =
    s"The element at index $index could not be read, though any before it " +
      s"were taken:\n$why\n\nEmit it again, as it should be, and the elements " +
      "after it, in order."

  /** What the model is told of a call after one refused in its response. */
  val skipped: String =
    "Not read, as an element before it could not be: emit again from that one."

  /** What the model is told of a stream no handle names yet. */
  def unnamed(stream: String): String =
    s"There is no stream named `$stream` yet: emit the element holding its " +
      s"handle, \"${ Schema.handle }$stream\", before its own."

  /** What the model is told of elements for a stream that has ended. */
  def over(stream: String): String =
    s"The stream `$stream` has ended, so takes no more elements."

  /** What the model is told of a handle naming a stream as another does. */
  def renamed(stream: String): String =
    s"The name `$stream` is another stream's already: give every stream a " +
      "handle of its own"

  /** What the model is told of a call of `emit` whose arguments are wrong. */
  val garbled: String =
    "Its arguments could not be read: give `stream`, the name of a stream, " +
      "and `elements`, an array of its next elements."

  /** What the model is told of a call of [[done]] whose arguments are wrong. */
  val misdone: String =
    "Its arguments could not be read: give `stream`, the name of the stream " +
      "that has ended, or nothing once every stream has."

  /** What a response giving no answer is told, and fails as. */
  val unanswered: String = s"It gave no answer through the `$name` tool."

  /** Why an answer whose emissions are refused time after time fails. */
  def hopeless(times: Int): String =
    s"It emitted an element that could not be read $times times in a row."

  /**
    * The schema of each element of `root`: of the answer's own elements where
    * it is a stream, and otherwise of the answer.
    */
  def rooted(schema: Schema[?]): Schema[?] = schema
    .elements
    .headOption
    .filter(_ => schema.streamed)
    .getOrElse(schema)

  /** What the model is told of the form its answer must take. */
  def prompt(schema: Schema[?]): String =
    val element = rooted(schema)
    s"Give your answer only through the `$name` tool, writing no other text. " +
      (if schema.streamed then
         s"Your answer is the stream `$root`: emit its elements to it, in " +
           "order, each JSON"
       else
         s"First emit your answer to the stream `$root`, as its one " +
           "element, JSON") +
      s" conforming to this JSON Schema:\n${ element.json.noSpaces }\n" +
      Option
        .when(element.gradual)(
          "Wherever the schema has a `stream`, write a handle in its place: " +
            s"a string of `${ Schema.handle }` and a name of your choosing, " +
            "which no other stream of your answer has, as " +
            s"\"${ Schema.handle }words\". Then emit that stream's elements " +
            "to that name, in order, each conforming to the schema its " +
            "`stream` gives. A stream takes elements only once the element " +
            "holding its handle has been emitted. As soon as a stream has " +
            s"its last element, call `$done` with its name, so that it ends " +
            "before the rest of your answer does. ",
        )
        .orEmpty +
      "Emit each element as soon as you can, calling any other tool only " +
      "when the next element needs it. You may give several elements in a " +
      "call, and make several calls at once. Once every element of every " +
      s"stream has been emitted, call `$done`, naming no stream, in that same " +
      "reply, then stop."

  /**
    * Refuses, beside `emit`, a tool for the host to run, as an answer already
    * given could not end at its call, and a tool of its name or [[done]]'s,
    * which the model could not tell from them, among those `offered`.
    */
  def unclaimed
    (
      requested: List[Tool],
      offered: List[Tool],
    )
    : Either[IllegalArgumentException, Unit] =
    if requested.nonEmpty then
      Left(IllegalArgumentException(
        s"A tool cannot be offered for the host to run where an answer holding a stream is given through `$name`, as the answer could not end at its call: give it to an agent to run.",
      ))
    else
      List(name, done)
        .find(reserved => offered.count(_.name == reserved) != 1)
        .map(reserved =>
          IllegalArgumentException(
            s"A tool named `$reserved` cannot be run where an answer holding a stream is given through one of that name.",
          ),
        )
        .toLeft(())

  /**
    * The tools: this, taking a stream's name and its next elements, each an
    * element of one of the answer's streams, then [[done]], taking the name of
    * a stream that has ended, or nothing once every stream has. The elements'
    * schema is as a provider's tool takes one, with no keyword of Iris's own, a
    * stream within an element being its handle, a string.
    */
  def tools(schema: Schema[?]): List[Tool] =
    val json = plain(
      Schema.any((rooted(schema) :: schema.elements).distinctBy(_.name.full)),
    )
    List(
      Tool(
        name,
        "Gives a stream of your answer its next elements, in order.",
        Json
          .obj(
            "type"       -> Json.fromString("object"),
            "properties" -> Json.obj(
              "stream" -> Json.obj(
                "type"        -> Json.fromString("string"),
                "description" -> Json.fromString(
                  s"The stream's name: `$root`, or a handle's, without its " +
                    s"`${ Schema.handle }`.",
                ),
              ),
              "elements" -> Json.obj(
                "type"  -> Json.fromString("array"),
                "items" -> json.mapObject(_.remove("$defs")),
              ),
            ),
            "required" -> Json.arr(
              Json.fromString("stream"),
              Json.fromString("elements"),
            ),
          )
          .deepMerge(
            json
              .hcursor
              .downField("$defs")
              .focus
              .fold(Json.obj())(defs => Json.obj("$defs" -> defs)),
          ),
      ),
      Tool(
        done,
        "Says that a stream of your answer has been given its last element, or, naming none, that every stream has.",
        Json.obj(
          "type"       -> Json.fromString("object"),
          "properties" -> Json.obj(
            "stream" -> Json.obj(
              "type"        -> Json.fromString("string"),
              "description" -> Json.fromString(
                "The name of the stream that has ended, as `emit` takes it. " +
                  "Leave it out once every stream has.",
              ),
            ),
          ),
        ),
      ),
    )

  /** A schema with each stream in it left as its handle, a string alone. */
  private def plain(schema: Json): Json = schema
    .mapArray(_.map(plain))
    .mapObject(members =>
      (if members("type").contains(Json.fromString("string")) then
         members.remove("stream")
       else members).mapValues(plain),
    )

  /**
    * The stream a call of `emit` names, by its name or its handle, and the
    * elements it gives it, or why it gives none.
    */
  def emission(arguments: String): Either[String, (String, List[Json])] = parse(
    arguments,
  ).toOption.flatMap(_.as(using emitting).toOption).toRight(garbled)

  private val emitting: Decoder[(String, List[Json])] =
    Decoder.forProduct2("stream", "elements")(
      (stream: String, elements: List[Json]) =>
        stream.stripPrefix(Schema.handle) -> elements,
    )

  /**
    * The stream a call of [[done]] says has ended, by its name or its handle,
    * `None` where it names none, so says every stream has, or why it says
    * neither.
    */
  def ending(arguments: String): Either[String, Option[String]] =
    parse(arguments)
      .toOption
      .flatMap(_.hcursor.get[Option[String]]("stream").toOption)
      .map(_.map(_.stripPrefix(Schema.handle)).filter(_.nonEmpty))
      .toRight(misdone)

  /** What a call of a tool no one runs is told. */
  def unknown(call: MessagePart.ToolCall): MessagePart.ToolResult = MessagePart
    .ToolResult(
      call.id,
      call.tool,
      s"No tool is named `${ call.tool }`.",
    )
