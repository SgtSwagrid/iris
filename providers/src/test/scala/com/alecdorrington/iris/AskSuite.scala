package com.alecdorrington.iris

import cats.effect.{Ref, SyncIO}
import com.alecdorrington.example.{Colour, Person}
import com.alecdorrington.iris.Fixtures.{
  askWhole, config, json, prompting, streamed, totals,
}
import com.alecdorrington.iris.anthropic.*
import com.alecdorrington.iris.api.*
import com.alecdorrington.iris.gemini.*
import com.alecdorrington.iris.openai.*
import com.alecdorrington.iris.prompt.*
import com.alecdorrington.iris.query.*
import fs2.Stream
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import scala.util.control.NonFatal
import sttp.client4.StringBody
import sttp.client4.impl.cats.CatsMonadError
import sttp.client4.testing.{BackendStub, ResponseStub}

class AskSuite extends FunSuite:

  private val asking = "Invent a person."

  private val prompt = Conversation.userSays(asking)

  private val ada = Person("Ada", 36, None)

  private val adaJson = """{"name":"Ada","age":36}"""

  private val instructions = ValueReader.schemaPrompt(Schema[Person])

  /** Anthropic's answer of the text, stopping as said, costing as said. */
  private def said
    (
      text: String,
      stop: String = "end_turn",
      cost: Option[(Int, Int)] = None,
    )
    : String = Json
    .obj(
      "content" -> Json.arr(Json.obj(
        "type" -> "text".asJson,
        "text" -> text.asJson,
      )),
      "stop_reason" -> stop.asJson,
      "usage"       ->
        cost
          .map((input, output) =>
            Json.obj(
              "input_tokens"  -> input.asJson,
              "output_tokens" -> output.asJson,
            ),
          )
          .asJson,
    )
    .dropNullValues
    .noSpaces

  /** A client answering each request as `answer` does its messages. */
  private def client(answer: List[Message] => String): PromptService[SyncIO] =
    prompting(
      BackendStub(CatsMonadError[SyncIO]())
        .whenAnyRequest
        .thenRespondF(request =>
          request.body match
            case StringBody(sent, _, _) => SyncIO(ResponseStub.adjust(streamed(
                Anthropic,
                answer(messages(json(sent))),
              )))
            case _ => SyncIO.raiseError(Exception("No JSON was sent.")),
        ),
    )

  /** A message of the user's, of text alone. */
  private def user(text: String): Message =
    Message.User(List(MessagePart.Text(text)))

  /** The messages Anthropic was sent, each of text alone. */
  private def messages(body: Json): List[Message] = body
    .hcursor
    .get[List[Json]]("messages")
    .toOption
    .get
    .map(message =>
      val said = message.hcursor.get[String]("content").getOrElse("")
      if message.hcursor.get[String]("role").contains("user") then user(said)
      else Message.Model(List(MessagePart.Text(said))),
    )

  /** The answer an ask gives, or why it gave none. */
  private def asked[A : Schema]
    (
      client: PromptService[SyncIO],
      attempts: Int = QueryWorkflow.maxAttempts,
    )
    : Either[Throwable, A] = client
    .askWhole[A](prompt, attempts = attempts)
    .map(_._1)
    .attempt
    .unsafeRunSync()

  test("a typed answer is read from the json the model answers with"):
    assertEquals(
      asked[Person](client(_ => said(adaJson))),
      Right(ada),
    )

  test("the schema closes the user's message, as a paragraph of its own"):
    assert(instructions.contains(Schema[Person].json.noSpaces))
    val told = client(sent =>
      if sent == List(user(s"$asking\n\n$instructions")) then said(adaJson)
      else said("Not told."),
    )
    assertEquals(
      asked[Person](told, attempts = 1),
      Right(ada),
    )

  test("a conversation the assistant ended is followed by the instructions"):
    val conversation = Conversation()
      .userSays("Invent a person.")
      .modelSays("Let me think.")
    val told = client(sent =>
      if sent.lastOption.contains(user(instructions)) then said(adaJson)
      else said("Not told."),
    )
    assertEquals(
      told
        .askWhole[Person](conversation, attempts = 1)
        .map(_._1)
        .attempt
        .unsafeRunSync(),
      Right(ada),
    )

  /** The person read from a reply at the first attempt, or why none was. */
  private def read(written: String): Either[String, Person] =
    asked[Person](client(_ => said(written)), attempts = 1)
      .left
      .map:
        case QueryError.Unreadable(detail, _) => detail
        case other                            => other.toString

  test("JSON is read from the whole reply, else its last fence, and no other"):
    List(
      s"```json\n$adaJson\n```" -> Right(ada),
      s"```json $adaJson```"    -> Right(ada),
      s"```$adaJson```"         -> Right(ada),
      // Prose around a fence is no matter.
      s"Here it is:\n```json\n$adaJson\n```\nI hope it helps." -> Right(ada),
      // A fence within a JSON string is part of it, not the answer.
      """{"name":"```Ada```","age":36}""" ->
        Right(Person("```Ada```", 36, None)),
      // Of two fences, the last is the answer.
      (s"Draft:\n```json\n{\"name\":\"Bea\",\"age\":1}\n```\n" +
        s"Final:\n```json\n$adaJson\n```") -> Right(ada),
      // JSON amid prose, with no fence, is not read.
      s"Here it is: $adaJson. I hope it helps." -> Left("It is not JSON."),
    ).foreach((written, answer) => assertEquals(read(written), answer, written))

  test("an unreadable reply is followed by why, and the model asked again"):
    val corrected = client: sent =>
      val again = sent.drop(1) match
        case List(
            Message.Model(reply),
            Message.User(why),
          ) => reply == List(MessagePart.Text("Ada, 36.")) &&
          Message
            .User(why)
            .text
            .startsWith("That reply could not be read:\nIt is not JSON")
        case _ => false
      if again then said(adaJson) else said("Ada, 36.")
    assertEquals(asked[Person](corrected), Right(ada))

  test("the last unreadable reply fails the ask, keeping every reply"):
    // Text is no exception: unquoted, it is not JSON.
    asked[String](client(_ => said("Paris"))) match
      case Left(QueryError.Unreadable(detail, answers)) =>
        assertEquals(answers.size, 3)
        assertEquals(detail, "It is not JSON.")
        assertEquals(
          answers.map(_.text),
          List.fill(3)("Paris"),
        )
      case other => fail(s"Expected the ask to be unreadable, not $other.")

  test(
    "why a reply could not be read is circe's, in full, kept from the message",
  ):
    List[(String, Either[Throwable, ?], List[String], Option[String])](
      (
        "a field of the wrong type",
        asked[Person](
          client(_ => said("""{"name":"Ada","age":"thirty-six"}""")),
          1,
        ),
        List(".age"),
        Some("thirty-six"),
      ),
      // The model is told of every field that could not be read.
      (
        "two fields unread",
        asked[Person](client(_ => said("""{"name":1}""")), 1),
        List(".name", ".age"),
        None,
      ),
      // A map's keys may be told the model, but stay out of the message.
      (
        "a map's key",
        asked[Map[String, Int]](
          client(_ => said("""{"secret":"x"}""")),
          1,
        ),
        List(".secret"),
        Some("secret"),
      ),
      (
        "a number out of range",
        asked[Int](client(_ => said("3000000000")), 1),
        List("Expected an integer that fits in Int"),
        None,
      ),
      (
        "a number not whole",
        asked[Int](client(_ => said("3.5")), 1),
        List("Expected a whole number"),
        None,
      ),
    ).foreach: (row, result, told, withheld) =>
      result match
        case Left(failure @ QueryError.Unreadable(detail, _)) =>
          told.foreach(field =>
            assert(
              detail.contains(field),
              s"$row: $detail",
            ),
          )
          withheld.foreach(value =>
            assert(
              !failure.getMessage.contains(value),
              s"$row: ${ failure.getMessage }",
            ),
          )
        case other =>
          fail(s"Expected the ask to be unreadable ($row), not $other.")

  test("a reply no reading of which could be trusted fails at once"):
    val cut = "It was cut off at the token limit before it was complete."
    List(
      // What parses of a reply cut off may itself be cut, as 4 of 42.
      ("a number cut off", said("4", "max_tokens"), cut),
      // A call cut off at the token limit is cut off, not a call.
      (
        "a call cut off",
        """{"content":[{"type":"tool_use","id":"call_1","name":"weather",
        "input":{"city":"Zu"}}],"stop_reason":"max_tokens"}""",
        cut,
      ),
      (
        "a refusal",
        said("I would rather not.", "refusal"),
        "It stopped, as `refusal`.",
      ),
      // A reply of nothing is never asked for again as it was.
      ("nothing", said(""), "It said nothing."),
    ).foreach: (row, answer, detail) =>
      try failsAtOnceAs[Int](answer, detail)
      catch
        case NonFatal(failure) => fail(
            s"$row: ${ failure.getMessage }",
            failure,
          )

  private val calling = """{"content":[{"type":"text","text":"Let me look."},
    {"type":"tool_use","id":"call_1","name":"weather","input":{"city":"Zug"}}],
    "stop_reason":"tool_use"}"""

  /** OpenAI's call it was made to make, though it says it stopped as ever. */
  private val forced = """{"choices":[{"message":{"content":null,"tool_calls":[
    {"id":"call_1","type":"function",
     "function":{"name":"weather","arguments":"{}"}}]},
    "finish_reason":"stop"}]}"""

  test("an unreadable reply's error says why the model stopped"):
    client(_ => said("[1, 2", stop = "max_tokens"))
      .askWhole[List[Int]](prompt)
      .attempt
      .unsafeRunSync() match
        case Left(error: QueryError.Unreadable) =>
          assertEquals(error.stopReason, StopReason.MaxTokens)
        case other => fail(s"Not unreadable: $other")

  test("calls in a reply the provider stopped are no calls, but a stop"):
    failsAtOnceAs[Person](
      """{"content":[{"type":"tool_use","id":"call_1","name":"weather",
        "input":{}}],"stop_reason":"refusal"}""",
      "It stopped, as `refusal`.",
    )

  test("a reply asking for a tool is asked again, as a query runs none"):
    // Told why, the model answers.
    val told = client(sent =>
      if sent.lastOption.exists(_.text.contains("It asked for a tool")) then
        said(adaJson)
      else calling,
    )
    assertEquals(
      told
        .askWhole[Person](prompt)
        .map((value, responses) => (value, responses.size))
        .attempt
        .unsafeRunSync(),
      Right((ada, 2)),
    )
    // A call OpenAI said it stopped as usual for is a call all the same, and
    // one made every time fails the ask as any reply unread does.
    answering(OpenAiModel.Gpt5, forced)
      .askWhole[Person](prompt)
      .attempt
      .unsafeRunSync() match
        case Left(QueryError.Unreadable(detail, responses)) =>
          assertEquals(
            detail,
            "It asked for a tool, which cannot be run here.",
          )
          assertEquals(
            responses.map(_.toolCalls.map(_.tool)),
            List.fill(3)(List("weather")),
          )
        case other => fail(s"Expected the call to be asked again, not $other.")

  test("a reply ended by a stop sequence is asked for again, told so"):
    val stopped = client: sent =>
      val told = sent.lastOption.map(_.text).getOrElse("")
      if told.contains("It stopped at a stop sequence. It is not JSON") then
        said(adaJson)
      else said("Ada, 36", "stop_sequence")
    assertEquals(asked[Person](stopped), Right(ada))

  test("an ask of no attempts is refused before any request"):
    val never = client(_ => throw AssertionError("A request was made."))
    assert(
      asked[Person](never, attempts = 0) match
        case Left(_: IllegalArgumentException) => true
        case _                                 => false,
    )

  test("text is asked for as JSON, as every type is"):
    val schema = ValueReader.schemaPrompt(Schema[String])
    assert(
      schema.endsWith("""{"type":"string"}"""),
      schema,
    )
    val told = client(sent =>
      if sent == List(user(s"$asking\n\n$schema")) then said("\"Ada, 36.\"")
      else said("Not told."),
    )
    assertEquals(
      asked[String](told, attempts = 1),
      Right("Ada, 36."),
    )

  test("a value asked about is sent as json, followed by the instructions"):
    val told = client(sent =>
      if sent == List(user(s"$adaJson\n\n$instructions")) then said(adaJson)
      else said("Not told."),
    )
    assertEquals(
      told
        .askWhole[Person](Conversation.userSays(ada))
        .map(_._1)
        .attempt
        .unsafeRunSync(),
      Right(ada),
    )

  test("a typed answer may be of any type with a schema"):
    val colours = client(_ => said("""["Red","Blue"]"""))
    assertEquals(
      asked[List[Colour]](colours),
      Right(List(Colour.Red, Colour.Blue)),
    )
    assertEquals(
      asked[Int](client(_ => said("42"))),
      Right(42),
    )

  test("every ask gives every response, its usage and cost theirs together"):
    val corrected = client(sent =>
      if sent.size > 1 then said(adaJson, cost = Some((20, 5)))
      else said("Ada, 36.", cost = Some((10, 2))),
    )
    val (value, responses) = corrected.askWhole[Person](prompt).unsafeRunSync()
    assertEquals(value, ada)
    assertEquals(
      responses,
      List(
        PromptResponse(
          text = "Ada, 36.",
          stopReason = StopReason.Completed,
          usage = Usage(uncachedTokens = 10, visibleTokens = 2),
          // Claude Haiku 4.5's $1 and $5 per million tokens.
          cost = Some(Usd(BigDecimal("0.00002"))),
        ),
        PromptResponse(
          text = adaJson,
          stopReason = StopReason.Completed,
          usage = Usage(uncachedTokens = 20, visibleTokens = 5),
          cost = Some(Usd(BigDecimal("0.000045"))),
        ),
      ),
    )
    assertEquals(
      totals(responses),
      (
        Usage(uncachedTokens = 30, visibleTokens = 7),
        Some(Usd(BigDecimal("0.000065"))),
      ),
    )
    // A tool asked for on a later attempt is asked again, every attempt's usage
    // summed.
    val withUsage = """{"content":[{"type":"tool_use","id":"call_1",
      "name":"weather","input":{}}],"stop_reason":"tool_use",
      "usage":{"input_tokens":20,"output_tokens":5}}"""
    val later     = client(sent =>
      if sent.lastOption.exists(_.text.contains("It asked for a tool")) then
        said(adaJson, cost = Some((5, 1)))
      else if sent.size > 1 then withUsage
      else said("Ada, 36.", cost = Some((10, 2))),
    )
    assertEquals(
      later
        .askWhole[Person](prompt)
        .map((value, responses) =>
          (value, responses.size, totals(responses)._1),
        )
        .attempt
        .unsafeRunSync(),
      Right((ada, 3, Usage(uncachedTokens = 35, visibleTokens = 8))),
    )
    // An attempt reporting no usage adds none.
    val partly = client(sent =>
      if sent.size > 1 then said(adaJson, cost = Some((20, 5)))
      else said("Ada, 36."),
    )
    assertEquals(
      partly
        .askWhole[Person](prompt)
        .map((_, responses) => totals(responses))
        .attempt
        .unsafeRunSync(),
      Right((
        Usage(uncachedTokens = 20, visibleTokens = 5),
        Some(Usd(BigDecimal("0.000045"))),
      )),
    )
    // Usage adds up count by count, and so do its totals.
    val sum = Usage(1, 2, 3, 4, 5, 6, 7) + Usage(10, 20, 30, 40, 50, 60, 70)
    assertEquals(sum, Usage(11, 22, 33, 44, 55, 66, 77))
    assertEquals(
      (sum.inputTokens, sum.cachedTokens, sum.outputTokens),
      (11 + 22 + 33 + 44 + 55, 22 + 55, 66 + 77),
    )

  test("a wrapper around the service sees every attempt"):
    val corrected =
      client(sent => if sent.size > 1 then said(adaJson) else said("Ada, 36."))
    val counted =
      for
        sent <- Ref.of[SyncIO, Int](0)
        counting: PromptService[SyncIO] = request =>
          Stream.exec(sent.update(_ + 1)) ++ corrected.stream(request)
        (value, _) <- counting.askWhole[Person](prompt)
        total      <- sent.get
      yield (value, total)
    assertEquals(counted.unsafeRunSync(), (ada, 2))

  /** A client failing the test if it is ever asked to send. */
  private def never: PromptService[SyncIO] =
    client(_ => throw AssertionError("A request was made."))

  test(
    "a conversation in which the user says nothing is refused before any request",
  ):
    for (conversation, why) <- List(
        Conversation() -> "it has no messages",
        Conversation().withInstructions("Answer in French.") ->
          "it has no messages",
        Conversation().userSays(MessagePart.CacheBreakpoint) ->
          "one of its messages says nothing",
        // Not the last message alone: any of them saying nothing.
        Conversation().userSays(MessagePart.CacheBreakpoint).userSays("Hi") ->
          "one of its messages says nothing",
        Conversation().modelSays("Bonjour.") -> "the user says nothing in it",
      )
    do
      assertEquals(
        never.askWhole[String](conversation).attempt.unsafeRunSync(),
        Left(PromptError.Unsendable("Anthropic", why)),
        conversation,
      )

  /** Whether a reply fails an ask of a type at once. */
  private def failsAtOnceAs[A : Schema](answer: String, detail: String): Unit =
    asked[A](client(_ => answer)) match
      case Left(QueryError.Unreadable(said, answers)) =>
        assertEquals((said, answers.size), (detail, 1))
      case other => fail(s"Expected the ask to fail at once, not $other.")

  test("the request after a tool's result carries it, then the instructions"):
    val calling  = MessagePart.ToolCall("call_1", "weather", "{}")
    val answered = Conversation()
      .userSays("What is the weather?")
      .modelSays(PromptResponse(
        "",
        StopReason.ToolCall,
        toolCalls = List(calling),
      ))
      .toolSays(MessagePart.ToolResult("call_1", "weather", "Snowing."))
    val checked = prompting(
      BackendStub(CatsMonadError[SyncIO]())
        .whenAnyRequest
        .thenRespondF(request =>
          request.body match
            case StringBody(sent, _, _) =>
              val last  = json(sent).hcursor.downField("messages").downN(2)
              val kinds = last
                .downField("content")
                .as[List[Json]]
                .map(_.flatMap(_.hcursor.get[String]("type").toOption))
              val told = last
                .downField("content")
                .downN(1)
                .get[String]("text")
                .exists(_.contains("Reply with JSON alone"))
              SyncIO(ResponseStub.adjust(streamed(
                Anthropic,
                if kinds == Right(List("tool_result", "text")) && told then
                  said("\"Snowing in Zug.\"")
                else said("Not told."),
              )))
            case _ => SyncIO.raiseError(Exception("No JSON was sent.")),
        ),
    )
    assertEquals(
      checked
        .askWhole[String](answered, attempts = 1)
        .map(_._1)
        .attempt
        .unsafeRunSync(),
      Right("Snowing in Zug."),
    )

  /** Where each block marked for the cache lies: its message, and itself. */
  private def marks(body: Json): List[(Int, Int)] =
    for
      (message, at) <- body
        .hcursor
        .get[List[Json]]("messages")
        .toOption
        .toList
        .flatten
        .zipWithIndex
      (block, index) <- message
        .hcursor
        .get[List[Json]]("content")
        .toOption
        .toList
        .flatten
        .zipWithIndex if block.hcursor.downField("cache_control").succeeded
    yield at -> index

  test("each request after a round of tools closes with a breakpoint alone"):
    val look = RunnableTool[SyncIO](
      Tool("look", "Looks a word up.", Json.obj()),
      _ => SyncIO.pure("Found."),
    )
    val calling = Json
      .obj(
        "content" -> Json.arr(Json.obj(
          "type"  -> "tool_use".asJson,
          "id"    -> "call_1".asJson,
          "name"  -> "look".asJson,
          "input" -> Json.obj(),
        )),
        "stop_reason" -> "tool_use".asJson,
      )
      .noSpaces
    // The host's breakpoints mark the first blocks, then the newest end of
    // the rounds and what follows them, the round's results and then why its
    // reply could not be read, where Anthropic has room.
    List(1, Anthropic.maxBreakpoints).foreach: own =>
      val prompt = Conversation.userSays(
        (1 to own)
          .toList
          .flatMap(n =>
            List(
              MessagePart.Text(s"Part $n."),
              MessagePart.CacheBreakpoint,
            ),
          ) :+ MessagePart.Text(asking)*,
      )
      val host                              = (0 until own).toList.map(0 -> _)
      def ending(at: Int): List[(Int, Int)] = Option
        .when(own < Anthropic.maxBreakpoints)(at -> 0)
        .toList
      val asked =
        for
          bodies <- Ref.of[SyncIO, List[Json]](Nil)
          client = prompting(
            BackendStub(CatsMonadError[SyncIO]())
              .whenAnyRequest
              .thenRespondF(request =>
                request.body match
                  case StringBody(sent, _, _) =>
                    val body    = json(sent)
                    val written = body.hcursor.get[List[Json]]("messages") match
                      case Right(List(_))       => calling
                      case Right(List(_, _, _)) => said("Ada, 36.")
                      case _                    => said(adaJson)
                    bodies
                      .update(_ :+ body)
                      .as(ResponseStub.adjust(streamed(Anthropic, written)))
                  case _ => SyncIO.raiseError(Exception("No JSON was sent.")),
              ),
          )
          answer <- client.askWhole[Person](prompt, tools = List(look))
          sent   <- bodies.get
        yield answer._1 -> sent.map(marks)
      assertEquals(
        asked.unsafeRunSync(),
        (ada, List(host, host ++ ending(2), host ++ ending(4))),
        own,
      )

  test("a query's last round allowed asks for its value, running no tool"):
    val asked =
      for
        ran <- Ref.of[SyncIO, Int](0)
        weather = RunnableTool[SyncIO](
          Tool(
            "weather",
            "Says the weather.",
            Json.obj(),
          ),
          _ => ran.update(_ + 1).as("Sunny."),
        )
        answer <- client(_ => calling)
          .askWhole[Person](
            prompt,
            tools = List(weather),
            rounds = Some(3),
          )
          .attempt
        runs <- ran.get
      yield (
        answer
          .left
          .toOption
          .collect:
            case QueryError.Unreadable(detail, responses) =>
              (detail, responses.size),
        runs,
      )
    // Two rounds run the tool; the third asks again after each call, and a
    // model that only ever calls one fails as one that cannot be read does,
    // with every response of every round: two, then three attempts.
    assertEquals(
      asked.unsafeRunSync(),
      (Some(("It asked for a tool, which cannot be run here.", 5)), 2),
    )

  /** A client of a provider answering every request with the body. */
  private def answering
    (model: ProviderModel, body: String)
    : PromptService[SyncIO] = prompting(
    BackendStub(CatsMonadError[SyncIO]())
      .whenAnyRequest
      .thenRespond(ResponseStub.adjust(streamed(model.provider, body))),
    model,
  )

  test("every provider's reply is asked for and read alike"):
    val written = adaJson.asJson.noSpaces
    val openAi = s"""{"choices":[{"message":{"content":$written},
      "finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":3}}"""
    val gemini = s"""{"candidates":[{"content":{"parts":[{"text":$written}]},
      "finishReason":"STOP"}],
      "usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":3}}"""
    for (model, body, cost) <- List(
        (OpenAiModel.Gpt5, openAi, "0.00003625"),
        (GeminiModel.Gemini2_5Flash, gemini, "0.000009"),
      )
    do
      assertEquals(
        answering(model, body).askWhole[Person](prompt).attempt.unsafeRunSync(),
        Right(
          ada -> List(PromptResponse(
            adaJson,
            StopReason.Completed,
            Usage(uncachedTokens = 5, visibleTokens = 3),
            Some(Usd(BigDecimal(cost))),
          )),
        ),
        model,
      )

  test("a model iris does not list costs nothing known, unless configured"):
    val next = Anthropic.model("claude-next").get
    def costing
      (
        model: ProviderModel,
        configured: PromptConfig = config,
      ) = prompting(
      BackendStub(CatsMonadError[SyncIO]())
        .whenAnyRequest
        .thenRespond(ResponseStub.adjust(streamed(
          Anthropic,
          said(adaJson, cost = Some((1000, 100))),
        ))),
      model,
      configured,
    ).askWhole[Person](prompt).map(_._2.last.cost).attempt.unsafeRunSync()
    assertEquals(costing(next), Right(None))
    val rates = Rates.of(
      Usd(BigDecimal(3)),
      Usd(BigDecimal(15)),
    )
    assertEquals(
      costing(next, config.copy(rates = Some(rates))),
      Right(Some(Usd(BigDecimal("0.0045")))),
    )
    // A configuration's rates stand in for those listed, too.
    assertEquals(
      costing(
        Fixtures.model,
        config.copy(rates = Some(rates)),
      ),
      Right(Some(Usd(BigDecimal("0.0045")))),
    )
