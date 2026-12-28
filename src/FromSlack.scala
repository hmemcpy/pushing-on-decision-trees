import cats.{Id, ~>}
import cats.data.WriterT
import cats.free.Free
import higherkindness.droste.{Algebra, Coalgebra}
import Decisions.*, Decisions.given
import Schemes.*
import Slack.{Facts, Fact, Preference}
import Slack.given
import Slack.Fact.*

/** A complete model of the small slice; the composed policy in Slack is partial.
  * The policy supplies the questions. The caller supplies the answers.
  */
object FromSlack:
  enum Tree:
    case Leaf(outcome: Boolean)
    case Node[X](fact: Fact[X], next: X => Tree) extends Tree

  import Tree.*

  val preferences = Node(Channel, {
    case Preference.Everything => Leaf(true)
    case Preference.Mentions =>
      Node(Mention, mentioned => Leaf(mentioned))
  })

  val notifications = Node(Muted, muted =>
    if muted then Leaf(false)
    else Node(InDnD, dnd =>
      if !dnd then preferences
      else Node(DnDOverride, overrideDnD =>
        if overrideDnD then preferences else Leaf(false))))

  def choose(tree: Tree)(ask: Fact ~> Id): Boolean = tree match
    case Leaf(result) => result
    case Node(fact, next) => choose(next(ask(fact)))(ask)

  // The same continuation is the argument to flatMap.
  def toProgram(tree: Tree): Free[Fact, Boolean] = tree match
    case Leaf(value) => Free.pure(value)
    case Node(q, next) => Free.liftF(q).flatMap(a => toProgram(next(a)))

  val program = toProgram(notifications)

  enum Stage:
    case Start, CheckDnD, CheckOverride, CheckChannel, CheckMention
    case Finish(result: Boolean)
  import Stage.*

  type L[R] = View[Fact, Boolean, R]
  type Model = Decisions.Tree[Fact, Boolean]

  val next = Coalgebra[L, Stage] {
    case Start => Right(choices(Muted)(a => if a then Finish(false) else CheckDnD))
    case CheckDnD => Right(choices(InDnD)(a => if a then CheckOverride else CheckChannel))
    case CheckOverride => Right(choices(DnDOverride)(a => if a then CheckChannel else Finish(false)))
    case CheckChannel => Right(choices(Channel) {
      case Preference.Everything => Finish(true)
      case Preference.Mentions => CheckMention
    })
    case CheckMention => Right(choices(Mention)(a => Finish(a)))
    case Finish(result) => Left(result)
  }

  def select(ask: Fact ~> Id): Algebra[L, Boolean] = Algebra {
    case Left(result) => result
    case Right(b) =>
      val answer = ask(b.question)
      b.edges.find(_._1 == answer).get._2
  }

  def explain(ask: Fact ~> Id): Algebra[L, Path[Fact, Boolean]] = Algebra {
    case Left(result) => Path(Vector.empty, result)
    case Right(b) =>
      val answer = ask(b.question)
      val child = b.edges.find(_._1 == answer).get._2
      child.copy(steps = Step(b.question, answer) +: child.steps)
  }

  def check(): Unit =
    val tree = ana[L, Stage, Model](Start)(next)
    val explicit = tabulate(program)
    assert(routes(explicit.map(Option(_))) == routes(tree.map(Option(_))))
    for
      pref <- Preference.values
      muted <- List(false, true)
      dnd <- List(false, true)
      overrideDnD <- List(false, true)
      mention <- List(false, true)
    do
      val facts = Facts(pref, muted, dnd, overrideDnD, mention)
      val expected = !muted && (!dnd || overrideDnD) && (pref == Preference.Everything || mention)
      val ask = Slack.reader(facts)
      val alg = select(ask)
      assert(choose(notifications)(ask) == expected)
      assert(program.foldMap(ask) == expected)
      assert(run(explicit)(ask) == Right(expected))
      assert(cata(explicit)(alg) == expected)
      assert(cata(tree)(alg) == expected)
      assert(hylo(Start)(next)(alg) == expected)
      assert(run(tree)(ask) == Right(expected))

      // Obtain the selected path independently by interpreting the Free program.
      type Trace[A] = WriterT[Id, Vector[Step[Fact, ?]], A]
      val trace = new (Fact ~> Trace):
        def apply[A](q: Fact[A]): Trace[A] =
          val a = ask(q)
          WriterT[Id, Vector[Step[Fact, ?]], A]((Vector(Step(q, a)), a))
      val (steps, decision) = program.foldMap(trace).run
      val explanation = Path(steps, decision)
      assert(explanation.result == expected)
      assert(cata(tree)(explain(ask)) == explanation)
      assert(cata(explicit)(explain(ask)) == explanation)
      assert(hylo(Start)(next)(explain(ask)) == explanation)
    println("Slack warm-up: direct recursion, Free, tabulation, ana + cata, hylo and a single-path walk agree on all 32 inputs; explanations match the recorded paths.")
