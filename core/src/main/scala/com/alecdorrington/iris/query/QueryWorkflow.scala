package com.alecdorrington.iris
package query

import cats.effect.Async
import cats.syntax.all.*
import com.alecdorrington.iris.prompt.*
import com.alecdorrington.iris.workflow.Workflow
import scala.Conversion.into

/**
  * A workflow of one step, a query: the model asked for a value of any type
  * with a [[Schema]], `String` included, read from what it writes, alike for
  * every type. The model is told the type's JSON Schema, closing the
  * conversation's last message of the user's, once, and what it writes is read
  * as JSON conforming to it. A response that cannot be read is followed by why,
  * and the model asked again, until one can be or the attempts run out, but not
  * where asking again could not help: a response cut off at the token limit,
  * stopped for a reason of the provider's, such as a refusal, or saying
  * nothing. A response asking for a tool is asked again too, unless the query
  * runs it ([[withTools]]): the model is then told its output and asked to go
  * on, round after round, until it gives the value. A value holding an
  * `fs2.Stream` is given a piece at a time instead, through two tools of Iris's
  * own, `emit` and `done`: the value as soon as all of it but its streams is
  * given, and each stream's elements as the model emits them. A query is made
  * from the prompt service it sends through, as `prompt.query[B]`, and each
  * setting gives a copy of it with that set.
  *
  * {{{
  * case class Person(name: String, age: Int)
  *
  * prompt.query[Person].run("Invent a person.").map(_.value)
  * }}}
  *
  * @tparam F
  *   The effect type.
  *
  * @tparam A
  *   The type of the input: a [[com.alecdorrington.iris.prompt.PromptRequest]],
  *   so a conversation or what the user says, unless [[withInput]] names
  *   another.
  *
  * @tparam B
  *   The type of the value asked for.
  */
final class QueryWorkflow[F[_] : Async, A, B] private (
  prompt: PromptService[F],
  schema: Schema[B],
  said: A => PromptRequest,
  settings: QueryWorkflow.Settings[F],
) extends Workflow[F, A, QueryResponse[F, B]]:

  /**
    * Asks for the value.
    *
    * @param input
    *   The input, said after the query's context.
    *
    * @return
    *   An effect producing the value, once all of it but its streams is read,
    *   with every response it took.
    */
  override def run(input: into[A]): F[QueryResponse[F, B]] =
    reading(said(input).after(settings.context)).map(_.response)

  /**
    * Asks for the value alone, without the responses it took.
    *
    * @return
    *   A workflow producing the value, once all of it but its streams is read.
    */
  def value: Workflow[F, A, B] = map(_.value)

  /**
    * Gives the query tools to run: each is offered to the model and run
    * wherever the model asks for it, the model then told its output and asked
    * to go on, each such round a request of its own.
    *
    * @param tools
    *   The tools the query runs, in place of any it had.
    *
    * @return
    *   A copy of this query running the tools.
    */
  def withTools(tools: RunnableTool[F]*): QueryWorkflow[F, A, B] =
    having(settings.copy(tools = tools.toList))

  /**
    * Limits the requests sent for a value that cannot be read: three unless
    * set. With tools run, each round has as many attempts of its own.
    *
    * @param most
    *   The most requests, the first included, at least one.
    *
    * @return
    *   A copy of this query asking no more often.
    */
  def withMaxAttempts(most: Int): QueryWorkflow[F, A, B] =
    having(settings.copy(maxAttempts = most))

  /**
    * Limits the rounds of tools run, which are as many as the model asks for
    * unless set: in the last round allowed, no tool is run, so the model is
    * asked for the value instead, and a value holding a stream fails.
    *
    * @param most
    *   The most rounds, the last included, at least one.
    *
    * @return
    *   A copy of this query running no more rounds.
    */
  def withMaxIterations(most: Int): QueryWorkflow[F, A, B] =
    having(settings.copy(maxIterations = most.some))

  /**
    * Tells the model what form its response must take in the host's own words,
    * in place of Iris's, which ask for JSON of the schema, or for a type
    * holding a stream, to give it through `emit`.
    *
    * @param words
    *   The words, which close the user's last message.
    *
    * @return
    *   A copy of this query telling the model so.
    */
  def withSchemaPrompt(words: String): QueryWorkflow[F, A, B] =
    having(settings.copy(schemaPrompt = words.some))

  /**
    * Opens every request the same way: each input is said after the context's
    * conversation, and takes its instructions and settings (its token limit,
    * its effort, its tools for the host to run) wherever the input has none of
    * its own.
    *
    * @param opening
    *   The request every input follows: a prompt, a conversation, or what the
    *   user says first.
    *
    * @return
    *   A copy of this query opening so, in place of any context it had.
    */
  def withContext(opening: into[PromptRequest]): QueryWorkflow[F, A, B] =
    having(settings.copy(context = opening))

  /**
    * Takes a value of another type as the input, said as one message of the
    * user's as its [[Content]] says it, as JSON where it has a schema: what
    * lets this query follow a step giving that type.
    *
    * @tparam C
    *   The type of the input.
    *
    * @return
    *   A copy of this query taking that input.
    */
  def withInput[C : Content as C]: QueryWorkflow[F, C, B] = new QueryWorkflow(
    prompt,
    schema,
    PromptRequest.said(C).apply,
    settings,
  )

  /**
    * Carries a conversation through the query, as a chat does: the input is
    * said after the conversation so far, which stands in place of the context's
    * own, and the value comes with the conversation as the model saw it last,
    * its response included, to hand to the next turn. A value holding a stream
    * is given once its last response ends, as the conversation is.
    *
    * @return
    *   A workflow from the conversation so far and an input to the conversation
    *   gone on and the value.
    */
  def withHistory: Workflow[F, (Conversation, A), (Conversation, B)] = turn =>
    val (history, input) = turn: (Conversation, A)
    having(settings.copy(context = continued(history)))
      .run(input)
      .flatMap(response => response.conversation.tupleRight(response.value))

  /** The context with a conversation so far in place of its own. */
  private def continued(history: Conversation): PromptRequest = settings
    .context
    .copy(conversation =
      history.copy(instructions =
        history.instructions.orElse(settings.context.conversation.instructions),
      ),
    )

  private def having
    (settings: QueryWorkflow.Settings[F])
    : QueryWorkflow[F, A, B] = new QueryWorkflow(prompt, schema, said, settings)

  /**
    * Asks a request for the value: a type holding a stream as the model emits
    * it, by [[Emitter]], and any other from whole responses, by one loop.
    */
  private def reading(request: PromptRequest): F[Emitter.Reading[F, B]] =
    val tools = Toolbox(settings.tools)
    settings.maxIterations.traverse_(ValueReader.counted).liftTo[F] *>
      (if schema.gradual then
         Emitter.read(
           prompt,
           schema,
           request,
           settings.schemaPrompt,
           tools.offered(Nil),
           tools.run,
           settings.maxAttempts,
           settings.maxIterations,
         )
       else
         ValueReader
           .asked(
             prompt.send(_),
             schema,
             request.copy(tools = tools.offered(request.tools)),
             settings.schemaPrompt,
             settings.maxAttempts,
             ValueReader.Runner(
               tools.runs,
               tools.ran(_),
               settings.maxIterations,
             ),
           )
           .map((value, rounds) =>
             Emitter.Reading(value, rounds.pure[F], Async[F].unit),
           ))

object QueryWorkflow:

  /** The most requests a query sends for a value, unless it is told. */
  private[iris] val maxAttempts: Int = 3

  /** What a query is set to: `withX` sets each. */
  private[query] final case class Settings[F[_]]
    (
      context: PromptRequest = PromptRequest(Conversation()),
      tools: List[RunnableTool[F]] = List.empty[RunnableTool[F]],
      maxAttempts: Int = QueryWorkflow.maxAttempts,
      maxIterations: Option[Int] = None,
      schemaPrompt: Option[String] = None,
    )

  /**
    * Creates a query sending through a prompt service, with no tools, three
    * attempts and no context.
    *
    * @tparam F
    *   The effect type.
    *
    * @tparam B
    *   The type of the value asked for.
    *
    * @param prompt
    *   The prompt service to send through.
    *
    * @return
    *   A query asking for the value through the prompt service.
    */
  def apply[F[_] : Async, B : Schema as B]
    (prompt: PromptService[F])
    : QueryWorkflow[F, PromptRequest, B] =
    new QueryWorkflow(prompt, B, identity, Settings[F]())

extension [F[_] : Async](prompt: PromptService[F])

  /**
    * Asks for values of a type through this prompt service.
    *
    * @tparam B
    *   The type of the value asked for.
    *
    * @return
    *   A query asking for the value through this service.
    */
  def query[B : Schema]: QueryWorkflow[F, PromptRequest, B] =
    QueryWorkflow(prompt)
