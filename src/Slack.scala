import decisions4s.{HKD, LiteralShow}
import cats.{Id, Monoid, ~>}
import cats.syntax.semigroup.*
import cats.free.{Cofree, Free}
import higherkindness.droste.{Algebra, Embed}
import Decisions.*, Decisions.given
import Schemes.*, Schemes.given

/** Partial Slack notification policy unfolded from typed paths. */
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

  def decisionTable(rows: Vector[Path[Fact, Boolean]]) =
    import Tables.given
    Tables.single(schema, "Notify")(rows, HKD.gatherGivens[Facts, LiteralShow])

  // --- Policy paths ---

  type Prefix = Vector[Step[Fact, ?]]
  type Rule = Path[Fact, Boolean]

  val Root: Prefix = Monoid[Prefix].empty
  val Send = true
  val Suppress = false

  extension [A](question: Fact[A])
    def apply(answer: A): Prefix = Vector(Step(question, answer))

  extension (prefix: Prefix)
    def ~(suffix: Prefix): Prefix = prefix |+| suffix
    def ~(rule: Rule): Rule = rule.copy(steps = prefix ~ rule.steps)
    def ~>(send: Boolean): Rule = Path(prefix, send)

  private val unmuted = Root ~ q.muted(false)
  private val inDnD = unmuted ~ q.dnd(true)
  private val preference = unmuted ~ q.dnd(false)
  private val mentionsOnly = preference ~ q.preference(Preference.Mentions)
  private val sendEverything = q.preference(Preference.Everything) ~> Send

  val mutedPath      = Root ~ q.muted(true) ~> Suppress
  val dndPath        = inDnD ~ q.overrideDnD(false) ~> Suppress
  val everythingPath = preference ~ sendEverything
  val dmPath         = mentionsOnly ~ q.directMessage(true) ~> Send
  val mentionPath    = mentionsOnly ~ q.directMessage(false) ~ q.mention(true) ~> Send
  val paths: Vector[Rule] = Vector(mutedPath, dndPath, everythingPath, dmPath, mentionPath)

  val overridePath = inDnD ~ q.overrideDnD(true) ~ sendEverything

  lazy val policy = Policy.checked(paths).fold(e => sys.error(e.toString), identity)
  lazy val leaves = policy.traces
  private def coveredRules(rows: Vector[Path[Fact, Option[Boolean]]]): Vector[Rule] =
    rows.collect { case Path(steps, Some(b)) => Path(steps, b) }
  lazy val covered = coveredRules(leaves)
  lazy val table = decisionTable(covered)

  // Defer every answer. The same policy can now be replayed with foldMap.
  lazy val program = policy.decide(Free.liftK[Fact])

  // --- Incremental edits and coverage annotations (bonus) ---

  type L[R] = Layer[Fact, Option[Boolean], R]
  type Model = PartialTree[Fact, Boolean]
  lazy val partial: Model = policy.decide(branch[Fact])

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
  lazy val annotated = compose[Fact, Boolean, Annotated](paths).toOption.get

  private def checkBind(): Unit =
    import Policy.Fixed.{ask, flatMap, leaf}
    import Policy.given
    import higherkindness.droste.scheme
    import higherkindness.droste.data.Fix

    // Compare every question and answer, including the paths ending in None.
    def pathsOfFixed[A](t: Policy.Fixed.Tree[Fact, A]) =
      val fold: Policy.Fixed.Tree[Fact, A] => Trace[Fact, Vector][A] =
        scheme.cata(Policy.interpret[Fact, Trace[Fact, Vector], A](explain(answers[Fact])))
      fold(t).run.map((steps, result) => Path(steps, result))

    val rebuilt = Fix.un(policy.tree) match
      case Policy.TreeF.Node(question, next) => ask(question).flatMap(next)
      case Policy.TreeF.Leaf(_) => sys.error("Expected the muted question")
    assert(pathsOfFixed(rebuilt) == leaves)

    // Change the result type at every depth without changing the paths.
    val covered = policy.tree.flatMap(decision => leaf(decision.isDefined))
    assert(pathsOfFixed(covered) == leaves.map(p => Path(p.steps, p.result.isDefined)))

  def check(): Unit =
    checkBind()
    // Prefixes concatenate in question order. A finished rule keeps its outcome.
    val a = q.muted(false)
    val b = q.dnd(true)
    val c = q.overrideDnD(false)
    assert((Root ~ a) == a && (a ~ Root) == a)
    assert(((a ~ b) ~ c) == (a ~ (b ~ c)))
    assert((Root ~ dndPath) == dndPath)
    val noOverride = c ~> Suppress
    assert((inDnD ~ c ~> Suppress) == (inDnD ~ noOverride))
    assert((preference ~ sendEverything) == (preference ~ q.preference(Preference.Everything) ~> Send))
    assert(((a ~ b) ~ noOverride) == (a ~ (b ~ noOverride)))
    assert(dndPath == Path(Vector[Step[Fact, ?]](
      Step(q.muted, false), Step(q.dnd, true), Step(q.overrideDnD, false)
    ), false))

    // 1. Validate every supplied path before following any one of them.
    assert(Policy.checked(paths :+ mutedPath.copy(result = true)) == Left(Error.ConflictingOutcome))
    assert(Policy.checked(paths :+ (unmuted ~> Send)) == Left(Error.PathEndsAtBranch))
    assert(Policy.checked(paths :+ (q.dnd(true) ~> Send)) == Left(Error.DifferentQuestions))
    assert(Policy.checked(paths :+ (mentionsOnly ~ q.mention(true) ~> Send)) == Left(Error.DifferentQuestions))
    assert(Policy.checked(paths :+ mutedPath).exists(p => p.traces == leaves))
    assert(Policy.checked(Vector(Root ~> Suppress)).exists(p => p.traces.map(_.result) == Vector(Some(false))))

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
    def sibling(t: Annotated) = child(child(t, Step(q.muted, false)), Step(q.dnd, false))
    assert(child(original, Step(q.muted, true)).head == Stats(0, 1, 0))
    assert(child(original, Step(q.muted, false)).head == Stats(5, 4, 2))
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
    val allPaths = leaves
    assert(allPaths == pathsToLeaves(partial))
    assert(covered == pathsOf(partial) && covered.toSet == paths.toSet)
    assert(allPaths.size == 7 && allPaths.count(_.result.isEmpty) == 2)

    assert(insert(partial, mutedPath.copy(result = true)) == Left(Error.ConflictingOutcome))
    assert(insert(partial, unmuted ~> Send) == Left(Error.PathEndsAtBranch))
    assert(insert(partial, q.dnd(true) ~> Send) == Left(Error.DifferentQuestions))
    assert(insert(partial, q.muted(true) ~ q.dnd(true) ~> Suppress) == Left(Error.PathPastLeaf))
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
      val reference = compose[Fact, Boolean, Model](subset).toOption.get
      val expected = annotate[L, Model, Stats](reference)(statistics)
      val leaves = pathsToLeaves(reference)
      for order <- subset.permutations do
        val batch = Policy.checked(order).toOption.get
        assert(batch.traces == leaves)
        assert(batch.fold(explain(answers[Fact])).run == leaves.map(p => p.steps -> p.result))
        val cached = compose[Fact, Boolean, Annotated](order).toOption.get
        assert(equivalent(cached, expected))
        orders += 1
    assert(orders == 326)

    // 5. Compare against direct path matching, independently of the tree builder.
    val extended = Policy.checked(paths :+ additional).toOption.get
    val extendedProgram = extended.decide(Free.liftK[Fact])
    val extendedLeaves = extended.traces
    assert(extendedLeaves == pathsToLeaves(updated))
    for (p, deferred) <- List(policy -> program, extended -> extendedProgram) do
      val all = explain(answers[Fact])
      assert(p.decide(all).run == deferred.foldMap(all).run)
      assert(p.fold(Free.liftK[Fact]).foldMap(all).run == deferred.foldMap(all).run)
      assert(p.decide(answers[Fact]) == p.traces.map(_.result))
      assert(pathsToLeaves(tabulate(deferred)) == p.traces)
    val partialTable = table
    val extendedTable = decisionTable(coveredRules(extendedLeaves))
    val overlapping = decisionTable(paths :+ mutedPath)
    val repeated = mutedPath.copy(steps = mutedPath.steps ++ mutedPath.steps)
    assert(Policy.checked(Vector(repeated)) == Left(Error.RepeatedQuestion))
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
      val ask = reader(facts)
      assert(fields(ask) == facts)
      def agrees[X](s: Step[Fact, X]): Boolean = s.question.extract(facts) == s.answer
      def matching(rows: Vector[Rule]): Option[Boolean] =
        val hits = rows.filter(_.steps.forall(agrees(_)))
        assert(hits.size <= 1)
        hits.headOption.map(_.result)
      val expected = matching(paths)
      val result = run(partial)(ask)
      assert(result == Right(expected))
      assert(policy.fold(ask) == expected && policy.decide(ask) == expected && program.foldMap(ask) == expected)
      assert(partialTable.evaluateSingle(facts).output.map(_.map(_.decision)) == Right(expected))
      assert(overlapping.evaluateSingle(facts).output.isLeft == muted)
      assert(evaluate[Fact, Id, Annotated, Option[Boolean]](original)(ask) == result)

      val revised = run(updated)(ask)
      val wanted = matching(paths :+ additional)
      assert(revised == Right(wanted) && extended.decide(ask) == wanted)
      assert(extendedTable.evaluateSingle(facts).output.map(_.map(_.decision)) == Right(wanted))
      if expected.isEmpty then missing += 1
      if wanted.isEmpty then stillMissing += 1

      val log = explain(ask)
      val (taken, traced) = policy.decide(log).run
      assert(policy.fold(log).run == (taken, traced))
      assert(program.foldMap(log).run == (taken, traced))
      assert(traced == expected)
      assert(traced.map(b => Path(taken, b)) == paths.find(_.steps.forall(agrees(_))))
      assert(run(partial)(explain(ask)).run == (taken, result))
      assert(allPaths.filter(_.steps.forall(agrees(_))) == Vector(Path(taken, expected)))
      val revisedTrace = extended.decide(log).run
      assert(extended.fold(log).run == revisedTrace && extendedProgram.foldMap(log).run == revisedTrace)
      assert(revisedTrace._2 == wanted)
      assert(evaluate[Fact, Id, Annotated, Option[Boolean]](after)(ask) == revised)
      snapshots += 1

    assert((snapshots, missing, stillMissing) == (64, 10, 6))
    println(s"Slack: $snapshots contexts, $missing -> $stillMissing uncovered, ${original.head.missing} -> ${after.head.missing} holes.")
    println(s"  $orders subset/order combinations. Five new annotations. Duplicate insertion reuses the root.")
