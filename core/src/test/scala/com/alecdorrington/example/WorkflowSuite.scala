// Outside Iris's package, so that a workflow is used as a host would use it.
package com.alecdorrington.example

import cats.effect.{IO, Ref, SyncIO}
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import com.alecdorrington.iris.*
import com.alecdorrington.iris.prompt.*
import com.alecdorrington.iris.workflow.*
import fs2.Stream
import munit.FunSuite
import scala.concurrent.Future
import scala.concurrent.duration.*

/** Workflows put together, the slow ones timed in virtual time. */
class WorkflowSuite extends FunSuite:

  private val length =
    Workflow.of[SyncIO, String, Int](text => SyncIO.pure(text.length))

  private val doubled =
    Workflow.of[SyncIO, Int, Int](number => SyncIO.pure(number * 2))

  private val shown =
    Workflow.of[SyncIO, Int, String](number => SyncIO.pure(number.toString))

  /** A workflow giving its input back after a second. */
  private val slow =
    Workflow.of[IO, Int, Int](number => IO.sleep(1.second).as(number))

  /** Runs a test in virtual time, given how long an effect took. */
  private def timed[A]
    (effect: IO[A])
    (test: (A, FiniteDuration) => Unit)
    : Future[Unit] = TestControl
    .executeEmbed(
      for
        start  <- IO.monotonic
        result <- effect
        end    <- IO.monotonic
      yield test(result, end - start),
    )
    .unsafeToFuture()

  test("a workflow runs its function on its input"):
    assertEquals(length.run("four").unsafeRunSync(), 4)

  test("a workflow runs on what converts to its input"):
    val asked = Workflow.of[SyncIO, PromptRequest, Conversation](request =>
      SyncIO.pure(request.conversation),
    )
    assertEquals(
      asked.run("Hello").unsafeRunSync(),
      Conversation.userSays("Hello"),
    )
    assertEquals(
      asked.run(Conversation.userSays("Hello")).unsafeRunSync(),
      Conversation.userSays("Hello"),
    )

  test("map changes the output, and contramap the input"):
    assertEquals(
      length.map(_ + 1).run("four").unsafeRunSync(),
      5,
    )
    assertEquals(
      length.contramap[Int](_.toString).run(1234).unsafeRunSync(),
      4,
    )

  test("andThen hands the output on, however it is grouped"):
    val left  = length.andThen(doubled).andThen(shown)
    val right = length.andThen(doubled.andThen(shown))
    assertEquals(left.run("four").unsafeRunSync(), "8")
    assertEquals(right.run("four").unsafeRunSync(), "8")

  test("flatMap runs the workflow its output chose, on the same input"):
    val repeated = length.flatMap(count =>
      Workflow.of[SyncIO, String, String](text => SyncIO.pure(text * count)),
    )
    assertEquals(
      repeated.run("ab").unsafeRunSync(),
      "abab",
    )

  test("zip runs both on one input, the first first"):
    val ran =
      for
        order <- Ref.of[SyncIO, List[String]](Nil)
        first = Workflow.of[SyncIO, Int, Int](number =>
          order.update(_ :+ "first").as(number + 1),
        )
        second = Workflow.of[SyncIO, Int, Int](number =>
          order.update(_ :+ "second").as(number * 10),
        )
        pair <- first.zip(second).run(2)
        seen <- order.get
      yield (pair, seen)
    assertEquals(
      ran.unsafeRunSync(),
      ((3, 20), List("first", "second")),
    )

  test("parZip runs both at once"):
    timed(slow.parZip(slow.map(_ * 10)).run(2)): (pair, took) =>
      assertEquals(pair, (2, 20))
      assertEquals(took, 1.second)

  test("each runs on every input in turn, keeping their order"):
    assertEquals(
      doubled.each.run(List(1, 2, 3)).unsafeRunSync(),
      List(2, 4, 6),
    )
    timed(slow.each.run(List(1, 2, 3))): (outputs, took) =>
      assertEquals(outputs, List(1, 2, 3))
      assertEquals(took, 3.seconds)

  test("parEach runs on every input at once, keeping their order"):
    timed(slow.parEach.run(List(1, 2, 3))): (outputs, took) =>
      assertEquals(outputs, List(1, 2, 3))
      assertEquals(took, 1.second)

  test("sequential chains its stages, and gives its input back with none"):
    assertEquals(
      Workflow.sequential(doubled, doubled, doubled).run(1).unsafeRunSync(),
      8,
    )
    assertEquals(
      Workflow.sequential[SyncIO, Int]().run(1).unsafeRunSync(),
      1,
    )

  test("sequential runs many stages on a stack that does not grow"):
    val next = Workflow.of[SyncIO, Int, Int](number => SyncIO.pure(number + 1))
    assertEquals(
      Workflow.sequential(List.fill(100000)(next)*).run(0).unsafeRunSync(),
      100000,
    )

  test("parallel runs its stages on one input at once, in their order"):
    timed(Workflow.parallel(slow, slow.map(_ * 10), slow.map(_ * 100)).run(2)):
      (outputs, took) =>
        assertEquals(outputs, List(2, 20, 200))
        assertEquals(took, 1.second)

  test("loop runs its step until it gives an output, however often"):
    val counted =
      Workflow.loop(Workflow.of[SyncIO, Int, Either[Int, String]](count =>
        SyncIO.pure(Either.cond(
          count >= 100000,
          s"Reached $count.",
          count + 1,
        )),
      ))
    assertEquals(
      counted.run(0).unsafeRunSync(),
      "Reached 100000.",
    )

  test("eachStreamed works on each input as it arrives"):
    val ran =
      for
        worked <- Ref.of[SyncIO, Int](0)
        counted = Workflow.of[SyncIO, Int, Int](number =>
          worked.update(_ + 1).as(number * 2),
        )
        // An endless stream, of which only what is taken is worked on.
        outputs <- counted.eachStreamed.run(Stream.iterate(1)(_ + 1))
        taken   <- outputs.take(3).compile.toList
        count   <- worked.get
      yield (taken, count)
    assertEquals(ran.unsafeRunSync(), (List(2, 4, 6), 3))

  test("parEachStreamed works on several inputs at once, keeping their order"):
    timed(
      slow.parEachStreamed(2).run(Stream(1, 2, 3)).flatMap(_.compile.toList),
    ): (outputs, took) =>
      assertEquals(outputs, List(1, 2, 3))
      assertEquals(took, 2.seconds)
