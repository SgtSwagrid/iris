package com.alecdorrington.iris
package query

import cats.{Functor, MonadThrow}
import cats.syntax.all.*
import com.alecdorrington.iris.prompt.*
import com.alecdorrington.iris.workflow.Workflow
import io.circe.{Decoder, Json}
import io.circe.parser.parse
import scala.util.matching.Regex

/**
  * A value of a type as a [[QueryWorkflow]] gives it, read from what the model
  * wrote, alike for every type: the value, as soon as everything in it but its
  * streams is read, and every prompt the query took, once the last ends.
  *
  * @tparam F
  *   The effect type.
  *
  * @tparam A
  *   The type of the value.
  *
  * @param value
  *   The value read from the last response. A response asking for a tool the
  *   query does not run is asked again, as one that cannot be read is. Each
  *   `fs2.Stream` within it delivers its elements as the model gives them, each
  *   time it is read, from the first, and ends when the model says it is done,
  *   or else when the value's last response does.
  *
  * @param attempts
  *   Every response the query took, oldest first, once the last ends: the last
  *   is the one the value was read from, or for a value holding a stream, the
  *   one that ended it. Where a response cannot be read after the value was
  *   given, they fail as the value's streams do: with [[QueryError.Unreadable]]
  *   where what the model wrote cannot be read, and as the request fails where
  *   that fails partway.
  *
  * @param cancel
  *   Stops reading, where responses are still being read once the value was
  *   given, as they are for a type holding a stream: its streams, and its
  *   attempts, then fail with an `IllegalStateException`. Otherwise it does
  *   nothing, as does a cancel once the last response has ended.
  *
  * @param conversation
  *   The conversation as the model saw it last, with its last response, its
  *   instructions included, to go on from, once the last response ends.
  */
final case class QueryResponse[F[_], +A]
  (
    value: A,
    attempts: F[List[PromptResponse]],
    cancel: F[Unit],
    conversation: F[Conversation],
  ):

  /**
    * The token counts of every response the query took, together.
    *
    * @return
    *   An effect producing the counts, once the last response ends.
    */
  def usage(using Functor[F]): F[Usage] =
    attempts.map(_.foldLeft(Usage())(_ + _.usage))

  /**
    * What every response the query took cost, together.
    *
    * @return
    *   An effect producing the cost, once the last response ends, or `None`
    *   where any response has none, as from a model Iris does not list.
    */
  def cost(using Functor[F]): F[Option[Usd]] =
    attempts.map(_.traverse(_.cost).map(_.foldLeft(Usd.zero)(_ + _)))

/**
  * An error reading a value from what the model wrote.
  *
  * @param message
  *   The error's message.
  */
enum QueryError(message: String) extends Exception(message):

  /**
    * A response that could not be read as the value asked for: after the model
    * was told why as often as allowed, or at once where asking again could not
    * help, as for a response cut off at the token limit.
    *
    * @param detail
    *   The description of why the last response could not be read, as the model
    *   was told it, which may repeat what the response said, as a host's own
    *   refusal of a value may or a map's keys do, and so is kept out of the
    *   message.
    *
    * @param responses
    *   Every response asked for, in every round of tools, oldest first, with
    *   their usage, also kept out of the message.
    */
  case Unreadable
    (
      detail: String,
      responses: List[PromptResponse],
    )
    extends QueryError(
      s"The model's response could not be read as asked (attempts: ${ responses
          .size })",
    )

  /**
    * Why the model stopped writing the last response, as a response cut off at
    * the token limit is never read.
    *
    * @return
    *   The last response's stop reason, or `Unknown` where there was none.
    */
  def stopReason: StopReason = this match
    case Unreadable(_, responses) =>
      responses.lastOption.fold(StopReason.Unknown)(_.stopReason)

/**
  * The reading of a value from what the model writes, one way for every type:
  * the model is told the type's JSON Schema, and what it writes read as JSON
  * conforming to it, or answered with why it could not be and asked again.
  */
private[iris] object ValueReader:

  /** What the model is told of the form its response must take. */
  def schemaPrompt(schema: Schema[?]): String =
    "Reply with JSON alone, with no other text and no code fence, " +
      s"conforming to this JSON Schema:\n${ schema.json.noSpaces }"

  /** Refuses a limit below one. */
  def counted(most: Int): Either[IllegalArgumentException, Unit] = Either.cond(
    most >= 1,
    (),
    IllegalArgumentException(s"A limit of at least one is needed, not $most."),
  )

  /**
    * The conversation to send first: closing the user's last message with the
    * prompt, or else, after the model's or the tools', adding it in a message
    * of its own, so that the model answers afresh. One holding the prompt
    * already, as one a query goes on with after a round does, is sent as it is,
    * as is one no provider would answer, so that the provider refuses it before
    * any request.
    */
  def opening
    (
      conversation: Conversation,
      prompt: String,
    )
    : Conversation =
    if conversation.unanswerable.nonEmpty ||
      conversation.messages.exists(_.parts.contains(MessagePart.Text(prompt)))
    then conversation
    else
      conversation.messages.lastOption match
        case Some(Message.User(parts)) => conversation.copy(messages =
            conversation.messages.init :+
              Message.User(parts :+ MessagePart.Text(prompt)),
          )
        case _ => conversation.userSays(prompt)

  /**
    * A round of an ask.
    *
    * @param responses
    *   The responses the round took, oldest first, the last the one read.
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
    * What follows a response: its end, calls to answer, another attempt, or why
    * none.
    */
  enum Verdict[+V]:

    /** What the ask ends with. */
    case Answered(value: V)

    /**
      * Calls whose results are told in another round, in order: each with what
      * its reader told it already, or `None` for a tool to run.
      */
    case Called(told: List[(MessagePart.ToolCall, Option[String])])

    /** Another attempt within the round, the model told what was wrong. */
    case Again(why: String)

    /** Why the response cannot be read, where asking again could not help. */
    case Failed(why: String)

  /**
    * What differs between the kinds of value one loop asks for: how a request
    * is exchanged, reading what arrives as it does or once it is whole, and
    * what follows its response.
    *
    * @tparam P
    *   What the reader keeps from one exchange to the next.
    *
    * @tparam V
    *   What its ask ends with.
    */
  trait Reader[F[_], P, V]:

    /**
      * Sends a request, giving what the reader keeps after it and its response,
      * or none where it ended before saying it was over.
      */
    def exchange(request: PromptRequest, kept: P)
      : F[(P, Option[PromptResponse])]

    /**
      * What follows a response, the last of those its round has `sent`, in the
      * round of a number, the first being one.
      */
    def verdict
      (
        kept: P,
        sent: Vector[PromptResponse],
        round: Int,
      )
      : Verdict[V]

  /**
    * The reader of a type holding no stream, from whole responses: a value ends
    * the ask, a response that cannot be read is asked again while attempts are
    * left and asking could help, and calls are run where `runs` says all of
    * them are, in any round but the last allowed, and asked again otherwise.
    */
  private final class Whole[F[_] : Functor, A]
    (
      send: PromptRequest => F[PromptResponse],
      schema: Schema[A],
      attempts: Int,
      runs: List[MessagePart.ToolCall] => Boolean,
      maxIterations: Option[Int],
    )
    extends Reader[F, Unit, A]:

    override def exchange
      (request: PromptRequest, kept: Unit)
      : F[(Unit, Option[PromptResponse])] = send(request).map(kept -> _.some)

    override def verdict
      (
        kept: Unit,
        sent: Vector[PromptResponse],
        round: Int,
      )
      : Verdict[A] =
      val response                       = sent.last
      def again(why: String): Verdict[A] =
        if sent.size < attempts then Verdict.Again(why) else Verdict.Failed(why)
      if calledTools(response) then
        if !maxIterations.contains(round) && runs(response.toolCalls) then
          Verdict.Called(response.toolCalls.map(_ -> None))
        else again("It asked for a tool, which cannot be run here.")
      else
        hopeless(response).fold(
          read(schema, response).leftMap(stopped(response, _)) match
            case Right(value) => Verdict.Answered(value)
            case Left(why)    => again(why),
        )(Verdict.Failed(_))

  /**
    * Where an ask stands: the request to send next, the responses its round has
    * taken already, the rounds before it, and what its reader keeps.
    */
  private final case class Asking[P]
    (
      request: PromptRequest,
      sent: Vector[PromptResponse],
      done: Vector[Round],
      kept: P,
    )

  /**
    * Asks for a value of a type holding no stream, once each response is whole,
    * by the one loop ([[looped]]): it asks again while a response cannot be
    * read, `maxAttempts` times a round, and after the `tools` it runs, round
    * after round, `maxIterations` at most. The model is told the form its
    * response must take by `schemaPrompt`, or Iris's own words where there is
    * none. Gives the value with every round, oldest first.
    */
  def asked[F[_] : MonadThrow, A]
    (
      send: PromptRequest => F[PromptResponse],
      schema: Schema[A],
      request: PromptRequest,
      schemaPrompt: Option[String],
      maxAttempts: Int,
      tools: Toolbox[F],
      maxIterations: Option[Int],
    )
    : F[(A, List[Round])] = counted(maxAttempts).liftTo[F] *> looped(
    Whole(
      send,
      schema,
      maxAttempts,
      tools.runs,
      maxIterations,
    ),
    tools.run,
    request.copy(conversation =
      opening(
        request.conversation,
        schemaPrompt.getOrElse(ValueReader.schemaPrompt(schema)),
      ),
    ),
    (),
  )

  /**
    * The one loop every value is asked for by, whatever its reader: each
    * exchange is followed as the reader's verdict says, by the ask's end,
    * another attempt within the round, told what was wrong, or another round,
    * each call told its result, those the reader left to `run` run. Gives what
    * the ask ended with and every round, oldest first; a failure carries every
    * response of every round.
    */
  def looped[F[_] : MonadThrow, P, V]
    (
      reader: Reader[F, P, V],
      run: MessagePart.ToolCall => F[MessagePart.ToolResult],
      request: PromptRequest,
      kept: P,
    )
    : F[(V, List[Round])] = Workflow
    .loop(Workflow.of(attempt(reader, run)))
    .run(Asking(
      request,
      Vector.empty,
      Vector.empty,
      kept,
    ))

  /** Sends an ask's next request, and goes on as its reader says. */
  private def attempt[F[_] : MonadThrow, P, V]
    (
      reader: Reader[F, P, V],
      run: MessagePart.ToolCall => F[MessagePart.ToolResult],
    )
    (asking: Asking[P])
    : F[Either[Asking[P], (V, List[Round])]] = reader
    .exchange(asking.request, asking.kept)
    .flatMap:
      case (_, None) => unreadable(
          asking.done,
          asking.sent,
          "Its stream ended before it said it was over.",
        )
      case (kept, Some(response)) =>
        val sent  = asking.sent :+ response
        val round = Round(
          sent.toList,
          asking.request.conversation.modelSays(response),
        )
        val rounds = asking.done :+ round
        reader.verdict(kept, sent, rounds.size) match
          case Verdict.Answered(value) =>
            (value -> rounds.toList).asRight.pure[F]
          case Verdict.Called(told) => told
              .traverse:
                case (call, Some(said)) =>
                  MessagePart.ToolResult(call.id, call.tool, said).pure[F]
                case (call, None) => run(call)
              .map(results =>
                Asking(
                  onwards(
                    asking.request,
                    round.conversation,
                    results,
                  ),
                  Vector.empty,
                  rounds,
                  kept,
                ).asLeft,
              )
          case Verdict.Again(why) => Asking(
              asking
                .request
                .copy(conversation =
                  corrected(
                    asking.request.conversation,
                    response,
                    why,
                  ),
                ),
              sent,
              asking.done,
              kept,
            ).asLeft.pure[F]
          case Verdict.Failed(why) => unreadable(asking.done, sent, why)

  /** Fails with every response the rounds before took, and this one's. */
  private def unreadable[F[_] : MonadThrow, A]
    (
      done: Vector[Round],
      sent: Vector[PromptResponse],
      why: String,
    )
    : F[A] = QueryError
    .Unreadable(
      why,
      (done.flatMap(_.responses) ++ sent).toList,
    )
    .raiseError

  /**
    * The request a round is followed by: going on from the conversation it
    * ended with, the results of its calls told, and what lies before cached.
    */
  private def onwards
    (
      request: PromptRequest,
      conversation: Conversation,
      results: List[MessagePart.ToolResult],
    )
    : PromptRequest = request.copy(
    conversation = conversation.toolSays(results*),
    cacheAll = true,
  )

  /**
    * A value as a query gives it, its rounds' responses its attempts, and its
    * conversation the last round's.
    */
  def response[F[_] : Functor, A]
    (
      value: A,
      rounds: F[List[Round]],
      cancel: F[Unit],
    )
    : QueryResponse[F, A] = QueryResponse(
    value,
    rounds.map(_.flatMap(_.responses)),
    cancel,
    rounds.map(_.last.conversation),
  )

  /**
    * Whether a response asks for tools, by its calls or why it stopped, as
    * OpenAI says it stopped as usual for a call it was made to make. Calls
    * count only where it stopped as it would for them: one cut off at the token
    * limit may be cut short, and one the provider stopped, as on a refusal, is
    * no call.
    */
  def calledTools(response: PromptResponse): Boolean =
    response.stopReason == StopReason.ToolCall ||
    response.toolCalls.nonEmpty &&
    (response.stopReason == StopReason.Completed ||
    response.stopReason == StopReason.StopSequence)

  /** The value a response holds, or why it holds none. */
  def read[A]
    (
      schema: Schema[A],
      response: PromptResponse,
    )
    : Either[String, A] =
    parsed(response.text).flatMap(decoded(schema.decoder, _))

  /**
    * Why no reading of a response could be trusted, nor asking again help,
    * where none could: it was cut short, so that even what parses may be cut,
    * as `4` of `42`, stopped for a reason of the provider's, such as a refusal,
    * or said nothing. A response ended by a stop sequence is read, and if it
    * cannot be, asked for again, told so, as only Anthropic reports one.
    */
  def hopeless(response: PromptResponse): Option[String] = cut(response).orElse(
    Option.when(response.text.trim.isEmpty)("It said nothing."),
  )

  /** Why a response is not all the model meant to write, where it is not. */
  def cut(response: PromptResponse): Option[String] = response.stopReason match
    case StopReason.MaxTokens =>
      Some("It was cut off at the token limit before it was complete.")
    case StopReason.Other(reason) => Some(s"It stopped, as `$reason`.")
    case _                        => None

  /** Why a response could not be read, said to have ended at a stop sequence. */
  private def stopped(response: PromptResponse, why: String): String =
    if response.stopReason == StopReason.StopSequence then
      s"It stopped at a stop sequence. $why"
    else why

  /** The conversation gone on with a response, and why it could not be read. */
  def corrected
    (
      conversation: Conversation,
      response: PromptResponse,
      why: String,
    )
    : Conversation = (if response.text.trim.isEmpty then conversation
                      else conversation.modelSays(response.text)).userSays(
    s"That reply could not be read:\n$why\n\nReply again as asked.",
  )

  /**
    * The JSON of a response: the whole text, else what its last code fence
    * holds, as of a draft followed by an answer. A fence within a JSON string
    * is part of it.
    */
  private def parsed(text: String): Either[String, Json] =
    (text.trim :: fenced(text).toList)
      .map(parse)
      .collectFirst { case Right(json) => json }
      .toRight("It is not JSON.")

  /** What the last code fence holds, its language named or not. */
  private def fenced(text: String): Option[String] = fence
    .findAllMatchIn(text)
    .toList
    .lastOption
    .map(_.group(1))

  private val fence: Regex = """(?s)```(?:[\w-]+\s)?\s*(.*?)\s*```""".r

  /** Every failure of a decoder to read the JSON, as circe says it. */
  def decoded[A](decoder: Decoder[A], json: Json): Either[String, A] = decoder
    .decodeAccumulating(json.hcursor)
    .toEither
    .leftMap(_.map(_.getMessage).toList.mkString("\n"))
