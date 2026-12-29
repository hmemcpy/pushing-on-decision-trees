import cats.{Applicative, Eval, Foldable, Functor, Id, Monad, Traverse, ~>}
import cats.data.WriterT
import cats.free.Free
import cats.syntax.all.*
import higherkindness.droste.{Algebra, Coalgebra, Embed, Project}

/** Core decision-tree types, interpreters, and path-based policy composition. */
object Decisions:
  import Schemes.*

  // --- Tracing ---

  final case class Step[Q[_], X](question: Q[X], answer: X)
  final case class Path[Q[_], A](steps: Vector[Step[Q, ?]], result: A)

  type Trace[Q[_], F[_]] = [A] =>> WriterT[F, Vector[Step[Q, ?]], A]

  /** With Id this is Writer. With Vector we get one log per possible outcome. */
  def explain[Q[_], F[_]: Functor](ask: Q ~> F): Q ~> Trace[Q, F] =
    new (Q ~> Trace[Q, F]):
      def apply[A](q: Q[A]): Trace[Q, F][A] =
        WriterT(ask(q).map(answer => (Vector[Step[Q, ?]](Step(q, answer)), answer)))

  /** Requires an exhaustive, duplicate-free domain for each reachable question. */
  def answers[Q[_]](using domain: Q ~> Finite): Q ~> Vector =
    new (Q ~> Vector):
      def apply[X](q: Q[X]): Vector[X] = domain(q).values

  extension [Q[_], A](program: Free[Q, A])
    def traces(using Q ~> Finite): Vector[Path[Q, A]] =
      program.foldMap(explain(answers[Q])).run.map((steps, result) => Path(steps, result))

  // --- Finite answer spaces and validated branches ---

  enum Error:
    case EmptyDomain, DuplicateAnswer, OutsideDomain, MissingAnswer
    case DifferentQuestions, PathEndsAtBranch, PathPastLeaf, ConflictingOutcome, RepeatedQuestion

  /** A single question node with an explicit edge for every answer in its finite domain.
    * Existential X keeps the question paired with its edge labels; construction goes
    * through checked/tabulate so the edge table is always exhaustive and duplicate-free.
    */
  sealed abstract class Branch[Q[_], R] private ():
    type X
    val question: Q[X]
    val edges: Vector[(X, R)]

    // Callers can inspect edge labels when mapping children, but cannot alter labels or drop edges.
    def mapWithAnswer[B](f: (X, R) => B): Branch[Q, B] =
      Branch.make(question, edges.map((a, r) => a -> f(a, r)))

    def map[B](f: R => B): Branch[Q, B] = mapWithAnswer((_, r) => f(r))

  object Branch:
    private def make[Q[_], R, A](q: Q[A], children: Vector[(A, R)]): Branch[Q, R] =
      new Branch[Q, R]:
        type X = A
        val question = q
        val edges = children

    def checked[Q[_], A, R](q: Q[A], children: Vector[(A, R)])
        (using space: Q ~> Finite): Either[Error, Branch[Q, R]] =
      val values = space(q).values
      val keys = children.map(_._1)
      val domain = values.toSet
      if domain.isEmpty then Left(Error.EmptyDomain)
      else if domain.size != values.size || keys.distinct.size != keys.size then
        Left(Error.DuplicateAnswer)
      else if keys.exists(a => !domain.contains(a)) then Left(Error.OutsideDomain)
      else if values.size != keys.size then Left(Error.MissingAnswer)
      else
        val byAnswer = children.toMap
        Right(make(q, values.map(a => a -> byAnswer(a))))

    def tabulate[Q[_], A, R](q: Q[A])(f: A => R)
        (using space: Q ~> Finite): Either[Error, Branch[Q, R]] =
      checked(q, space(q).values.map(a => a -> f(a)))

    given traverseBranch[Q[_]]: Traverse[[R] =>> Branch[Q, R]] with
      override def map[R, B](b: Branch[Q, R])(f: R => B) = b.map(f)

      def traverse[G[_]: Applicative, R, B](b: Branch[Q, R])(f: R => G[B]) =
        b.edges.traverse((a, r) => f(r).map(a -> _)).map(cs => make(b.question, cs))

      def foldLeft[R, B](b: Branch[Q, R], z: B)(f: (B, R) => B) =
        b.edges.foldLeft(z)((acc, pair) => f(acc, pair._2))

      def foldRight[R, B](b: Branch[Q, R], z: Eval[B])(f: (R, Eval[B]) => Eval[B]) =
        Foldable[Vector].foldRight(b.edges, z)((pair, acc) => f(pair._2, acc))

  // --- Explicit trees and Droste instances ---

  type Tree[Q[_], A] = Free[[R] =>> Branch[Q, R], A]
  type Layer[Q[_], A, R] = Either[A, Branch[Q, R]]
  type PartialTree[Q[_], A] = Tree[Q, Option[A]]

  given layerTraverse[Q[_], A]: Traverse[[R] =>> Layer[Q, A, R]] =
    Traverse[[R] =>> Either[A, R]].compose[[R] =>> Branch[Q, R]]

  given treeProject[Q[_], A]: Project[[R] =>> Layer[Q, A, R], Tree[Q, A]] with
    def coalgebra = Coalgebra(tree => tree.resume.swap)

  given treeEmbed[Q[_], A]: Embed[[R] =>> Layer[Q, A, R], Tree[Q, A]] with
    def algebra = Algebra {
      case Left(a) => Free.pure(a)
      case Right(b) => Free.roll[[R] =>> Branch[Q, R], A](b)
    }

  // Convenience builder for closed enums; external edge tables should call Branch.checked.
  def choices[Q[_], X, R](q: Q[X])(f: X => R)(using Q ~> Finite): Branch[Q, R] =
    Branch.tabulate(q)(f).fold(e => throw new IllegalArgumentException(e.toString), identity)

  /** Ask questions until a step produces a result. Left continues with a new seed. */
  def unfoldProgram[Q[_], S, A](seed: S)(
      step: S => Free[Q, Either[S, A]]
  ): Free[Q, A] =
    type Program[X] = Free[Q, X]
    Free.defer[Q, A](Monad[Program].tailRecM(seed)(step))

  // --- Tabulation and evaluation ---

  /** Interpret a single question into a one-level decision tree over its finite domain. */
  def branch[Q[_]](using Q ~> Finite): Q ~> ([A] =>> Tree[Q, A]) =
    new (Q ~> ([A] =>> Tree[Q, A])):
      def apply[A](q: Q[A]): Tree[Q, A] =
        Free.liftF[[R] =>> Branch[Q, R], A](choices(q)(identity))

  /** Lift a Free program into an inspectable tree by tabulating each question on demand. */
  def tabulate[Q[_], A](script: Free[Q, A])(using Q ~> Finite): Tree[Q, A] =
    Free.defer[[R] =>> Branch[Q, R], A](script.foldMap(branch[Q]))

  /** Strict fold over an explicit tree; expects an in-domain answer at every node. */
  def select[Q[_], A](ask: Q ~> Id): Algebra[[X] =>> Layer[Q, A, X], A] = Algebra {
    case Left(a) => a
    case Right(b) =>
      val answer = ask(b.question)
      b.edges.find(_._1 == answer).getOrElse {
        throw new IllegalArgumentException("Answer outside the branch's declared domain")
      }._2
  }

  final case class InvalidAnswer[Q[_]](step: Step[Q, ?])

  /** Follow a single path through any Project-able tree, returning InvalidAnswer if
    * the interpreter supplies a value outside a node's declared domain.
    */
  def evaluate[Q[_], F[_]: Monad, T, A](tree: T)(ask: Q ~> F)
      (using p: Project[[R] =>> Layer[Q, A, R], T]): F[Either[InvalidAnswer[Q], A]] =
    Monad[F].tailRecM[T, Either[InvalidAnswer[Q], A]](tree) { node =>
      p.coalgebra(node) match
        case Left(a) => Monad[F].pure(Right(Right(a)))
        case Right(b) => ask(b.question).map { answer =>
          // Linear scan is fine for small finite domains (enums/booleans).
          b.edges.find(_._1 == answer) match
            case Some((_, child)) => Left(child)
            case None => Right(Left(InvalidAnswer(Step(b.question, answer))))
        }
    }

  def run[Q[_], F[_]: Monad, A](tree: Tree[Q, A])(ask: Q ~> F) =
    evaluate[Q, F, Tree[Q, A], A](tree)(ask)

  // --- Incremental policy composition ---

  // Relies on stable equality and a single answer type per question value (true for our
  // enums and schema fields). For open indexed families, require type-equality evidence (see Haskell port).
  def insert[Q[_], A, T](tree: T, path: Path[Q, A])(
      using space: Q ~> Finite,
      p: Project[[R] =>> Layer[Q, Option[A], R], T],
      e: Embed[[R] =>> Layer[Q, Option[A], R], T]
  ): Either[Error, T] =
    type L[R] = Layer[Q, Option[A], R]
    type Steps = List[Step[Q, ?]]

    def descend(b: Branch[Q, T], first: Step[Q, ?], tail: Steps)
        : Either[Error, Edit[L, T, Steps]] =
      if first.question != b.question then Left(Error.DifferentQuestions)
      else if !b.edges.exists((a, _) => Step(b.question, a) == first) then Left(Error.OutsideDomain)
      else
        val marked = b.mapWithAnswer { (a, child) =>
          (child, Option.when(Step(b.question, a) == first)(tail))
        }
        Right(Edit.Descend(Right(marked)))

    edit[L, T, Steps, Error](tree, path.steps.toList) { (current, steps) =>
      (p.coalgebra(current), steps) match
        case (Left(None), Nil) => Right(Edit.Replace(Left(Some(path.result))))
        case (Left(None), first :: rest) =>
          Branch.tabulate(first.question)(_ => current).flatMap(descend(_, first, rest))
        case (Left(Some(existing)), Nil) =>
          if existing == path.result then Right(Edit.Keep()) else Left(Error.ConflictingOutcome)
        case (Left(Some(_)), _) => Left(Error.PathPastLeaf)
        case (Right(_), Nil) => Left(Error.PathEndsAtBranch)
        case (Right(b), first :: rest) => descend(b, first, rest)
    }

  def compose[Q[_], A, T](paths: Vector[Path[Q, A]])(
      using space: Q ~> Finite,
      p: Project[[R] =>> Layer[Q, Option[A], R], T],
      e: Embed[[R] =>> Layer[Q, Option[A], R], T]
  ): Either[Error, T] =
    val empty = e.algebra(Left(None))
    paths.foldLeftM(empty)((tree, path) => insert(tree, path))

  /** One path per leaf, including holes in a partial tree. */
  def pathsToLeaves[Q[_], A](tree: Tree[Q, A]): Vector[Path[Q, A]] =
    cata(tree)(collectPaths[Q, A, A](a => Vector(a)))

  /** Only covered paths, stripping the outer Option from each result. */
  def pathsOf[Q[_], A](tree: PartialTree[Q, A]): Vector[Path[Q, A]] =
    cata(tree)(collectPaths[Q, Option[A], A](_.toVector))

  /** Fold any tree (plain or annotated) into paths, projecting each leaf via `leaf`. */
  def collectPaths[Q[_], V, A](leaf: V => Vector[A]): Algebra[[R] =>> Layer[Q, V, R], Vector[Path[Q, A]]] =
    type L[R] = Layer[Q, V, R]
    Algebra[L, Vector[Path[Q, A]]] {
      case Left(value) => leaf(value).map(a => Path(Vector.empty, a))
      case Right(b) => b.edges.flatMap { (answer, paths) =>
        paths.map(p => p.copy(steps = Step(b.question, answer) +: p.steps))
      }
    }
