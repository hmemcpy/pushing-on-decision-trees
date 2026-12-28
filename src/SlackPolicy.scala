import cats.{Eval, Id, Monad, ~>}
import cats.free.Free
import cats.syntax.all.*
import higherkindness.droste.Coalgebra
import Decisions.*, Decisions.given
import Expressions.*, Expressions.given
import Schemes.*
import Slack.{Facts, Fact, Preference, q, reader, fields}
import Slack.given

/** From a Boolean function to an expression AST, Free program, tagless final policy, and explicit tree. */
object SlackPolicy:

  // --- Plain function and Boolean expression ---

  def notifyUser(f: Facts[Id]): Boolean =
    !f.muted && (!f.dnd || f.overrideDnD) &&
      (f.preference == Preference.Everything || f.directMessage || f.mention)

  type E = Expr[Test[Fact, ?]]
  def flag(question: Fact[Boolean]): E = variable(Test(question, identity))

  lazy val available = !flag(q.muted) && (!flag(q.dnd) || flag(q.overrideDnD))
  lazy val everything: E = variable(Test(q.preference, _ == Preference.Everything))
  lazy val relevant = everything || flag(q.directMessage) || flag(q.mention)
  lazy val notifications = available && relevant

  // --- Free program and tagless final encoding ---

  type Program[A] = Free[Fact, A]
  lazy val program: Program[Boolean] = interpret(notifications)(Free.liftK[Fact])

  def fromProgram[F[_]: Monad](facts: Facts[F]): F[Boolean] =
    program.foldMap(reader(facts))

  object BooleanOps:
    extension [F[_]: Monad](a: F[Boolean])
      def unary_! : F[Boolean] = a.map(!_)
      def &&(b: => F[Boolean]): F[Boolean] = a.ifM(b, false.pure[F])
      def ||(b: => F[Boolean]): F[Boolean] = a.ifM(true.pure[F], b)

  /** Tagless final policy: runs directly on Facts[Id] without allocating a syntax tree,
    * or reifies into Free/Tree/Trace via fields(...).
    */
  def policy[F[_]: Monad](ask: Facts[F]): F[Boolean] =
    import BooleanOps.*
    def available = !ask.muted && (!ask.dnd || ask.overrideDnD)
    def relevant = ask.preference.map(_ == Preference.Everything) || ask.directMessage || ask.mention
    available && relevant

  // --- Explicit stages -> Coalgebra ---

  enum Stage:
    case Start, CheckDnD, CheckOverride, CheckChannel, CheckDirectMessage, CheckMention
    case Finish(result: Boolean)

  import Stage.*

  type L[R] = Layer[Fact, Boolean, R]
  type Model = Decisions.Tree[Fact, Boolean]

  lazy val next = Coalgebra[L, Stage] {
    case Start => Right(choices(q.muted)(a => if a then Finish(false) else CheckDnD))
    case CheckDnD => Right(choices(q.dnd)(a => if a then CheckOverride else CheckChannel))
    case CheckOverride => Right(choices(q.overrideDnD)(a => if a then CheckChannel else Finish(false)))
    case CheckChannel => Right(choices(q.preference) {
      case Preference.Everything => Finish(true)
      case Preference.Mentions => CheckDirectMessage
    })
    case CheckDirectMessage => Right(choices(q.directMessage)(a => if a then Finish(true) else CheckMention))
    case CheckMention => Right(choices(q.mention)(a => Finish(a)))
    case Finish(result) => Left(result)
  }

  def check(): Unit =
    // 1. All representations produce the exact same 10-path decision tree and question order.
    val tree = ana[L, Stage, Model](Start)(next)
    val explicit = tabulate(program)
    val paths = pathsOf(tree.map(Option(_)))
    val viaExpr = interpret(notifications)(branch[Fact])
    val directTree = policy(fields(branch[Fact]))
    val roundTrip = fromProgram(fields(Free.liftK[Fact]))
    val reified = policy(fields(Free.liftK[Fact]))
    for candidate <- Vector(explicit, viaExpr, directTree, tabulate(roundTrip), tabulate(reified)) do
      assert(pathsOf(candidate.map(Option(_))) == paths)
    assert(paths.size == 10)
    val table = Slack.decisionTable(paths)

    // 2. Variable substitution (expression flatMap) and short-circuiting (program/policy flatMap).
    val named = variable("available") && variable("relevant")
    val expanded = named.flatMap {
      case "available" => available
      case "relevant"  => relevant
      case name => sys.error(name)
    }
    assert(pathsOf(interpret(expanded)(branch[Fact]).map(Option(_))) == paths)

    val unexpected = new (Fact ~> Id):
      def apply[A](q: Fact[A]): A = sys.error(s"Unexpected question $q")
    assert(!interpret(literal[Test[Fact, ?]](false) && flag(q.muted))(unexpected))
    assert(interpret(literal[Test[Fact, ?]](true) || flag(q.mention))(unexpected))

    // With a suspended effect (Eval), policy skips unused fields without forcing them.
    def failEval[A](name: String): Eval[A] = Eval.later(sys.error(s"Unexpected question $name"))
    val mutedOnly = Facts[Eval](
      preference = failEval("preference"),
      muted = Eval.now(true),
      dnd = failEval("dnd"),
      overrideDnD = failEval("overrideDnD"),
      directMessage = failEval("directMessage"),
      mention = failEval("mention")
    )
    assert(!policy(mutedOnly).value)

    // 3. Exhaustive agreement across all 64 fact combinations.
    for
      pref <- Preference.values
      muted <- List(false, true)
      dnd <- List(false, true)
      overrideDnD <- List(false, true)
      directMessage <- List(false, true)
      mention <- List(false, true)
    do
      val facts = Facts[Id](pref, muted, dnd, overrideDnD, directMessage, mention)
      val expected = notifyUser(facts)
      val ask = Slack.reader(facts)
      val alg = select[Fact, Boolean](ask)

      assert(fields(ask) == facts)
      assert(interpret(notifications)(ask) == expected)
      assert(policy(facts) == expected && fromProgram(facts) == expected)
      assert(Slack.ordered.evaluateFirst(facts).output.map(_.decision) == Some(expected))
      assert(table.evaluateSingle(facts).output.map(_.map(_.decision)) == Right(Some(expected)))
      assert(program.foldMap(ask) == expected)
      assert(run(explicit)(ask) == Right(expected))
      assert(cata(explicit)(alg) == expected)
      assert(cata(tree)(alg) == expected)
      assert(hylo(Start)(next)(alg) == expected)
      assert(run(tree)(ask) == Right(expected))

      val trace = explain(ask)
      val (steps, decision) = program.foldMap(trace).run
      assert(decision == expected)
      assert(interpret(notifications)(trace).run == (steps, decision))
      assert(policy(fields(trace)).run == (steps, decision))
      assert(roundTrip.foldMap(trace).run == (steps, decision))
      assert(run(directTree)(trace).run == (steps, Right(decision)))
      def agrees[X](s: Step[Fact, X]): Boolean = ask(s.question) == s.answer
      assert(paths.filter(_.steps.forall(agrees(_))) == Vector(Path(steps, decision)))
      assert(run(explicit)(trace).run == (steps, Right(decision)))

    println("Slack: expressions, Free, tagless final, trees and Decisions4s agree on all 64 inputs.")
