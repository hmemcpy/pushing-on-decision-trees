import cats.{Id, ~>}
import cats.data.WriterT
import cats.free.Cofree
import higherkindness.droste.{Algebra, Coalgebra, Embed}
import Decisions.*, Decisions.given
import Schemes.*, Schemes.given

/** An intentionally incomplete policy with ordered questions. */
object Slack:

  enum Preference:
    case Everything, Mentions
  enum Fact[A]:
    case Muted extends Fact[Boolean]
    case InDnD extends Fact[Boolean]
    case DnDOverride extends Fact[Boolean]
    case Channel extends Fact[Preference]
    case Mention extends Fact[Boolean]

  import Fact.*

  case class Facts(
      preference: Preference = Preference.Everything,
      muted: Boolean = false,
      dnd: Boolean = false,
      overrideDnD: Boolean = false,
      mention: Boolean = false
  ):
    def answer[A](q: Fact[A]): A = q match
      case Muted       => muted
      case InDnD       => dnd
      case DnDOverride => overrideDnD
      case Channel     => preference
      case Mention     => mention

  def reader(facts: Facts): (Fact ~> Id) =
    new (Fact ~> Id):
      def apply[A](q: Fact[A]): A = facts.answer(q)

  given AnswerSpace[Fact] with
    def values[A](q: Fact[A]): Vector[A] = q match
      case Muted       => Vector(true, false)
      case InDnD       => Vector(true, false)
      case DnDOverride => Vector(true, false)
      case Channel     => Preference.values.toVector
      case Mention     => Vector(true, false)

  private def step[A](q: Fact[A], a: A): Step[Fact, A] = Step(q, a)
  private val unmuted = Vector[Step[Fact, ?]](step(Muted, false))
  private val preference = unmuted :+ step(InDnD, false)

  val mutedPath = Path(Vector[Step[Fact, ?]](step(Muted, true)), false)
  val dndPath = Path(unmuted ++ Vector(step(InDnD, true), step(DnDOverride, false)), false)
  val everythingPath = Path(preference :+ step(Channel, Preference.Everything), true)
  val mentionPath = Path(preference ++ Vector(step(Channel, Preference.Mentions), step(Mention, true)), true)
  val paths: Vector[Path[Fact, Boolean]] = Vector(mutedPath, dndPath, everythingPath, mentionPath)

  type L[R] = View[Fact, Option[Boolean], R]
  type Model = Policy[Fact, Boolean]
  // These count leaves. A single missing leaf can stand for many contexts.
  case class Stats(questions: Int, covered: Int, missing: Int)
  val statistics = Algebra[L, Stats] {
    case Left(Some(_)) => Stats(0, 1, 0)
    case Left(None) => Stats(0, 0, 1)
    case Right(b) =>
      val xs = b.edges.map(_._2)
      Stats(1 + xs.map(_.questions).sum, xs.map(_.covered).sum, xs.map(_.missing).sum)
  }
  val program = compose[Fact, Boolean, Model](paths).toOption.get
  type Cached = Cofree[L, Stats]
  given statsEmbed: Embed[L, Cached] = cachedEmbed(statistics)
  val cachedProgram = compose[Fact, Boolean, Cached](paths).toOption.get
  val overridePath = Path(unmuted ++ Vector(step(InDnD, true), step(DnDOverride, true),
    step(Channel, Preference.Everything)), true)

  // First exercise. A single path suffices to see ana, cata and hylo.
  // None means a different answer was taken. Some(Nil) means success.
  type Cursor = Option[List[Step[Fact, ?]]]
  def follow(path: Path[Fact, Boolean]): Coalgebra[L, Cursor] =
    Coalgebra {
      case None => Left(None)
      case Some(Nil) => Left(Some(path.result))
      case Some(head :: tail) =>
        Right(choices(head.question)(a => Option.when(a == head.answer)(tail)))
    }

  def decideWith(ask: Fact ~> Id): Algebra[L, Option[Boolean]] = Algebra {
    case Left(result) => result
    case Right(b) =>
      val answer = ask(b.question)
      b.edges.find(_._1 == answer).get._2 // closed enums, exhaustive edges
  }

  def check(): Unit =
    val seed: Cursor = Some(dndPath.steps.toList)
    val grow = follow(dndPath)
    val one = ana[L, Cursor, Model](seed)(grow)
    assert(routes(one) == Vector(dndPath))
    assert(cata(one)(statistics) == Stats(3, 1, 3))
    assert(hylo(seed)(grow)(statistics) == Stats(3, 1, 3))
    val original = cachedProgram
    assert(original.head == Stats(5, 4, 2))
    var rebuilt = 0
    given statsEmbed: Embed[L, Cached] with
      def algebra = Algebra { layer =>
        rebuilt += 1
        Slack.statsEmbed.algebra(layer)
      }
    val additional = overridePath
    val after = insert(original, additional).toOption.get
    assert(rebuilt == 5 && after.head == Stats(6, 5, 2))
    def child(t: Cached, s: Step[Fact, ?]): Cached =
      val b = t.tail.value.toOption.get
      b.edges.find((a, _) => Step(b.question, a) == s).get._2
    def sibling(t: Cached) = child(child(t, step(Muted, false)), step(InDnD, false))
    assert(sibling(after) eq sibling(original))
    val again = insert(after, additional).toOption.get
    assert((again eq after) && rebuilt == 5)
    val conflict = additional.copy(result = false)
    assert(insert(after, conflict) == Left(Error.ConflictingOutcome))
    assert(rebuilt == 5)
    assert(compose[Fact, Boolean, Cached](paths :+ mutedPath.copy(result = true))
      == Left(Error.ConflictingOutcome))
    assert(insert(program, mutedPath).exists(_ eq program))
    val updated = insert(program, additional).toOption.get
    assert(annotate[L, Model, Stats](updated)(statistics).head == after.head)
    val expectedRoutes = routes(program)
    assert(expectedRoutes.toSet == paths.toSet)
    for ps <- paths.permutations do
      val policy = compose[Fact, Boolean, Model](ps).toOption.get
      assert(routes(policy) == expectedRoutes)
      val cached = compose[Fact, Boolean, Cached](ps).toOption.get
      assert(cached.head == original.head)
    assert(insert(program, mutedPath.copy(result = true)) == Left(Error.ConflictingOutcome))
    assert(insert(program, Path(unmuted, true)) == Left(Error.PathEndsAtBranch))
    assert(insert(program, Path(Vector[Step[Fact, ?]](step(InDnD, true)), true)) == Left(Error.DifferentQuestions))
    assert(insert(program, mutedPath.copy(steps = mutedPath.steps :+ step(InDnD, true))) == Left(Error.PathPastLeaf))
    assert(Branch.checked(Muted, Vector(true -> 1, true -> 2)) == Left(Error.DuplicateAnswer))
    assert(Branch.checked(Muted, Vector(true -> 1)) == Left(Error.MissingAnswer))
    // Property over every subset and insertion order. Compare complete
    // annotated subtrees, since equal root counts can hide a wrong edge.
    def equivalent(x: Cached, y: Cached): Boolean =
      x.head == y.head && ((x.tail.value, y.tail.value) match
        case (Left(a), Left(b)) => a == b
        case (Right(a), Right(b)) =>
          a.question == b.question && a.edges.map(_._1) == b.edges.map(_._1) &&
            a.edges.zip(b.edges).forall { case ((_, l), (_, r)) => equivalent(l, r) }
        case _ => false)
    for n <- 0 to paths.size; subset <- paths.combinations(n); order <- subset.permutations do
      val expected = annotate[L, Model, Stats](compose[Fact, Boolean, Model](subset).toOption.get)(statistics)
      val cached = compose[Fact, Boolean, Cached](order).toOption.get
      assert(equivalent(cached, expected))
    var snapshots = 0
    var missing = 0
    var stillMissing = 0
    // Independent specification, without using paths or the tree builder.
    def decide(c: Facts, withOverride: Boolean): Option[Boolean] =
      if c.muted then Some(false)
      else if c.dnd && !c.overrideDnD then Some(false)
      else if c.dnd && !withOverride then None
      else if c.preference == Preference.Everything then Some(true)
      else if !c.dnd && c.mention then Some(true)
      else None
    for
      pref <- Preference.values
      muted <- List(false, true)
      dnd <- List(false, true)
      overrideDnD <- List(false, true)
      mention <- List(false, true)
    do
      val facts = Facts(pref, muted, dnd, overrideDnD, mention)
      val alg = decideWith(reader(facts))
      val expectedOne = Option.when(!muted && dnd && !overrideDnD)(false)
      assert(cata(one)(alg) == expectedOne && hylo(seed)(grow)(alg) == expectedOne)
      def agrees[X](s: Step[Fact, X]): Boolean = facts.answer(s.question) == s.answer
      val expected = paths.find(_.steps.forall(agrees(_)))
      val result = run(program)(reader(facts))
      assert(result == Right(expected.map(_.result)))
      assert(result == Right(decide(facts, false)))
      assert(evaluate[Fact, Id, Cached, Option[Boolean]](original)(reader(facts)) == result)
      val revised = run(updated)(reader(facts))
      assert(revised == Right(decide(facts, true)))
      if result == Right(None) then missing += 1
      if revised == Right(None) then stillMissing += 1
      type Trace[X] = WriterT[Id, Vector[Step[Fact, ?]], X]
      val trace = new (Fact ~> Trace):
        def apply[X](q: Fact[X]): Trace[X] =
          val a = facts.answer(q)
          WriterT[Id, Vector[Step[Fact, ?]], X]((Vector(Step(q, a)), a))
      val (taken, traced) = run(program)(trace).run
      assert(traced == result)
      expected.foreach(p => assert(taken == p.steps))
      assert(evaluate[Fact, Id, Cached, Option[Boolean]](after)(reader(facts)) == revised)
      snapshots += 1
    assert((snapshots, missing, stillMissing) == (32, 6, 4))
    println(s"Slack: $snapshots contexts, $missing -> $stillMissing uncovered, ${original.head.missing} -> ${after.head.missing} holes.")
    println("  65 subset/order combinations, 5 new annotations, duplicate root and unchanged sibling shared.")
