package com.alecdorrington.iris
package workflow

import cats.{Applicative, Apply, FlatMap, Functor, Monad, Parallel}
import cats.effect.Concurrent
import cats.syntax.all.*
import fs2.Stream
import scala.Conversion.into

/**
  * A step from a value of one type to a value of another, with effects: one
  * request to a model, a tool, any function of a host's own, or several of
  * these put together. Workflows are put together by the methods here, each
  * giving a new workflow and changing none, so that a pipeline of many steps is
  * run as one step is.
  *
  * A workflow keeps nothing between runs and records nothing of what it did:
  * what a later step needs of an earlier one is in the value handed on, and
  * nothing else is.
  *
  * {{{
  * val length = Workflow.of[IO, String, Int](text => IO.pure(text.length))
  * val parity = Workflow.of[IO, Int, Boolean](count => IO.pure(count % 2 == 0))
  *
  * length.andThen(parity).run("four") // IO[Boolean]
  * }}}
  *
  * @tparam F
  *   The effect type.
  *
  * @tparam A
  *   The type of the input.
  *
  * @tparam B
  *   The type of the output.
  */
trait Workflow[F[_], -A, B]:

  /**
    * Runs this workflow on an input.
    *
    * @param input
    *   The input, or a value that converts to one.
    *
    * @return
    *   An effect producing the output.
    */
  def run(input: into[A]): F[B]

  /**
    * Changes the output of this workflow.
    *
    * @tparam C
    *   The type of the new output.
    *
    * @param change
    *   The function from the output to the new one.
    *
    * @return
    *   A workflow giving the changed output.
    */
  final def map[C](change: B => C)(using Functor[F]): Workflow[F, A, C] =
    input => run(input).map(change)

  /**
    * Changes the input of this workflow.
    *
    * @tparam C
    *   The type of the new input.
    *
    * @param change
    *   The function from the new input to the one this workflow takes.
    *
    * @return
    *   A workflow taking the new input.
    */
  final def contramap[C](change: C => A): Workflow[F, C, B] =
    input => run(change(input))

  /**
    * Follows this workflow with another, which takes its output as input and
    * nothing else of it.
    *
    * @tparam C
    *   The type of the output of the workflow that follows.
    *
    * @param next
    *   The workflow run on the output of this one.
    *
    * @return
    *   A workflow running both, one after the other.
    */
  final def andThen[C]
    (next: Workflow[F, B, C])
    (using FlatMap[F])
    : Workflow[F, A, C] = input => run(input).flatMap(next.run(_))

  /**
    * Follows this workflow with one chosen from its output, run on the same
    * input: a workflow that decides, or writes, what comes next.
    *
    * @tparam A1
    *   The type of the input both workflows take.
    *
    * @tparam C
    *   The type of the output of the workflow that follows.
    *
    * @param next
    *   The function from the output of this workflow to the one run next.
    *
    * @return
    *   A workflow running this one, then the one its output chose.
    */
  final def flatMap[A1 <: A, C]
    (next: B => Workflow[F, A1, C])
    (using FlatMap[F])
    : Workflow[F, A1, C] = input => run(input).flatMap(next(_).run(input))

  /**
    * Pairs this workflow with another on the same input, this one run first.
    *
    * @tparam A1
    *   The type of the input both workflows take.
    *
    * @tparam C
    *   The type of the output of the other workflow.
    *
    * @param that
    *   The workflow run after this one, on the same input.
    *
    * @return
    *   A workflow giving both outputs.
    */
  final def zip[A1 <: A, C]
    (that: Workflow[F, A1, C])
    (using Apply[F])
    : Workflow[F, A1, (B, C)] = input => run(input).product(that.run(input))

  /**
    * Pairs this workflow with another on the same input, both run at once.
    *
    * @tparam A1
    *   The type of the input both workflows take.
    *
    * @tparam C
    *   The type of the output of the other workflow.
    *
    * @param that
    *   The workflow run beside this one, on the same input.
    *
    * @return
    *   A workflow giving both outputs.
    */
  final def parZip[A1 <: A, C]
    (that: Workflow[F, A1, C])
    (using Parallel[F])
    : Workflow[F, A1, (B, C)] = input => (run(input), that.run(input)).parTupled

  /**
    * Runs this workflow on each input of a list, one after another.
    *
    * @return
    *   A workflow giving the outputs, in the order of their inputs.
    */
  final def each(using Applicative[F]): Workflow[F, List[A], List[B]] =
    inputs => inputs.traverse(run(_))

  /**
    * Runs this workflow on each input of a list, all at once.
    *
    * @return
    *   A workflow giving the outputs, in the order of their inputs.
    */
  final def parEach(using Parallel[F]): Workflow[F, List[A], List[B]] =
    inputs => inputs.parTraverse(run(_))

  /**
    * Runs this workflow on each input of a stream as it arrives, one after
    * another, so that it works on the first while those after it are still to
    * come: as on the elements a model is still emitting.
    *
    * @return
    *   A workflow giving a stream of the outputs, in the order of their inputs.
    */
  final def eachStreamed
    (using Applicative[F])
    : Workflow[F, Stream[F, A], Stream[F, B]] =
    inputs => inputs.evalMap(run(_)).pure[F]

  /**
    * Runs this workflow on each input of a stream as it arrives, several at
    * once.
    *
    * @param most
    *   The most inputs worked on at once.
    *
    * @return
    *   A workflow giving a stream of the outputs, in the order of their inputs.
    */
  final def parEachStreamed
    (most: Int)
    (using Concurrent[F])
    : Workflow[F, Stream[F, A], Stream[F, B]] =
    inputs => inputs.parEvalMap(most)(run(_)).pure[F]

object Workflow:

  /**
    * Creates a workflow from a function.
    *
    * @tparam F
    *   The effect type.
    *
    * @tparam A
    *   The type of the input.
    *
    * @tparam B
    *   The type of the output.
    *
    * @param run
    *   The function from an input to an effect producing its output.
    *
    * @return
    *   A workflow running the function.
    */
  def of[F[_], A, B](run: A => F[B]): Workflow[F, A, B] = input => run(input)

  /**
    * Chains workflows of one type, the output of each the input of the next.
    *
    * @tparam F
    *   The effect type.
    *
    * @tparam A
    *   The type every stage takes and gives.
    *
    * @param stages
    *   The workflows, in the order they run.
    *
    * @return
    *   A workflow running every stage in turn, or giving its input back where
    *   there is none.
    */
  def sequential[F[_] : Monad, A]
    (stages: Workflow[F, A, A]*)
    : Workflow[F, A, A] = input =>
    stages.toList.foldLeftM[F, A](input)((value, stage) => stage.run(value))

  /**
    * Runs workflows on the same input, all at once.
    *
    * @tparam F
    *   The effect type.
    *
    * @tparam A
    *   The type of the input every stage takes.
    *
    * @tparam B
    *   The type of the output every stage gives.
    *
    * @param stages
    *   The workflows.
    *
    * @return
    *   A workflow giving every output, in the order of the stages.
    */
  def parallel[F[_] : Parallel, A, B]
    (stages: Workflow[F, A, B]*)
    : Workflow[F, A, List[B]] = input => stages.toList.parTraverse(_.run(input))

  /**
    * Runs a workflow again and again on a state of its own, until it gives an
    * output: however often, on a stack that does not grow.
    *
    * @tparam F
    *   The effect type.
    *
    * @tparam S
    *   The type of the state, the first of which is the input.
    *
    * @tparam B
    *   The type of the output.
    *
    * @param step
    *   The workflow giving the next state, to go on from, or the output.
    *
    * @return
    *   A workflow running the step until it gives an output.
    */
  def loop[F[_] : Monad, S, B]
    (step: Workflow[F, S, Either[S, B]])
    : Workflow[F, S, B] = start => Monad[F].tailRecM[S, B](start)(step.run(_))
