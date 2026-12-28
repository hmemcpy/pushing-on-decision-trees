import cats.{Id, ~>}
import higherkindness.droste.{Algebra, Coalgebra}
import Decisions.*, Decisions.given
import Schemes.*
import Slack.{Context, Outcome, Question}
import Slack.given
import Slack.Outcome.*
import Slack.Question.*

/** The opening exercise assumes "Everything" and leaves out thread subscriptions.
  * The policy supplies the questions. The caller supplies the way to answer them.
  */
object FromSlack:
  enum SlackTree:
    case Done(result: Outcome)
    case Ask(q: Question[Boolean], yes: SlackTree, no: SlackTree)

  import SlackTree.*

  val notifications =
    Ask(Muted, Done(SuppressMuted),
      Ask(InDnD,
        Ask(DnDOverride, Done(SendEverything), Done(SuppressDnD)),
        Done(SendEverything)))

  def decide(tree: SlackTree)(ask: Question[Boolean] => Boolean): Outcome = tree match
    case Done(result) => result
    case Ask(q, yes, no) => decide(if ask(q) then yes else no)(ask)

  // The configuration names destinations. Several answers can lead to the same one.
  enum Stage:
    case Start, CheckDnD, CheckOverride
    case Finish(result: Outcome)
  import Stage.*

  type L[R] = View[Question, Outcome, R]
  type Model = Tree[Question, Outcome]

  val next = Coalgebra[L, Stage] {
    case Start => Right(choices(Muted)(a => if a then Finish(SuppressMuted) else CheckDnD))
    case CheckDnD => Right(choices(InDnD)(a => if a then CheckOverride else Finish(SendEverything)))
    case CheckOverride => Right(choices(DnDOverride)(a =>
      if a then Finish(SendEverything) else Finish(SuppressDnD)))
    case Finish(result) => Left(result)
  }

  def select(ask: Question ~> Id): Algebra[L, Outcome] = Algebra {
    case Left(result) => result
    case Right(b) =>
      val answer = ask(b.question)
      b.edges.find(_._1 == answer).get._2
  }

  val count = Algebra[L, Int] {
    case Left(_) => 0
    case Right(b) => 1 + b.edges.map(_._2).sum
  }

  def check(): Unit =
    val tree = ana[L, Stage, Model](Start)(next)
    assert(cata(tree)(count) == 3 && hylo(Start)(next)(count) == 3)
    assert(decide(notifications)(_ => true) == SuppressMuted)
    assert(decide(notifications)(_ => false) == SendEverything)
    for
      muted <- List(false, true)
      dnd <- List(false, true)
      overrideDnD <- List(false, true)
    do
      val ctx = Context(muted = muted, dnd = dnd, overrideDnD = overrideDnD)
      val expected =
        if muted then SuppressMuted
        else if dnd && !overrideDnD then SuppressDnD
        else SendEverything
      val alg = select(Slack.reader(ctx))
      assert(decide(notifications)(ctx.answer) == expected)
      assert(cata(tree)(alg) == expected)
      assert(hylo(Start)(next)(alg) == expected)
      assert(run(tree)(Slack.reader(ctx)) == Right(expected))
    println("Slack warm-up: direct recursion, ana + cata, hylo and a single-path walk agree on all 8 inputs.")
