package com.alecdorrington.iris
package agent

import cats.{Applicative, MonadThrow}
import cats.effect.Async
import cats.syntax.all.*
import com.alecdorrington.iris.prompt.*
import com.alecdorrington.iris.query.*
import scala.Conversion.into
import scala.compiletime.summonInline

/**
  * A request for a value of a type, with tools run wherever the model asks for
  * them, until it gives the value.
  *
  * @tparam F
  *   The effect type, in which the tools run.
  *
  * @tparam A
  *   The type of the value.
  *
  * @param query
  *   The query each round sends.
  *
  * @param tools
  *   The tools to offer the model and run, or `None` for the service's
  *   [[AgentConfig.tools]].
  *
  * @param maxIterations
  *   The most rounds to run, or `None` for the service's
  *   [[AgentConfig.maxIterations]].
  */
final case class AgentRequest[F[_], A]
  (
    query: QueryRequest[A],
    tools: Option[List[RunnableTool[F]]] = None,
    maxIterations: Option[Int] = None,
  )

object AgentRequest:

  /**
    * A request of a query, with the service's tools.
    *
    * @tparam F
    *   The effect type.
    *
    * @tparam A
    *   The type of the value.
    *
    * @return
    *   The conversion of a query to a request of it.
    */
  given fromQuery[F[_], A]: Conversion[QueryRequest[A], AgentRequest[F, A]] =
    AgentRequest(_)

  /**
    * A request of a prompt, with the service's tools.
    *
    * @tparam F
    *   The effect type.
    *
    * @tparam A
    *   The type of the value.
    *
    * @return
    *   The conversion of a prompt to a request of it.
    */
  given fromPrompt[F[_], A]: Conversion[PromptRequest, AgentRequest[F, A]] =
    prompt => AgentRequest(QueryRequest(prompt))

  /**
    * A request of a conversation, with the service's tools.
    *
    * @tparam F
    *   The effect type.
    *
    * @tparam A
    *   The type of the value.
    *
    * @return
    *   The conversion of a conversation to a request of it.
    */
  given fromConversation[F[_], A]
    : Conversion[Conversation, AgentRequest[F, A]] =
    conversation => AgentRequest(QueryRequest(PromptRequest(conversation)))

  /**
    * A request of one message of the user's, saying a value as its [[Content]]
    * says it, with the service's tools.
    *
    * @tparam F
    *   The effect type.
    *
    * @tparam A
    *   The type of the value asked for.
    *
    * @tparam B
    *   The type of the value said.
    *
    * @return
    *   The conversion of a value to a request of it.
    */
  inline given fromContent[F[_], A, B]: Conversion[B, AgentRequest[F, A]] =
    said(summonInline[Content[B]])

  private def said[F[_], A, B]
    (content: Content[B])
    : Conversion[B, AgentRequest[F, A]] =
    value => AgentRequest(QueryRequest(PromptRequest.said(content)(value)))

/**
  * The settings every [[AgentRequest]] to a service takes, unless it sets its
  * own.
  *
  * @tparam F
  *   The effect type, in which the tools run.
  *
  * @param tools
  *   The tools to offer the model and run.
  *
  * @param maxIterations
  *   The most rounds to run, each a query of its own, or `None` for as many as
  *   the model asks for. In the last, the model is asked for the value, its
  *   calls asked again as a query asks again after any.
  *
  * @param maxAttempts
  *   The most prompts to send for the value in each round, the first included,
  *   unless the request's query sets its own.
  */
final case class AgentConfig[F[_]]
  (
    tools: List[RunnableTool[F]] = List.empty,
    maxIterations: Option[Int] = None,
    maxAttempts: Int = QueryConfig().maxAttempts,
  )

/**
  * A value of a type as an [[AgentService]] gives it, alike for every type: the
  * value, as soon as everything in it but its streams is read, and every round
  * it took, once the last ends.
  *
  * @tparam F
  *   The effect type.
  *
  * @tparam A
  *   The type of the value.
  *
  * @param value
  *   The value read from the last response. A response asking for a tool the
  *   service was not given, or for any in the last round allowed, is asked
  *   again, as a query asks again after one it cannot read.
  *
  * @param iterations
  *   Every round the request took, oldest first, once the last ends: each a
  *   query's responses up to and including one asking for tools, and the last
  *   those the value was read from.
  *
  * @param cancel
  *   Stops reading the last response, as [[QueryResponse.cancel]] does.
  */
final case class AgentResponse[F[_], +A]
  (
    value: A,
    iterations: F[List[QueryResponse[F, Any]]],
    cancel: F[Unit],
  ):

  /**
    * Every response the request took, oldest first, once the last ends.
    *
    * @return
    *   An effect producing every round's responses, in order.
    */
  def responses(using cats.Monad[F]): F[List[PromptResponse]] = iterations
    .flatMap(_.flatTraverse(_.attempts))

  /**
    * The token counts of every response the request took, together.
    *
    * @return
    *   An effect producing the counts, once the last response ends.
    */
  def usage(using cats.Monad[F]): F[Usage] =
    responses.map(_.foldLeft(Usage())(_ + _.usage))

  /**
    * What every response the request took cost, together.
    *
    * @return
    *   An effect producing the cost, once the last response ends, or `None`
    *   where any response has none, as from a model Iris does not list.
    */
  def cost(using cats.Monad[F]): F[Option[Usd]] =
    responses.map(_.traverse(_.cost).map(_.foldLeft(Usd.zero)(_ + _)))

/**
  * A value of a type, with tools run wherever the model asks for them, as
  * [[RunnableTool]]s say, until it gives the value. Each round asks again with
  * the tools' results, and closes its request with a cache breakpoint, so that
  * the rounds before it are read from the cache. A value holding a stream
  * arrives through two tools of Iris's own, `emit` and `done`, as a query's
  * does, so that the model may call tools between its elements. The rounds are
  * as many as the model asks for unless [[AgentConfig.maxIterations]] caps
  * them, so that a budget on the prompt service bounds what they spend. A
  * service is made from the prompt service it asks through, as
  * `prompt.agent(tools*)`, and reads its value as a query does.
  *
  * @tparam F
  *   The effect type.
  */
trait AgentService[F[_]]:

  /**
    * Asks for a value of a type, running tools as the model asks.
    *
    * @tparam A
    *   The type of the value.
    *
    * @param request
    *   The request: an agent's, a query, a prompt, a conversation, or what the
    *   user says.
    *
    * @return
    *   An effect producing the value, once all of it but its streams is read,
    *   with every round it took.
    */
  def send[A : Schema](request: into[AgentRequest[F, A]])
    : F[AgentResponse[F, A]]

extension [F[_] : Async](prompt: PromptService[F])

  /**
    * Runs tools for the requests asked through this prompt service.
    *
    * @param tools
    *   The tools to offer the model and run.
    *
    * @return
    *   A service asking through this one, running the tools.
    */
  def agent(tools: RunnableTool[F]*): AgentService[F] =
    agent(AgentConfig(tools.toList))

  /**
    * Runs tools for the requests asked through this prompt service.
    *
    * @param config
    *   The settings every request takes, unless it sets its own.
    *
    * @return
    *   A service asking through this one, running the tools.
    */
  def agent(config: AgentConfig[F]): AgentService[F] =
    PromptAgentService(prompt, config)

/** An [[AgentService]] asking through a prompt service, round after round. */
private[iris] final class PromptAgentService[F[_] : Async]
  (
    prompt: PromptService[F],
    config: AgentConfig[F],
  )
  extends AgentService[F]:

  override def send[A : Schema as A]
    (request: into[AgentRequest[F, A]])
    : F[AgentResponse[F, A]] =
    val tools = Toolbox(request.tools.getOrElse(config.tools))
    val most  = request.maxIterations.orElse(config.maxIterations)
    most.traverse_(ValueReader.counted).liftTo[F] *>
      (if A.gradual then
         Emitter
           .read(
             prompt,
             A,
             request.query,
             tools.offered(Nil),
             tools.run,
             config.maxAttempts,
             most,
           )
           .map(PromptAgentService.emitted)
       else
         PromptAgentService.rounds(
           PromptQueryService.read[F, A, Option[A]](
             prompt,
             A,
             _,
             config.maxAttempts,
             _,
           ),
           tools,
           request.query,
           most,
         ))

private[iris] object PromptAgentService:

  /** An emitted answer as an agent gives it, each round a query's. */
  def emitted[F[_] : Applicative, A]
    (reading: Emitter.Reading[F, A])
    : AgentResponse[F, A] = AgentResponse(
    reading.value,
    reading
      .rounds
      .map(_.map(round =>
        QueryResponse(
          None,
          round.responses.pure[F],
          Applicative[F].unit,
          round.conversation.pure[F],
        ),
      )),
    reading.cancel,
  )

  /**
    * Runs the rounds of an agent's request: a query sent, the tools it asks for
    * run, and the query sent again, going on from it with their results, until
    * the model gives its value. A call of a tool not in the box, or of any in
    * the last round allowed, is asked again, as a query asks again after any.
    * Each round after the first caches the whole conversation, so that the next
    * reads the rounds before it from the cache and writes only its own. It
    * needs no more than `MonadThrow`, so that tests may run it in `SyncIO`.
    */
  def rounds[F[_] : MonadThrow, A]
    (
      send: (
        QueryRequest[A],
        ValueReader.Outcomes[A, Option[A]],
      ) => F[QueryResponse[F, Option[A]]],
      tools: Toolbox[F],
      asked: QueryRequest[A],
      maxIterations: Option[Int],
    )
    : F[AgentResponse[F, A]] =
    def round
      (
        request: QueryRequest[A],
        done: Vector[QueryResponse[F, Any]],
      )
      : F[AgentResponse[F, A]] =
      val last = maxIterations.contains(done.size + 1)
      send(
        request,
        ValueReader.Outcomes(
          Some(_),
          calls => Option.when(!last && tools.runs(calls))(None),
        ),
      ).flatMap: response =>
        val rounds = done :+ response
        response.value match
          case Some(value) => AgentResponse(
              value,
              rounds.toList.pure[F],
              response.cancel,
            ).pure[F]
          case None => (
              response.attempts.map(_.last.toolCalls).flatMap(tools.ran),
              response.conversation,
            ).flatMapN((results, conversation) =>
              round(
                onwards(request, conversation, results),
                rounds,
              ),
            )
    round(offered(tools, asked), Vector.empty)

  /** The query offering the box's tools, beside those it offers already. */
  def offered[F[_], A]
    (
      tools: Toolbox[F],
      asked: QueryRequest[A],
    )
    : QueryRequest[A] = asked.copy(prompt =
    asked.prompt.copy(tools = tools.offered(asked.prompt.tools)),
  )

  /** The query going on from a conversation with the tools' results. */
  def onwards[A]
    (
      request: QueryRequest[A],
      conversation: Conversation,
      results: List[MessagePart.ToolResult],
    )
    : QueryRequest[A] = request.copy(prompt =
    request
      .prompt
      .copy(
        conversation = conversation.toolSays(results*),
        cacheAll = true,
      ),
  )
