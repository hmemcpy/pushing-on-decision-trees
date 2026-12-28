import decisions4s.{HKD, LiteralShow}
import cats.{Id, ~>}
import cats.free.Cofree
import higherkindness.droste.{Algebra, Coalgebra, Embed}
import Decisions.*, Decisions.given
import Schemes.*, Schemes.given

/** Partial Slack notification policy assembled incrementally from typed paths. */
object Slack:

  // --- Domain model ---

  enum Preference derives Finite:
    case Everything, Mentions

  case class Facts[F[_]](
      preference: F[Preference],
      muted: F[Boolean],
      dnd: F[Boolean],
      overrideDnD: F[Boolean],
      directMessage: F[Boolean],
      mention: F[Boolean]
  ) derives HKD

  val schema: Schema[Facts] = new Schema[Facts]
  export schema.{Question as Fact, questions as q, reader, fields}
  given (Fact ~> Finite) = reader(HKD.gatherGivens[Facts, Finite])

  // Author the complete policy directly as a first-match table.
  lazy val ordered =
    import decisions4s.{DecisionTable, HitPolicy, OutputValue, Rule, it}
    import decisions4s.exprs.UnaryTest
    import Tables.given
    type Out[F[_]] = Tables.Result[Boolean, F]
    val any = HKD[Facts].pure[UnaryTest]([A] => () => it.catchAll[A])
    def rule(when: Facts[UnaryTest], send: Boolean) =
      Rule[Facts, Out](when, Tables.Result[Boolean, OutputValue](send))
    DecisionTable[Facts, Out, HitPolicy.First](List(
      rule(any.copy(muted = it.isTrue), false),
      rule(any.copy(dnd = it.isTrue, overrideDnD = it.isFalse), false),
      rule(any.copy(preference = it.equalsTo(Preference.Everything)), true),
      rule(any.copy(directMessage = it.isTrue), true),
      rule(any.copy(mention = it.isTrue), true),
      rule(any, false)
    ), "Notify", HitPolicy.First)

  def decisionTable(rows: Vector[Path[Fact, Boolean]]) =
    import Tables.given
    Tables.single(schema, "Notify")(rows, HKD.gatherGivens[Facts, LiteralShow])

  // --- Policy paths ---

  private def step[A](q: Fact[A], a: A): Step[Fact, A] = Step(q, a)
  private val unmuted = Vector[Step[Fact, ?]](step(q.muted, false))
  private val preference = unmuted :+ step(q.dnd, false)
  private val mentionsOnly = preference :+ step(q.preference, Preference.Mentions)

  val mutedPath = Path(Vector[Step[Fact, ?]](step(q.muted, true)), false)
  val dndPath = Path(unmuted ++ Vector(step(q.dnd, true), step(q.overrideDnD, false)), false)
  val everythingPath = Path(preference :+ step(q.preference, Preference.Everything), true)
  val dmPath = Path(mentionsOnly :+ step(q.directMessage, true), true)
  val mentionPath = Path(mentionsOnly ++ Vector(step(q.directMessage, false), step(q.mention, true)), true)
  val paths: Vector[Path[Fact, Boolean]] = Vector(mutedPath, dndPath, everythingPath, dmPath, mentionPath)

  val overridePath = Path(
    unmuted ++ Vector(step(q.dnd, true), step(q.overrideDnD, true), step(q.preference, Preference.Everything)),
    true
  )

  // --- Coverage annotations and composed policies ---

  type L[R] = Layer[Fact, Option[Boolean], R]
  type Model = PartialTree[Fact, Boolean]

  // Counts tree leaves; one missing leaf can represent multiple input contexts.
  case class Stats(questions: Int, covered: Int, missing: Int)

  val statistics = Algebra[L, Stats] {
    case Left(Some(_)) => Stats(0, 1, 0)
    case Left(None)    => Stats(0, 0, 1)
    case Right(b) =>
      val xs = b.edges.map(_._2)
      Stats(1 + xs.map(_.questions).sum, xs.map(_.covered).sum, xs.map(_.missing).sum)
  }

  lazy val partial = compose[Fact, Boolean, Model](paths).toOption.get

  type Annotated = Cofree[L, Stats]
  given statsEmbed: Embed[L, Annotated] = cachedEmbed(statistics)
  lazy val annotated = compose[Fact, Boolean, Annotated](paths).toOption.get

  // Single-path unfold: None means we took a different branch, Some(Nil) means we matched.
  type Cursor = Option[List[Step[Fact, ?]]]

  def follow(path: Path[Fact, Boolean]): Coalgebra[L, Cursor] =
    Coalgebra {
      case None => Left(None)
      case Some(Nil) => Left(Some(path.result))
      case Some(head :: tail) =>
        Right(choices(head.question)(a => Option.when(a == head.answer)(tail)))
    }

  def check(): Unit =
    // 1. Single-path ana, cata, and hylo.
    val seed: Cursor = Some(dndPath.steps.toList)
    val grow = follow(dndPath)
    val one = ana[L, Cursor, Model](seed)(grow)
    assert(pathsOf(one) == Vector(dndPath))
    assert(cata(one)(statistics) == Stats(3, 1, 3))
    assert(hylo(seed)(grow)(statistics) == Stats(3, 1, 3))

    // 2. Incremental insertion, structural sharing, and conflict checks.
    val original = annotated
    assert(original.head == Stats(6, 5, 2))

    var rebuilt = 0
    given statsEmbed: Embed[L, Annotated] with
      def algebra = Algebra { layer =>
        rebuilt += 1
        Slack.statsEmbed.algebra(layer)
      }

    val additional = overridePath
    val after = insert(original, additional).toOption.get
    assert(rebuilt == 5 && after.head == Stats(7, 6, 2))

    def child(t: Annotated, s: Step[Fact, ?]): Annotated =
      val b = t.tail.value.toOption.get
      b.edges.find((a, _) => Step(b.question, a) == s).get._2
    def sibling(t: Annotated) = child(child(t, step(q.muted, false)), step(q.dnd, false))
    assert(sibling(after) eq sibling(original))

    val again = insert(after, additional).toOption.get
    assert((again eq after) && rebuilt == 5)

    val conflict = additional.copy(result = false)
    assert(insert(after, conflict) == Left(Error.ConflictingOutcome))
    assert(rebuilt == 5)
    assert(compose[Fact, Boolean, Annotated](paths :+ mutedPath.copy(result = true))
      == Left(Error.ConflictingOutcome))
    assert(insert(partial, mutedPath).exists(_ eq partial))

    val updated = insert(partial, additional).toOption.get
    assert(annotate[L, Model, Stats](updated)(statistics).head == after.head)

    // 3. Order independence and domain validation errors.
    val allPaths = pathsOf(partial.map(Option(_))) // Includes uncovered leaves.
    val expectedPaths = pathsOf(partial)
    assert(expectedPaths.toSet == paths.toSet)
    for ps <- paths.permutations do
      val policy = compose[Fact, Boolean, Model](ps).toOption.get
      assert(pathsOf(policy) == expectedPaths)
      val cached = compose[Fact, Boolean, Annotated](ps).toOption.get
      assert(cached.head == original.head)

    assert(insert(partial, mutedPath.copy(result = true)) == Left(Error.ConflictingOutcome))
    assert(insert(partial, Path(unmuted, true)) == Left(Error.PathEndsAtBranch))
    assert(insert(partial, Path(Vector[Step[Fact, ?]](step(q.dnd, true)), true)) == Left(Error.DifferentQuestions))
    assert(insert(partial, mutedPath.copy(steps = mutedPath.steps :+ step(q.dnd, true))) == Left(Error.PathPastLeaf))
    assert(Branch.checked(q.muted, Vector(true -> 1, true -> 2)) == Left(Error.DuplicateAnswer))
    assert(Branch.checked(q.muted, Vector(true -> 1)) == Left(Error.MissingAnswer))

    // 4. Every subset and insertion order produces the exact same annotated tree.
    def equivalent(x: Annotated, y: Annotated): Boolean =
      x.head == y.head && ((x.tail.value, y.tail.value) match
        case (Left(a), Left(b)) => a == b
        case (Right(a), Right(b)) =>
          a.question == b.question && a.edges.map(_._1) == b.edges.map(_._1) &&
            a.edges.zip(b.edges).forall { case ((_, l), (_, r)) => equivalent(l, r) }
        case _ => false)

    for n <- 0 to paths.size; subset <- paths.combinations(n); order <- subset.permutations do
      val expected = annotate[L, Model, Stats](compose[Fact, Boolean, Model](subset).toOption.get)(statistics)
      val cached = compose[Fact, Boolean, Annotated](order).toOption.get
      assert(equivalent(cached, expected))

    // 5. Exhaustive check across all 64 fact combinations against an independent spec.
    def decide(c: Facts[Id], withOverride: Boolean): Option[Boolean] =
      if c.muted then Some(false)
      else if c.dnd && !c.overrideDnD then Some(false)
      else if c.dnd && !withOverride then None
      else if c.preference == Preference.Everything then Some(true)
      else if !c.dnd && (c.directMessage || c.mention) then Some(true)
      else None

    val partialTable = decisionTable(paths)
    val extendedTable = decisionTable(pathsOf(updated))
    val overlapping = decisionTable(paths :+ mutedPath)
    val repeated = mutedPath.copy(steps = mutedPath.steps ++ mutedPath.steps)
    assert(scala.util.Try(decisionTable(Vector(repeated))).failed.get.isInstanceOf[IllegalArgumentException])
    var snapshots = 0
    var missing = 0
    var stillMissing = 0
    for
      pref <- Preference.values
      muted <- List(false, true)
      dnd <- List(false, true)
      overrideDnD <- List(false, true)
      directMessage <- List(false, true)
      mention <- List(false, true)
    do
      val facts = Facts[Id](pref, muted, dnd, overrideDnD, directMessage, mention)
      val alg = select[Fact, Option[Boolean]](reader(facts))
      val expectedOne = Option.when(!muted && dnd && !overrideDnD)(false)
      assert(cata(one)(alg) == expectedOne && hylo(seed)(grow)(alg) == expectedOne)

      def agrees[X](s: Step[Fact, X]): Boolean = s.question.extract(facts) == s.answer
      val expected = paths.find(_.steps.forall(agrees(_)))
      val result = run(partial)(reader(facts))
      assert(result == Right(expected.map(_.result)))
      assert(result == Right(decide(facts, false)))
      assert(partialTable.evaluateSingle(facts).output.map(_.map(_.decision)) == Right(decide(facts, false)))
      assert(overlapping.evaluateSingle(facts).output.isLeft == muted)
      assert(evaluate[Fact, Id, Annotated, Option[Boolean]](original)(reader(facts)) == result)

      val revised = run(updated)(reader(facts))
      assert(revised == Right(decide(facts, true)))
      assert(extendedTable.evaluateSingle(facts).output.map(_.map(_.decision)) == Right(decide(facts, true)))
      if result == Right(None) then missing += 1
      if revised == Right(None) then stillMissing += 1

      val (taken, traced) = run(partial)(explain(reader(facts))).run
      assert(traced == result)
      assert(allPaths.filter(_.steps.forall(agrees(_))) == Vector(Path(taken, expected.map(_.result))))
      assert(evaluate[Fact, Id, Annotated, Option[Boolean]](after)(reader(facts)) == revised)
      snapshots += 1

    assert((snapshots, missing, stillMissing) == (64, 10, 6))
    println(s"Slack: $snapshots contexts, $missing -> $stillMissing uncovered, ${original.head.missing} -> ${after.head.missing} holes.")
    println("  326 subset/order combinations, 5 new annotations, duplicate root and unchanged sibling shared.")
