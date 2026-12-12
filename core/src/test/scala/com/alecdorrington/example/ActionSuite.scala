// Outside Iris's package, so that an action's tool is made as a host makes it.
package com.alecdorrington.example

import cats.effect.{IO, Ref}
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import com.alecdorrington.iris.*
import com.alecdorrington.iris.prompt.*
import com.alecdorrington.iris.query.*
import io.circe.Json
import io.circe.parser.parse
import munit.FunSuite
import scala.concurrent.Future
import scala.concurrent.duration.*

final case class Place(city: String) derives Schema

final case class Memo(text: String) derives Schema

/** Actions: several calls of tools asked for as one, and run as one. */
class ActionSuite extends FunSuite:

  /** Tools that say what they were asked, each kept in the order it ran. */
  private def tools(ran: Ref[IO, List[String]]): List[RunnableTool[IO]] = List(
    RunnableTool.of[IO, Place](
      "weather",
      "Says the weather in a city.",
    )(place =>
      ran
        .update(_ :+ s"weather ${ place.city }")
        .as(s"Sunny in ${ place.city }."),
    ),
    RunnableTool.of[IO, Memo]("note", "Keeps a note.")(note =>
      ran.update(_ :+ s"note ${ note.text }").as("Kept."),
    ),
  )

  /** Runs an action, as JSON, giving its output and what ran, in order. */
  private def acted(action: String): IO[(String, List[String])] =
    for
      ran    <- Ref.of[IO, List[String]](Nil)
      output <- Action.tool(tools(ran)*).run(s"""{"action":$action}""")
      order  <- ran.get
    yield output -> order

  private def call
    (
      tool: String,
      arguments: String,
      as: String = "",
    )
    : String =
    val named = if as.isEmpty then "" else s""","as":"$as""""
    s"""{"Call":{"tool":"$tool","arguments":$arguments$named}}"""

  private def group(label: String, actions: String*): String =
    s"""{"$label":{"actions":[${ actions.mkString(",") }]}}"""

  private def run[A](test: IO[A]): Future[A] = test.unsafeToFuture()

  test("a call runs its tool, giving its output as a string"):
    run(acted(call("weather", """{"city":"Perth"}""")).map((output, order) =>
      assertEquals(output, "\"Sunny in Perth.\"")
      assertEquals(order, List("weather Perth")),
    ))

  test("a sequence runs in turn, a later call using an earlier one's result"):
    val action = group(
      "Sequential",
      call(
        "weather",
        """{"city":"Perth"}""",
        as = "perth",
      ),
      call("note", """{"text":"$perth"}"""),
    )
    run(acted(action).map((output, order) =>
      assertEquals(
        output,
        """["Sunny in Perth.","Kept."]""",
      )
      assertEquals(
        order,
        List(
          "weather Perth",
          "note Sunny in Perth.",
        ),
      ),
    ))

  test("a result is named once its call has run, never to calls beside it"):
    val action = group(
      "Sequential",
      group(
        "Parallel",
        call(
          "weather",
          """{"city":"Perth"}""",
          as = "perth",
        ),
        // Beside the call naming it, so said as it is written.
        call("note", """{"text":"$perth"}"""),
      ),
      call("note", """{"text":"$perth"}"""),
      // A name no call gives, and text that only begins as one does.
      call("note", """{"text":"$hobart"}"""),
      call("note", """{"text":"$perth today"}"""),
    )
    run(acted(action).map((output, order) =>
      assertEquals(
        output,
        """[["Sunny in Perth.","Kept."],"Kept.","Kept.","Kept."]""",
      )
      assertEquals(
        order.sorted,
        List(
          "note $hobart",
          "note $perth",
          "note $perth today",
          "note Sunny in Perth.",
          "weather Perth",
        ),
      ),
    ))

  test("calls in parallel run at once, their results in the order written"):
    val slow = List("a", "b", "c").map(name =>
      RunnableTool[IO](
        Tool(name, "Waits a second.", Json.obj()),
        _ => IO.sleep(1.second).as(name),
      ),
    )
    val action = group(
      "Parallel",
      List("a", "b", "c").map(call(_, "{}"))*,
    )
    TestControl
      .executeEmbed(
        for
          start  <- IO.monotonic
          output <- Action.tool(slow*).run(s"""{"action":$action}""")
          end    <- IO.monotonic
        yield output -> (end - start),
      )
      .map((output, took) =>
        assertEquals(output, """["a","b","c"]""")
        assertEquals(took, 1.second),
      )
      .unsafeToFuture()

  test("an action that cannot be run is told why, with nothing run"):
    val unknown = group(
      "Sequential",
      call("note", """{"text":"First."}"""),
      call("forecast", "{}"),
    )
    val twice = group(
      "Parallel",
      call(
        "weather",
        """{"city":"Perth"}""",
        as = "w",
      ),
      call(
        "weather",
        """{"city":"Hobart"}""",
        as = "w",
      ),
    )
    run(
      for
        (first, ran)   <- acted(unknown)
        (second, also) <- acted(twice)
        (third, _)     <- acted("""{"Call":{"tool":"note"}}""")
        (fourth, _)    <- acted("""{"Each":{}}""")
      yield
        assert(
          first.contains("no tool named `forecast`"),
          first,
        )
        assert(
          second.contains("the name `w`"),
          second,
        )
        assert(
          third.startsWith("The action could not be run:"),
          third,
        )
        assert(
          fourth.contains("`Call`, `Sequential` and `Parallel`"),
          fourth,
        )
        assertEquals(ran ++ also, Nil),
    )

  test("a call's arguments its tool cannot read are told in its place"):
    val action = group(
      "Sequential",
      call("weather", """{"town":"Perth"}"""),
      call("note", """{"text":"After."}"""),
    )
    run(acted(action).map((output, order) =>
      val results = parse(output).flatMap(_.as[List[String]])
      assert(
        results.exists(_.head.startsWith("The arguments could not be read")),
        output,
      )
      assertEquals(results.map(_.last), Right("Kept."))
      assertEquals(order, List("note After.")),
    ))

  test("the tool's schema holds a call of each tool, its definitions apart"):
    val tree = RunnableTool.of[IO, Branch]("tree", "Draws a tree.")(_ =>
      IO.pure("Drawn."),
    )
    val place = RunnableTool.of[IO, Place]("weather", "Says the weather.")(_ =>
      IO.pure("Sunny."),
    )
    val schema = Action.tool(tree, place).tool.parameters
    val action = schema.hcursor.downField("$defs").downField("Action")
    val calls  = action
      .downField("anyOf")
      .as[List[Json]]
      .map(_.flatMap(_.hcursor.downField("properties").downField("Call").focus))
    val text = schema.noSpaces
    assertEquals(
      Action.tool(tree, place).tool.name,
      "actions",
    )
    assertEquals(
      calls.map(_.flatMap(
        _.hcursor
          .downField("properties")
          .downField("tool")
          .get[List[String]]("enum")
          .toOption,
      )),
      Right(List(List("tree"), List("weather"))),
    )
    // The recursive type is defined once, under its tool's name.
    assert(
      text.contains("\"tree.Branch\":"),
      text,
    )
    assert(
      text.contains("\"$ref\":\"#/$defs/tree.Branch\""),
      text,
    )
    assert(
      !text.contains("\"$ref\":\"#/$defs/Branch\""),
      text,
    )
    assert(
      text.contains("\"$ref\":\"#/$defs/Action\""),
      text,
    )

  test("a query runs an action as it runs any tool"):
    val asked = MessagePart.ToolCall(
      "1",
      Action.name,
      s"""{"action":${ group(
          "Sequential",
          call(
            "weather",
            """{"city":"Perth"}""",
            as = "perth",
          ),
          call("note", """{"text":"$perth"}"""),
        ) }}""",
    )
    run(
      for
        ran     <- Ref.of[IO, List[String]](Nil)
        replies <- Ref.of[IO, List[PromptResponse]](List(
          PromptResponse(
            "",
            StopReason.ToolCall,
            toolCalls = List(asked),
          ),
          PromptResponse("\"Done.\""),
        ))
        sent <- Ref.of[IO, List[PromptRequest]](Nil)
        prompt = PromptService.of[IO](request =>
          sent.update(_ :+ request) *>
            replies.modify(left => left.drop(1) -> left.head),
        )
        answer <- prompt
          .query[String]
          .withTools(Action.tool(tools(ran)*))
          .value
          .run("Note the weather in Perth.")
        requests <- sent.get
        order    <- ran.get
      yield
        assertEquals(answer, "Done.")
        assertEquals(
          order,
          List(
            "weather Perth",
            "note Sunny in Perth.",
          ),
        )
        assertEquals(
          requests.head.tools.map(_.name),
          List("actions"),
        )
        assertEquals(
          requests.last.conversation.messages.last,
          Message.Tool(List(MessagePart.ToolResult(
            "1",
            "actions",
            """["Sunny in Perth.","Kept."]""",
          ))),
        ),
    )
