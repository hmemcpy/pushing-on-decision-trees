import cats.{Id, ~>}
import higherkindness.droste.{Algebra, Coalgebra}
import Decisions.*, Decisions.given
import Schemes.*
import Slack.{Facts, Fact, Outcome, Preference}
import Slack.given
import Slack.Outcome.*
import Slack.Fact.*

/** A complete model of the small slice; the composed policy in Slack is partial.
  * The policy supplies the questions. The caller supplies the answers.
  */
object FromSlack:
  enum Tree:
    case Leaf(outcome: Outcome)
    case Node[X](fact: Fact[X], next: X => Tree) extends Tree

  import Tree.*

  val preferences = Node(Channel, {
    case Preference.Everything => Leaf(SendEverything)
    case Preference.Mentions =>
      Node(Mention, mentioned => Leaf(if mentioned then SendMention else SuppressNoMention))
  })

  val notifications = Node(Muted, muted =>
    if muted then Leaf(SuppressMuted)
    else Node(InDnD, dnd =>
      if !dnd then preferences
      else Node(DnDOverride, overrideDnD =>
        if overrideDnD then preferences else Leaf(SuppressDnD))))

  def choose(tree: Tree)(ask: Fact ~> Id): Outcome = tree match
    case Leaf(result) => result
    case Node(fact, next) => choose(next(ask(fact)))(ask)

  enum Stage:
    case Start, CheckDnD, CheckOverride, CheckChannel, CheckMention
    case Finish(result: Outcome)
  import Stage.*

  type L[R] = View[Fact, Outcome, R]
  type Model = Decisions.Tree[Fact, Outcome]

  val next = Coalgebra[L, Stage] {
    case Start => Right(choices(Muted)(a => if a then Finish(SuppressMuted) else CheckDnD))
    case CheckDnD => Right(choices(InDnD)(a => if a then CheckOverride else CheckChannel))
    case CheckOverride => Right(choices(DnDOverride)(a => if a then CheckChannel else Finish(SuppressDnD)))
    case CheckChannel => Right(choices(Channel) {
      case Preference.Everything => Finish(SendEverything)
      case Preference.Mentions => CheckMention
    })
    case CheckMention => Right(choices(Mention)(a => Finish(if a then SendMention else SuppressNoMention)))
    case Finish(result) => Left(result)
  }

  def select(ask: Fact ~> Id): Algebra[L, Outcome] = Algebra {
    case Left(result) => result
    case Right(b) =>
      val answer = ask(b.question)
      b.edges.find(_._1 == answer).get._2
  }

  def check(): Unit =
    val tree = ana[L, Stage, Model](Start)(next)
    for
      pref <- Preference.values
      muted <- List(false, true)
      dnd <- List(false, true)
      overrideDnD <- List(false, true)
      mention <- List(false, true)
    do
      val facts = Facts(pref, muted, dnd, overrideDnD, mention)
      val expected =
        if muted then SuppressMuted
        else if dnd && !overrideDnD then SuppressDnD
        else if pref == Preference.Everything then SendEverything
        else if mention then SendMention
        else SuppressNoMention
      val ask = Slack.reader(facts)
      val alg = select(ask)
      assert(choose(notifications)(ask) == expected)
      assert(cata(tree)(alg) == expected)
      assert(hylo(Start)(next)(alg) == expected)
      assert(run(tree)(ask) == Right(expected))
    println("Slack warm-up: direct recursion, ana + cata, hylo and a single-path walk agree on all 32 inputs.")
