import cats.{Id, ~>}
import cats.data.WriterT
import cats.free.Cofree
import higherkindness.droste.{Algebra, Coalgebra, Embed}
import Decisions.*, Decisions.given
import Schemes.*, Schemes.given

/** An intentionally incomplete policy with ordered questions. */
object Slack:
  import Decisions.*

  enum Preference:
    case Everything, Mentions
  enum Outcome:
    case SendEverything, SendMention, SuppressMuted, SuppressDnD

  enum Question[A]:
    case Muted extends Question[Boolean]
    case InDnD extends Question[Boolean]
    case DnDOverride extends Question[Boolean]
    case Channel extends Question[Preference]
    case Mention extends Question[Boolean]

  import Question.*
  import Outcome.*

  given AnswerSpace[Question] with
    def values[A](q: Question[A]): Vector[A] = q match
      case Muted       => Vector(true, false)
      case InDnD       => Vector(true, false)
      case DnDOverride => Vector(true, false)
      case Channel     => Preference.values.toVector
      case Mention     => Vector(true, false)

  case class Context(
      preference: Preference = Preference.Everything,
      muted: Boolean = false,
      dnd: Boolean = false,
      overrideDnD: Boolean = false,
      mention: Boolean = false
  ):
    def answer[A](q: Question[A]): A = q match
      case Muted       => muted
      case InDnD       => dnd
      case DnDOverride => overrideDnD
      case Channel     => preference
      case Mention     => mention

  def reader(context: Context): (Question ~> Id) =
    new (Question ~> Id):
      def apply[A](q: Question[A]): A = context.answer(q)

  private def step[A](q: Question[A], a: A): Step[Question, A] = Step(q, a)
  private val unmuted = Vector[Step[Question, ?]](step(Muted, false))
  private val preference = unmuted :+ step(InDnD, false)

  val mutedPath = Path(Vector[Step[Question, ?]](step(Muted, true)), SuppressMuted)
  val dndPath = Path(unmuted ++ Vector(step(InDnD, true), step(DnDOverride, false)), SuppressDnD)
  val everythingPath = Path(preference :+ step(Channel, Preference.Everything), SendEverything)
  val mentionPath = Path(preference ++ Vector(step(Channel, Preference.Mentions), step(Mention, true)), SendMention)
  val paths: Vector[Path[Question, Outcome]] = Vector(mutedPath, dndPath, everythingPath, mentionPath)

  type L[R] = View[Question, Option[Outcome], R]
  type Model = Policy[Question, Outcome]
  // These count leaves. A single missing leaf can stand for many contexts.
  case class Stats(questions: Int, covered: Int, missing: Int)
  val statistics = Algebra[L, Stats] {
    case Left(Some(_)) => Stats(0, 1, 0)
    case Left(None) => Stats(0, 0, 1)
    case Right(b) =>
      val xs = b.edges.map(_._2)
      Stats(1 + xs.map(_.questions).sum, xs.map(_.covered).sum, xs.map(_.missing).sum)
  }
  val program = compose[Question, Outcome, Model](paths).toOption.get
  type Cached = Cofree[L, Stats]
  given statsEmbed: Embed[L, Cached] = cachedEmbed(statistics)
  val cachedProgram = compose[Question, Outcome, Cached](paths).toOption.get
  val overridePath = Path(unmuted ++ Vector(step(InDnD, true), step(DnDOverride, true),
    step(Channel, Preference.Everything)), SendEverything)

  // First exercise. A single path suffices to see ana, cata and hylo.
  // None means a different answer was taken. Some(Nil) means success.
  type Cursor = Option[List[Step[Question, ?]]]
  def follow(path: Path[Question, Outcome]): Coalgebra[L, Cursor] =
    Coalgebra {
      case None => Left(None)
      case Some(Nil) => Left(Some(path.result))
      case Some(head :: tail) =>
        Right(choices(head.question)(a => Option.when(a == head.answer)(tail)))
    }

  def decideWith(ctx: Context): Algebra[L, Option[Outcome]] = Algebra {
    case Left(result) => result
    case Right(b) =>
      val answer = ctx.answer(b.question)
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
    def child(t: Cached, s: Step[Question, ?]): Cached =
      val b = t.tail.value.toOption.get
      b.edges.find((a, _) => Step(b.question, a) == s).get._2
    def sibling(t: Cached) = child(child(t, step(Muted, false)), step(InDnD, false))
    assert(sibling(after) eq sibling(original))
    val again = insert(after, additional).toOption.get
    assert((again eq after) && rebuilt == 5)
    val conflict = additional.copy(result = SuppressDnD)
    assert(insert(after, conflict) == Left(Error.ConflictingOutcome))
    assert(rebuilt == 5)
    assert(compose[Question, Outcome, Cached](paths :+ mutedPath.copy(result = SendEverything))
      == Left(Error.ConflictingOutcome))
    assert(insert(program, mutedPath).exists(_ eq program))
    val updated = insert(program, additional).toOption.get
    assert(annotate[L, Model, Stats](updated)(statistics).head == after.head)
    val expectedRoutes = routes(program)
    assert(expectedRoutes.toSet == paths.toSet)
    for ps <- paths.permutations do
      val policy = compose[Question, Outcome, Model](ps).toOption.get
      assert(routes(policy) == expectedRoutes)
      val cached = compose[Question, Outcome, Cached](ps).toOption.get
      assert(cached.head == original.head)
    assert(insert(program, mutedPath.copy(result = SendEverything)) == Left(Error.ConflictingOutcome))
    assert(insert(program, Path(unmuted, SendEverything)) == Left(Error.PathEndsAtBranch))
    assert(insert(program, Path(Vector[Step[Question, ?]](step(InDnD, true)), SendEverything)) == Left(Error.DifferentQuestions))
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
      val expected = annotate[L, Model, Stats](compose[Question, Outcome, Model](subset).toOption.get)(statistics)
      val cached = compose[Question, Outcome, Cached](order).toOption.get
      assert(equivalent(cached, expected))
    var snapshots = 0
    var missing = 0
    var stillMissing = 0
    // Independent specification, without using paths or the tree builder.
    def decide(c: Context, withOverride: Boolean): Option[Outcome] =
      if c.muted then Some(SuppressMuted)
      else if c.dnd && !c.overrideDnD then Some(SuppressDnD)
      else if c.dnd && !withOverride then None
      else if c.preference == Preference.Everything then Some(SendEverything)
      else if !c.dnd && c.mention then Some(SendMention)
      else None
    for
      pref <- Preference.values
      muted <- List(false, true)
      dnd <- List(false, true)
      overrideDnD <- List(false, true)
      mention <- List(false, true)
    do
      val ctx = Context(pref, muted, dnd, overrideDnD, mention)
      val alg = decideWith(ctx)
      val expectedOne = Option.when(!muted && dnd && !overrideDnD)(SuppressDnD)
      assert(cata(one)(alg) == expectedOne && hylo(seed)(grow)(alg) == expectedOne)
      def agrees[X](s: Step[Question, X]): Boolean = ctx.answer(s.question) == s.answer
      val expected = paths.find(_.steps.forall(agrees(_)))
      val result = run(program)(reader(ctx))
      assert(result == Right(expected.map(_.result)))
      assert(result == Right(decide(ctx, false)))
      assert(evaluate[Question, Id, Cached, Option[Outcome]](original)(reader(ctx)) == result)
      val revised = run(updated)(reader(ctx))
      assert(revised == Right(decide(ctx, true)))
      if result == Right(None) then missing += 1
      if revised == Right(None) then stillMissing += 1
      type Trace[X] = WriterT[Id, Vector[Step[Question, ?]], X]
      val trace = new (Question ~> Trace):
        def apply[X](q: Question[X]): Trace[X] =
          val a = ctx.answer(q)
          WriterT[Id, Vector[Step[Question, ?]], X]((Vector(Step(q, a)), a))
      val (taken, traced) = run(program)(trace).run
      assert(traced == result)
      expected.foreach(p => assert(taken == p.steps))
      assert(evaluate[Question, Id, Cached, Option[Outcome]](after)(reader(ctx)) == revised)
      snapshots += 1
    assert((snapshots, missing, stillMissing) == (32, 6, 4))
    println(s"Slack: $snapshots contexts, $missing -> $stillMissing uncovered, ${original.head.missing} -> ${after.head.missing} holes.")
    println("  65 subset/order combinations, 5 new annotations, duplicate root and unchanged sibling shared.")
