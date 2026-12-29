import decisions4s.{HKD, LiteralShow}
import cats.{Id, ~>}
import cats.free.{Cofree, Free}
import higherkindness.droste.{Algebra, Embed}
import Decisions.*, Decisions.given
import Schemes.*, Schemes.given

/** Partial Slack notification policy unfolded from typed paths. */
object SlackPaths:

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
  export schema.{Question, questions as q, reader, fields}
  given (Question ~> Finite) = reader(HKD.gatherGivens[Facts, Finite])

  def decisionTable(rows: Seq[Path[Question, Boolean]]) =
    import Tables.given
    Tables.single(schema, "Notify")(rows.toVector, HKD.gatherGivens[Facts, LiteralShow])

  // --- Policy paths ---

  extension [A](question: Question[A])
    def apply(answer: A): Step[Question, A] = Step(question, answer)

  type Rule = Path[Question, Boolean]
  val Send = true
  val Suppress = false

  private val unmuted: List[Step[Question, ?]] = List(q.muted(false))
  private val inDnD = unmuted :+ q.dnd(true)
  private val preference = unmuted :+ q.dnd(false)
  private val mentionsOnly = preference :+ q.preference(Preference.Mentions)
  private val everything = q.preference(Preference.Everything)

  val mutedPath: Rule = Path(List(q.muted(true)), Suppress)
  val dndPath: Rule = Path(inDnD :+ q.overrideDnD(false), Suppress)
  val everythingPath: Rule = Path(preference :+ everything, Send)
  val dmPath: Rule = Path(mentionsOnly :+ q.directMessage(true), Send)
  val mentionPath: Rule = Path(mentionsOnly ++ List(q.directMessage(false), q.mention(true)), Send)
  val paths = List(mutedPath, dndPath, everythingPath, dmPath, mentionPath)

  val overridePath: Rule = Path(inDnD :+ q.overrideDnD(true) :+ everything, Send)

  lazy val program = Policy.checked(paths).fold(e => sys.error(e.toString), identity)
  lazy val leaves = program.traces
  private def coveredRules(rows: Vector[Path[Question, Option[Boolean]]]): Vector[Rule] =
    rows.collect { case Path(steps, Some(b)) => Path(steps, b) }
  lazy val covered = coveredRules(leaves)
  lazy val table = decisionTable(covered)

  // --- Incremental edits and coverage annotations (bonus) ---

  type L[R] = Layer[Question, Option[Boolean], R]
  type Model = PartialTree[Question, Boolean]
  lazy val partial: Model = tabulate(program)

  // Counts tree leaves; one missing leaf can represent multiple input contexts.
  case class Stats(questions: Int, covered: Int, missing: Int)

  val statistics = Algebra[L, Stats] {
    case Left(Some(_)) => Stats(0, 1, 0)
    case Left(None)    => Stats(0, 0, 1)
    case Right(b) =>
      val xs = b.edges.map(_._2)
      Stats(1 + xs.map(_.questions).sum, xs.map(_.covered).sum, xs.map(_.missing).sum)
  }

  type Annotated = Cofree[L, Stats]
  given statsEmbed: Embed[L, Annotated] = cachedEmbed(statistics)
  lazy val annotated = compose[Question, Boolean, Annotated](paths).toOption.get

  def check(): Unit =
    assert(dndPath.steps == List(Step(q.muted, false), Step(q.dnd, true), Step(q.overrideDnD, false)))
    val endsEarly: Rule = Path(unmuted, Send)
    val wrongRoot: Rule = Path(List(Step(q.dnd, true)), Send)
    val wrongFork: Rule = Path(mentionsOnly :+ Step(q.mention, true), Send)
    val pastLeaf: Rule = Path(List(Step(q.muted, true), Step(q.dnd, true)), Suppress)

    // 1. Validate every supplied path before following any one of them.
    assert(Policy.checked(paths :+ mutedPath.copy(result = true)) == Left(Error.ConflictingOutcome))
    assert(Policy.checked(paths :+ endsEarly) == Left(Error.PathEndsAtBranch))
    assert(Policy.checked(paths :+ wrongRoot) == Left(Error.DifferentQuestions))
    assert(Policy.checked(paths :+ wrongFork) == Left(Error.DifferentQuestions))
    assert(Policy.checked(paths :+ mutedPath).exists(p => p.traces == leaves))
    assert(Policy.checked(List(Path[Question, Boolean](Nil, Suppress))).exists(p => p.traces.map(_.result) == Vector(Some(false))))

    // 2. Incremental insertion, structural sharing, and conflict checks.
    val original = annotated
    assert(original.head == Stats(6, 5, 2))

    var rebuilt = 0
    given statsEmbed: Embed[L, Annotated] with
      def algebra = Algebra { layer =>
        rebuilt += 1
        SlackPaths.statsEmbed.algebra(layer)
      }

    val additional = overridePath
    val after = insert(original, additional).toOption.get
    assert(rebuilt == 5 && after.head == Stats(7, 6, 2))

    def child(t: Annotated, s: Step[Question, ?]): Annotated =
      val b = t.tail.value.toOption.get
      b.edges.find((a, _) => Step(b.question, a) == s).get._2
    def sibling(t: Annotated) = child(child(t, Step(q.muted, false)), Step(q.dnd, false))
    assert(child(original, Step(q.muted, true)).head == Stats(0, 1, 0))
    assert(child(original, Step(q.muted, false)).head == Stats(5, 4, 2))
    assert(sibling(after) eq sibling(original))

    val again = insert(after, additional).toOption.get
    assert((again eq after) && rebuilt == 5)

    val conflict = additional.copy(result = false)
    assert(insert(after, conflict) == Left(Error.ConflictingOutcome))
    assert(rebuilt == 5)
    assert(compose[Question, Boolean, Annotated](paths :+ mutedPath.copy(result = true))
      == Left(Error.ConflictingOutcome))
    assert(insert(partial, mutedPath).exists(_ eq partial))

    val updated = insert(partial, additional).toOption.get
    assert(annotate[L, Model, Stats](updated)(statistics).head == after.head)

    // 3. Order independence and domain validation errors.
    val allPaths = leaves
    assert(allPaths == pathsToLeaves(partial))
    assert(covered == pathsOf(partial) && covered.toSet == paths.toSet)
    assert(allPaths.size == 7 && allPaths.count(_.result.isEmpty) == 2)

    assert(insert(partial, mutedPath.copy(result = true)) == Left(Error.ConflictingOutcome))
    assert(insert(partial, endsEarly) == Left(Error.PathEndsAtBranch))
    assert(insert(partial, wrongRoot) == Left(Error.DifferentQuestions))
    assert(insert(partial, pastLeaf) == Left(Error.PathPastLeaf))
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

    var orders = 0
    for n <- 0 to paths.size; subset <- paths.combinations(n) do
      val reference = compose[Question, Boolean, Model](subset).toOption.get
      val expected = annotate[L, Model, Stats](reference)(statistics)
      val leaves = pathsToLeaves(reference)
      for order <- subset.permutations do
        val batch = Policy.checked(order).toOption.get
        assert(batch.traces == leaves)
        val cached = compose[Question, Boolean, Annotated](order).toOption.get
        assert(equivalent(cached, expected))
        orders += 1
    assert(orders == 326)

    // 5. Compare against direct path matching, independently of the tree builder.
    val extended = Policy.checked(paths :+ additional).toOption.get
    val extendedLeaves = extended.traces
    assert(extendedLeaves == pathsToLeaves(updated))
    for p <- List(program, extended) do
      // Reify the final encoding again. Compare all paths, including holes.
      assert(p.foldMap(Free.liftK[Question]).traces == p.traces)
      assert(p.foldMap(answers[Question]) == p.traces.map(_.result))
      assert(p.map(_.isDefined).traces == p.traces.map(path => Path(path.steps, path.result.isDefined)))
    val partialTable = table
    val extendedTable = decisionTable(coveredRules(extendedLeaves))
    val overlapping = decisionTable(paths :+ mutedPath)
    val repeated = mutedPath.copy(steps = mutedPath.steps ++ mutedPath.steps)
    assert(Policy.checked(List(repeated)) == Left(Error.RepeatedQuestion))
    assert(scala.util.Try(decisionTable(List(repeated))).failed.get.isInstanceOf[IllegalArgumentException])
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
      val ask = reader(facts)
      assert(fields(ask) == facts)
      def agrees[X](s: Step[Question, X]): Boolean = s.question.extract(facts) == s.answer
      def matching(rows: List[Rule]): Option[Boolean] =
        val hits = rows.filter(_.steps.forall(agrees(_)))
        assert(hits.size <= 1)
        hits.headOption.map(_.result)
      val expected = matching(paths)
      val result = run(partial)(ask)
      assert(result == Right(expected))
      assert(program.foldMap(ask) == expected)
      assert(partialTable.evaluateSingle(facts).output.map(_.map(_.decision)) == Right(expected))
      assert(overlapping.evaluateSingle(facts).output.isLeft == muted)
      assert(evaluate[Question, Id, Annotated, Option[Boolean]](original)(ask) == result)

      val revised = run(updated)(ask)
      val wanted = matching(paths :+ additional)
      assert(revised == Right(wanted) && extended.foldMap(ask) == wanted)
      assert(extendedTable.evaluateSingle(facts).output.map(_.map(_.decision)) == Right(wanted))
      if expected.isEmpty then missing += 1
      if wanted.isEmpty then stillMissing += 1

      val log = explain(ask)
      val (taken, traced) = program.foldMap(log).run
      assert(traced == expected)
      assert(traced.map(b => Path(taken, b)) == paths.find(_.steps.forall(agrees(_))))
      assert(run(partial)(log).run == (taken, result))
      assert(allPaths.filter(_.steps.forall(agrees(_))) == Vector(Path(taken, expected)))
      val (newSteps, newResult) = extended.foldMap(log).run
      assert(newResult == wanted && run(updated)(log).run == (newSteps, revised))
      assert(evaluate[Question, Id, Annotated, Option[Boolean]](after)(ask) == revised)
      snapshots += 1

    assert((snapshots, missing, stillMissing) == (64, 10, 6))
    println(s"Slack: $snapshots contexts, $missing -> $stillMissing uncovered, ${original.head.missing} -> ${after.head.missing} holes.")
    println(s"  $orders subset/order combinations. Five new annotations. Duplicate insertion reuses the root.")
