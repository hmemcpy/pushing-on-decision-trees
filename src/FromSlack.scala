import cats.{Id, ~>}
import cats.free.Free
import higherkindness.droste.Coalgebra
import Decisions.*, Decisions.given
import Schemes.*
import Slack.{Facts, Fact, Preference}
import Slack.given
import Slack.Fact.*

/** Complete warm-up model for a small slice of Slack's notification flowchart.
  * Starts from a plain continuation tree, lifts it to Free, then unfolds it with ana.
  */
object FromSlack:

  // --- Continuation tree -> Free ---

  enum Tree:
    case Leaf(outcome: Boolean)
    case Node[X](fact: Fact[X], next: X => Tree) extends Tree

  import Tree.*

  val preferences = Node(Channel, {
    case Preference.Everything => Leaf(true)
    case Preference.Mentions =>
      Node(DirectMessage, dm =>
        if dm then Leaf(true)
        else Node(Mention, mentioned => Leaf(mentioned)))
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

  // Node's continuation (X => Tree) is already the callback shape of Free.flatMap.
  def toProgram(tree: Tree): Free[Fact, Boolean] = tree match
    case Leaf(value) => Free.pure(value)
    case Node(q, next) => Free.liftF(q).flatMap(a => toProgram(next(a)))

  val program = toProgram(notifications)

  // --- Explicit stages -> Coalgebra ---

  enum Stage:
    case Start, CheckDnD, CheckOverride, CheckChannel, CheckDirectMessage, CheckMention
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
      case Preference.Mentions => CheckDirectMessage
    })
    case CheckDirectMessage => Right(choices(DirectMessage)(a => if a then Finish(true) else CheckMention))
    case CheckMention => Right(choices(Mention)(a => Finish(a)))
    case Finish(result) => Left(result)
  }

  def check(): Unit =
    val tree = ana[L, Stage, Model](Start)(next)
    val explicit = tabulate(program)
    val paths = routes(tree.map(Option(_)))
    assert(routes(explicit.map(Option(_))) == paths)

    for
      pref <- Preference.values
      muted <- List(false, true)
      dnd <- List(false, true)
      overrideDnD <- List(false, true)
      directMessage <- List(false, true)
      mention <- List(false, true)
    do
      val facts = Facts(pref, muted, dnd, overrideDnD, directMessage, mention)
      val expected = !muted && (!dnd || overrideDnD) && (pref == Preference.Everything || directMessage || mention)
      val ask = Slack.reader(facts)
      val alg = select[Fact, Boolean](ask)

      assert(choose(notifications)(ask) == expected)
      assert(program.foldMap(ask) == expected)
      assert(run(explicit)(ask) == Right(expected))
      assert(cata(explicit)(alg) == expected)
      assert(cata(tree)(alg) == expected)
      assert(hylo(Start)(next)(alg) == expected)
      assert(run(tree)(ask) == Right(expected))

      val (steps, decision) = program.foldMap(explain(ask)).run
      assert(decision == expected)
      def agrees[X](s: Step[Fact, X]): Boolean = ask(s.question) == s.answer
      assert(paths.filter(_.steps.forall(agrees(_))) == Vector(Path(steps, decision)))
      assert(run(explicit)(explain(ask)).run == (steps, Right(decision)))

    println("Slack warm-up: Id, Writer and the tree interpreters agree on all 64 inputs. Each trace matches the selected route.")
