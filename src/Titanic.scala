import decisions4s.{HKD, LiteralShow}
import scala.util.{Random, Using}
import cats.{Id, ~>}
import cats.free.Cofree
import higherkindness.droste.{Algebra, Coalgebra, Embed, Project}
import Information.Distribution
import Decisions.*, Decisions.given
import Schemes.*, Schemes.given

/** Typed adaptation of Zainab Ali's Titanic decision-tree classifier.
  * Data: https://github.com/zainab-ali/titanic/blob/master/src/main/resources/original.csv
  * Feature bins follow her repository; names and post-event fields are omitted.
  */
object Titanic:

  // --- Domain model ---

  enum Sex derives Finite:
    case Female, Male
  enum Age derives Finite:
    case Child, Adult, Elder
  enum Ticket derives Finite:
    case First, Second, Third
  enum Family derives Finite:
    case Single, Small, Large
  enum Port derives Finite:
    case Southampton, Cherbourg, Queenstown
  enum Label:
    case Survived, Died

  import Label.*

  case class Passenger[F[_]](
      sex: F[Sex],
      age: F[Age],
      ticket: F[Ticket],
      family: F[Family],
      cabin: F[Boolean],
      port: F[Port]
  ) derives HKD

  val schema: Schema[Passenger] = new Schema[Passenger]
  export schema.{Question, reader, questions as q}
  given (Question ~> Finite) = reader(HKD.gatherGivens[Passenger, Finite])

  case class Example(passenger: Passenger[Id], label: Label)

  case class Counts(survived: Int, died: Int):
    def +(other: Counts): Counts =
      Counts(survived + other.survived, died + other.died)
    def size = survived + died
    def majority: Label = if survived > died then Survived else Died
    def errors = math.min(survived, died)

  case class Prediction(label: Label, counts: Counts)

  type Model = Tree[Question, Prediction]
  type L[R] = Layer[Question, Prediction, R]

  val questions: Vector[Question[?]] = schema.all

  // --- Greedy training coalgebra ---

  def counts(rows: Vector[Example]): Counts =
    val yes = rows.count(_.label == Survived)
    Counts(yes, rows.size - yes)

  def gain[X](rows: Vector[Example], q: Question[X]): Double =
    Information.gain(Distribution.checked(rows.map(e => (e.label, q.extract(e.passenger)) -> 1.0)))

  case class Training(rows: Vector[Example], remaining: Vector[Question[?]], fallback: Label)

  private def split[X](q: Question[X], state: Training, fallback: Label): L[Training] =
    val groups = state.rows.groupBy(e => q.extract(e.passenger))
    val next = state.remaining.filterNot(_ == q)
    Right(choices(q)(a => Training(groups.getOrElse(a, Vector.empty), next, fallback)))

  val strategy: Coalgebra[L, Training] = Coalgebra { state =>
    val c = counts(state.rows)
    val end = Left(Prediction(if c.size == 0 then state.fallback else c.majority, c))
    if c.errors == 0 then end
    else Information.best(state.remaining)(q => gain(state.rows, q)) match
      case Some((q, improvement)) if improvement > 1e-12 => split(q, state, c.majority)
      case _ => end
  }

  /** Unfold a classifier using whatever Embed[L, T] is in scope - either a plain
    * Tree or a Cofree annotated with pruning costs on the fly.
    */
  def train[T](rows: Vector[Example], features: Vector[Question[?]] = questions)
      (using Embed[L, T]): T =
    require(rows.nonEmpty)
    ana[L, Training, T](Training(rows, features, counts(rows).majority))(strategy)

  // --- Cost-complexity annotations and weakest-link pruning ---

  case class Cost(counts: Counts, leaves: Int, risk: Int, alpha: Double, minAlpha: Double)

  def leafCost(c: Counts): Cost =
    Cost(c, 1, c.errors, Double.PositiveInfinity, Double.PositiveInfinity)

  def forkCost(children: Vector[Cost]): Cost =
    require(children.size >= 2, "A split needs at least two alternatives")
    val c = children.map(_.counts).foldLeft(Counts(0, 0))(_ + _)
    // Every answer in the domain gets a branch; empty groups still hold a fallback
    // leaf, so they count toward the size penalty without adding training errors.
    val leaves = children.map(_.leaves).sum
    val risk = children.map(_.risk).sum
    val alpha = (c.errors - risk).toDouble / (leaves - 1)
    Cost(c, leaves, risk, alpha, math.min(alpha, children.map(_.minAlpha).min))

  type Annotated = Cofree[L, Cost]

  val summarize = Algebra[L, Cost] {
    case Left(prediction) => leafCost(prediction.counts)
    case Right(b) => forkCost(b.edges.map(_._2))
  }

  given costEmbed: Embed[L, Annotated] = cachedEmbed(summarize)

  /** Simultaneous weakest-link pruning. Threshold checks use the pre-pass costs,
    * and only ancestors of collapsed splits get fresh Cofree annotations.
    */
  def pruneAt(tree: Annotated, threshold: Double): Annotated =
    val outcome = edit[L, Annotated, Unit, Nothing](tree, ()) { (node, _) =>
      val c = node.head
      def relevant(cost: Cost) = cost.leaves > 1 && cost.minAlpha <= threshold + 1e-12
      if !relevant(c) then Right(Edit.Keep())
      else if c.alpha <= threshold + 1e-12 then
        Right(Edit.Replace(Left(Prediction(c.counts.majority, c.counts))))
      else
        Right(Edit.Descend(node.tail.value.map(_.map(child =>
          (child, Option.when(relevant(child.head))(()))))))
    }
    outcome.fold(identity, identity)

  def pruningCandidates(tree: Annotated): Vector[Annotated] =
    Iterator.unfold(Option(tree)) {
      case None => None
      case Some(t) =>
        val next = Option.when(t.head.leaves > 1) {
          val smaller = pruneAt(t, t.head.minAlpha)
          require(smaller.head.leaves < t.head.leaves, "Pruning must remove a split")
          smaller
        }
        Some((t, next))
    }.toVector

  def predict[T](model: T, p: Passenger[Id])(using Project[L, T]): Label =
    evaluate[Question, Id, T, Prediction](model)(reader(p))
      .fold(e => sys.error(e.toString), _.label)

  def decisionTable(model: Annotated) =
    import Tables.given
    val rows = cata(model)(collectPaths[Question, Prediction, Label](p => Vector(p.label)))
    Tables.single(schema, "Survival")(rows, HKD.gatherGivens[Passenger, LiteralShow])

  def accuracy[T](model: T, rows: Vector[Example])(using Project[L, T]): Double =
    require(rows.nonEmpty, "An evaluation sample must be nonempty")
    rows.count(e => predict(model, e.passenger) == e.label).toDouble / rows.size

  // --- Dataset loading and fixed 60/20/20 split ---

  case class Sample(rows: Vector[Example], missingAges: Int, missingPorts: Int)

  def read(path: String): Vector[Example] = readSample(path).rows

  private def parseRow(line: String, lineNumber: Int): (Example, Boolean, Boolean) =
    val a = line.split(",", -1)
    def bad(): Nothing = throw new IllegalArgumentException(s"Invalid CSV row $lineNumber")
    if a.length != 7 then bad()
    def bit(s: String) = s match
      case "1" => true
      case "0" => false
      case _ => bad()

    val sex = a(0) match
      case "female" => Sex.Female
      case "male"   => Sex.Male
      case _        => bad()
    val (age, missingAge) = a(1) match
      case "" => (Age.Adult, true)
      case text =>
        val n = text.toDoubleOption.filter(n => n.isFinite && n >= 0).getOrElse(bad())
        val bucket = if n < 15 then Age.Child else if n > 50 then Age.Elder else Age.Adult
        (bucket, false)
    val ticket = Ticket.fromOrdinal(a(2).toIntOption.filter(n => n >= 1 && n <= 3).getOrElse(bad()) - 1)
    val family = a(3).toIntOption.filter(_ >= 0).getOrElse(bad()) match
      case 0 => Family.Single
      case 1 => Family.Small
      case _ => Family.Large
    val (port, missingPort) = a(5) match
      case "C" => (Port.Cherbourg, false)
      case "Q" => (Port.Queenstown, false)
      case "S" => (Port.Southampton, false)
      case ""  => (Port.Southampton, true)
      case _   => bad()

    val example = Example(Passenger[Id](sex, age, ticket, family, bit(a(4)), port), if bit(a(6)) then Survived else Died)
    (example, missingAge, missingPort)

  def readSample(path: String): Sample =
    Using.resource(scala.io.Source.fromFile(path)) { source =>
      val lines = source.getLines()
      require(lines.next() == "sex,age,pclass,family,cabin,port,survived")
      val parsed = lines.zipWithIndex.map((line, idx) => parseRow(line, idx + 2)).toVector
      Sample(
        rows = parsed.map(_._1),
        missingAges = parsed.count(_._2),
        missingPorts = parsed.count(_._3)
      )
    }

  def splitSample(rows: Vector[Example]) =
    val (training, rest) = new Random(42).shuffle(rows).splitAt(rows.size * 6 / 10)
    val (validation, test) = rest.splitAt(rest.size / 2)
    (training, validation, test)

  def check(path: String, checkFixture: Boolean = false, showTable: Boolean = false): Unit =
    assert(questions == Vector(q.sex, q.age, q.ticket, q.family, q.cabin, q.port))
    val Sample(rows, missingAges, missingPorts) = readSample(path)
    val (training, validation, test) = splitSample(rows)

    val baseline = train[Annotated](training, Vector.empty)
    val gender = train[Annotated](training, Vector(q.sex))
    val greedy = train[Annotated](training)
    val candidates = pruningCandidates(greedy)

    def correct(t: Annotated, sample: Vector[Example]) =
      sample.count(e => predict(t, e.passenger) == e.label)

    val pruned = candidates.maxBy(t => (correct(t, validation), -t.head.leaves))

    // Compare the table and the tree even for passengers absent from the data.
    val table = decisionTable(pruned)
    if showTable then
      println("\n### Titanic (pruned classifier)\n")
      println(decisions4s.markdown.MarkdownRenderer.render(table))
      println()
    assert(table.rules.size == pruned.head.leaves)
    for
      sex <- Sex.values
      age <- Age.values
      ticket <- Ticket.values
      family <- Family.values
      cabin <- Vector(true, false)
      port <- Port.values
    do
      val p = Passenger[Id](sex, age, ticket, family, cabin, port)
      assert(table.evaluateSingle(p).output.map(_.map(_.decision)) == Right(Some(predict(pruned, p))))
    println(s"Titanic: ${table.rules.size} Decisions4s rules agree on all 324 passenger profiles.")

    // 1. Fused training + annotation matches two-pass construction at every node.
    val plain = train[Model](training)
    val twoPass = annotate[L, Model, Cost](plain)(summarize)
    def sameTree(a: Annotated, b: Annotated): Boolean =
      a.head == b.head && ((a.tail.value, b.tail.value) match
        case (Left(x), Left(y)) => x == y
        case (Right(x), Right(y)) =>
          x.question == y.question &&
            x.edges.map(_._1) == y.edges.map(_._1) &&
            x.edges.zip(y.edges).forall { case ((_, l), (_, r)) => sameTree(l, r) }
        case _ => false)

    assert(sameTree(greedy, twoPass))
    assert(rows.forall(e => predict(plain, e.passenger) == predict(greedy, e.passenger)))
    val referenceCandidates = pruningCandidates(twoPass)
    assert(candidates.size == referenceCandidates.size)
    assert(candidates.zip(referenceCandidates).forall((a, b) => sameTree(a, b)))
    println("Titanic: fused training and annotation match two-pass construction and pruning.")

    // 2. Monotonicity, cached cost invariants, and structural sharing on untouched subtrees.
    assert(candidates.last.head.leaves == 1)
    assert(pruneAt(greedy, -1.0) eq greedy)

    var shared = 0
    def checkSharing(old: Annotated, fresh: Annotated, threshold: Double): Unit =
      if old.head.minAlpha > threshold + 1e-12 then
        assert(old eq fresh)
        shared += 1
      else if old.head.alpha <= threshold + 1e-12 then
        assert(fresh.head.leaves == 1 && fresh.head.counts == old.head.counts)
      else
        val b = old.tail.value.toOption.get
        val c = fresh.tail.value.toOption.get
        assert(b.question == c.question && b.edges.map(_._1) == c.edges.map(_._1))
        b.edges.zip(c.edges).foreach { case ((_, x), (_, y)) => checkSharing(x, y, threshold) }

    for t <- candidates do
      assert(t.head.counts == counts(training))
      assert(t.head.risk == training.count(e => predict(t, e.passenger) != e.label))
      assert(cata[L, Annotated, Cost](t)(summarize) == t.head)

    candidates.zip(candidates.drop(1)).foreach { (a, b) =>
      assert(a.head.leaves > b.head.leaves && a.head.risk <= b.head.risk)
      assert(a.head.minAlpha <= b.head.minAlpha + 1e-12)
      checkSharing(a, b, a.head.minAlpha)
    }

    // 3. Empty-leaf count and paired test comparison against the fixture expectations.
    val emptyLeaves = Algebra[L, Int] {
      case Left(p) => if p.counts.size == 0 then 1 else 0
      case Right(b) => b.edges.map(_._2).sum
    }
    val empty = cata[L, Annotated, Int](greedy)(emptyLeaves)

    val changed = test.filter(e => predict(greedy, e.passenger) != predict(pruned, e.passenger))
    val fixes = correct(pruned, changed)
    val regressions = correct(greedy, changed)
    assert(fixes + regressions == changed.size) // Binary labels: every disagreement is a fix or regression.
    assert(correct(pruned, test) - correct(greedy, test) == fixes - regressions)

    if checkFixture then
      assert((training.size, validation.size, test.size) == (785, 262, 262))
      assert((missingAges, missingPorts, empty) == (263, 2, 12))
      assert(candidates.size == 10 && greedy.head.leaves == 89 && pruned.head.leaves == 10)
      assert(candidates(1).head.leaves == 35 && greedy.head.risk == 116 && candidates(1).head.risk == 116)
      assert(correct(greedy, validation) == 200 && correct(pruned, validation) == 200)
      assert(correct(greedy, test) == 206 && correct(pruned, test) == 208)
      assert((changed.size, fixes, regressions) == (20, 11, 9))

    println(s"  Defaults: $missingAges ages to Adult, $missingPorts ports to Southampton. $empty empty leaves in the greedy tree.")
    println(s"  Validation: ${correct(greedy, validation)} vs ${correct(pruned, validation)} correct. Test: ${changed.size} changes, $fixes fixes, $regressions regressions.")
    println(s"Titanic: ${rows.size} rows, ${training.size}/${validation.size}/${test.size}, ${candidates.size} candidates, $shared shared subtree roots.")
    for (name, model) <- Vector("Majority" -> baseline, "Gender only" -> gender, "Greedy" -> greedy, "Pruned" -> pruned) do
      println(f"  $name%-12s leaves=${model.head.leaves}%3d validation=${accuracy(model, validation)*100}%5.1f%% test=${accuracy(model, test)*100}%5.1f%%")
