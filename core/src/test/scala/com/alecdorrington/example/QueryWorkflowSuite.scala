// Outside Iris's package, so that a query is made as a host would make it.
package com.alecdorrington.example

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import com.alecdorrington.iris.*
import com.alecdorrington.iris.prompt.*
import com.alecdorrington.iris.query.*
import munit.FunSuite
import scala.concurrent.Future

final case class Topic(subject: String) derives Schema

final case class Sketch(points: List[String]) derives Schema

/** Queries as workflows, over a prompt service answering as scripted. */
class QueryWorkflowSuite extends FunSuite:

  private val ada = """{"name":"Ada","age":36}"""

  /** A prompt service giving each reply in turn, with the requests it took. */
  private def scripted
    (replies: PromptResponse*)
    : IO[(PromptService[IO], IO[List[PromptRequest]])] = Ref
    .of[
      IO,
      (List[PromptResponse], List[PromptRequest]),
    ](replies.toList -> Nil)
    .map(state =>
      PromptService.of[IO](request =>
        state
          .modify((left, sent) =>
            (left.drop(1), sent :+ request) -> left.headOption,
          )
          .flatMap(IO.fromOption(_)(IllegalStateException("No reply is left."))),
      ) -> state.get.map(_._2),
    )

  private def written(texts: String*): List[PromptResponse] = texts
    .toList
    .map(PromptResponse(_))

  private def calling(tool: String, arguments: String): PromptResponse =
    PromptResponse(
      "",
      StopReason.ToolCall,
      toolCalls = List(MessagePart.ToolCall("1", tool, arguments)),
    )

  /** What each message of a request says, in order. */
  private def texts(request: PromptRequest): List[String] = request
    .conversation
    .messages
    .map(_.text)

  private def run[A](test: IO[A]): Future[A] = test.unsafeToFuture()

  test("a query reads a value of its type from what the user says"):
    run(
      for
        (prompt, sent) <- scripted(written(ada)*)
        response       <- prompt.query[Person].run("Invent a person.")
        attempts       <- response.attempts
        requests       <- sent
      yield
        assertEquals(response.value, Person("Ada", 36, None))
        assertEquals(attempts.map(_.text), List(ada))
        assert(texts(requests.head).head.startsWith("Invent a person."))
        assert(texts(requests.head).head.contains("JSON Schema")),
    )

  test("a query's value is the value alone"):
    run(
      for
        (prompt, _) <- scripted(written(ada, ada)*)
        people      <- List(
          prompt.query[Person].value.run("Invent a person."),
          prompt.query[Person].value.run(Conversation.userSays("Another.")),
        ).sequence
      yield assertEquals(
        people,
        List.fill(2)(Person("Ada", 36, None)),
      ),
    )

  test("a response that cannot be read is asked again, as often as set"):
    run(
      for
        (prompt, sent) <- scripted(written("Ada.", "Ada, 36.", ada)*)
        failed  <- prompt.query[Person].withMaxAttempts(2).run("Who?").attempt
        asked   <- sent
        refused <- prompt.query[Person].withMaxAttempts(0).run("Who?").attempt
        after   <- sent
      yield
        failed match
          case Left(QueryError.Unreadable(_, responses)) => assertEquals(
              responses.map(_.text),
              List("Ada.", "Ada, 36."),
            )
          case other => fail(s"Read after two attempts: $other")
        assertEquals(asked.size, 2)
        // A limit of none is refused before any request.
        assert(refused.left.exists(_.isInstanceOf[IllegalArgumentException]))
        assertEquals(after.size, 2),
    )

  test("a query runs its tools, then reads the value"):
    val lookup = RunnableTool.of[IO, Topic]("lookup", "Looks a subject up.")(
      topic => IO.pure(s"${ topic.subject } is 36."),
    )
    run(
      for
        (prompt, sent) <- scripted(
          calling("lookup", """{"subject":"Ada"}"""),
          PromptResponse(ada),
        )
        response <- prompt.query[Person].withTools(lookup).run("Who is Ada?")
        attempts <- response.attempts
        requests <- sent
      yield
        assertEquals(response.value, Person("Ada", 36, None))
        assertEquals(attempts.size, 2)
        assertEquals(
          requests.map(_.tools.map(_.name)),
          List.fill(2)(List("lookup")),
        )
        assertEquals(
          requests.last.conversation.messages.last,
          Message.Tool(List(
            MessagePart.ToolResult("1", "lookup", "Ada is 36."),
          )),
        ),
    )

  test("a query in its last round allowed runs no tool, and asks again"):
    val lookup = RunnableTool[IO](
      Tool(
        "lookup",
        "Looks a subject up.",
        Schema[Topic].json,
      ),
      _ => IO.raiseError(IllegalStateException("The tool was run.")),
    )
    run(
      for
        (prompt, _) <- scripted(
          calling("lookup", """{"subject":"Ada"}"""),
          PromptResponse(ada),
        )
        query = prompt.query[Person].withTools(lookup)
        person  <- query.withMaxIterations(1).value.run("Who is Ada?")
        refused <- query.withMaxIterations(0).run("Who is Ada?").attempt
      yield
        assertEquals(person, Person("Ada", 36, None))
        assert(refused.left.exists(_.isInstanceOf[IllegalArgumentException])),
    )

  test("a query is told the form of its response in the host's words"):
    run(
      for
        (prompt, sent) <- scripted(written(ada)*)
        _              <- prompt
          .query[Person]
          .withSchemaPrompt("Answer as JSON of a name and an age.")
          .run("Invent a person.")
        requests <- sent
      yield assertEquals(
        texts(requests.head),
        List("Invent a person.\n\nAnswer as JSON of a name and an age."),
      ),
    )

  test("a query says each input after its context"):
    val context = PromptRequest(
      Conversation
        .userSays("Here is a register of people.")
        .withInstructions("You keep a register."),
      maxTokens = Some(100),
      effort = Some(Effort.Low),
      tools = List(Tool(
        "search",
        "Searches.",
        Schema[Topic].json,
      )),
    )
    run(
      for
        (prompt, sent) <- scripted(written(ada, ada)*)
        query =
          prompt.query[Person].withSchemaPrompt("As JSON.").withContext(context)
        _ <- query.run("Who is Ada?")
        _ <- query.run(PromptRequest(
          Conversation.userSays("Who is Bob?").withInstructions("Be brief."),
          maxTokens = Some(50),
        ))
        requests <- sent
      yield
        assertEquals(
          requests.map(_.conversation.messages.map(_.text)),
          List(
            List(
              "Here is a register of people.",
              "Who is Ada?\n\nAs JSON.",
            ),
            List(
              "Here is a register of people.",
              "Who is Bob?\n\nAs JSON.",
            ),
          ),
        )
        // An input's own instructions and settings stand, the context's else.
        assertEquals(
          requests.map(_.conversation.instructions),
          List(
            Some("You keep a register."),
            Some("Be brief."),
          ),
        )
        assertEquals(
          requests.map(_.maxTokens),
          List(Some(100), Some(50)),
        )
        assertEquals(
          requests.map(_.effort),
          List.fill(2)(Some(Effort.Low)),
        )
        assertEquals(
          requests.map(_.tools.map(_.name)),
          List.fill(2)(List("search")),
        ),
    )

  test("a query takes an input of another type, said as its content says it"):
    run(
      for
        (prompt, sent) <- scripted(written(ada, ada)*)
        query = prompt.query[Person].withSchemaPrompt("As JSON.")
        _        <- query.withInput[Topic].run(Topic("Ada"))
        _        <- query.withInput[String].run("Ada")
        requests <- sent
      yield assertEquals(
        requests.map(texts),
        List(
          List("""{"subject":"Ada"}""" + "\n\nAs JSON."),
          List("Ada\n\nAs JSON."),
        ),
      ),
    )

  test("a step hands the next its value alone, never its conversation"):
    val outline = """{"points":["Her early life","Her engine"]}"""
    run(
      for
        (prompt, sent) <- scripted(written(outline, "\"An essay.\"")*)
        outlined = prompt
          .query[Sketch]
          .withContext(Conversation().withInstructions("You outline essays."))
          .withInput[Topic]
          .value
        drafted = prompt
          .query[String]
          .withSchemaPrompt("In prose.")
          .withInput[Sketch]
          .value
        essay    <- outlined.andThen(drafted).run(Topic("Ada"))
        requests <- sent
      yield
        assertEquals(essay, "An essay.")
        assertEquals(
          texts(requests.last),
          List(outline + "\n\nIn prose."),
        )
        assertEquals(
          requests.last.conversation.instructions,
          None,
        ),
    )

  test("a query with history carries the conversation from turn to turn"):
    run(
      for
        (prompt, sent) <- scripted(written("\"Hello.\"", "\"Still here.\"")*)
        chat = prompt
          .query[String]
          .withSchemaPrompt("In a word or two.")
          .withContext(Conversation().withInstructions("You are terse."))
          .withInput[String]
          .withHistory
        (first, greeting) <- chat.run(Conversation() -> "Hi.")
        (second, reply)   <- chat.run(first -> "Are you there?")
        requests          <- sent
      yield
        assertEquals(
          (greeting, reply),
          ("Hello.", "Still here."),
        )
        // The second turn is sent the first, and the form is said once.
        assertEquals(
          texts(requests.last),
          List(
            "Hi.\n\nIn a word or two.",
            "\"Hello.\"",
            "Are you there?",
          ),
        )
        assertEquals(
          requests.map(_.conversation.instructions),
          List.fill(2)(Some("You are terse.")),
        )
        assertEquals(
          second.messages.map(_.text).last,
          "\"Still here.\"",
        ),
    )

  test("a setting gives a copy, leaving the query it was set on as it was"):
    run(
      for
        (prompt, sent) <- scripted(written("Ada.", ada)*)
        query = prompt.query[Person]
        _        <- query.withMaxAttempts(1).run("Who?").attempt
        person   <- query.value.run("Who?")
        requests <- sent
      yield
        assertEquals(person, Person("Ada", 36, None))
        assertEquals(requests.size, 2),
    )
