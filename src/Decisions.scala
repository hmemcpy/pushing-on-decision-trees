import cats.{Applicative, Eval, Foldable, Id, Monad, Traverse, ~>}
import cats.free.Free
import cats.syntax.all.*
import higherkindness.droste.{Algebra, Coalgebra, Embed, Project}

object Decisions:
  import Schemes.*
  trait AnswerSpace[Q[_]]:
    def values[X](question: Q[X]): Vector[X]

  final case class Step[Q[_], X](question: Q[X], answer: X)
  final case class Path[Q[_], A](steps: Vector[Step[Q, ?]], result: A)

  enum Error:
    case EmptyDomain, DuplicateAnswer, OutsideDomain, MissingAnswer
    case DifferentQuestions, PathEndsAtBranch, PathPastLeaf, ConflictingOutcome

  /** Existential X ties a question to its edge labels. No public raw constructor.
    * A validated fork contains every value in its finite domain exactly once.
    */
  sealed abstract class Branch[Q[_], R] private ():
    type X
    val question: Q[X]
    val edges: Vector[(X, R)]
    // The callback can inspect a label but cannot change it or drop an edge.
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
        (using space: AnswerSpace[Q]): Either[Error, Branch[Q, R]] =
      val values = space.values(q)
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
        (using space: AnswerSpace[Q]): Either[Error, Branch[Q, R]] =
      checked(q, space.values(q).map(a => a -> f(a)))

    given traverseBranch[Q[_]]: Traverse[[R] =>> Branch[Q, R]] with
      override def map[R, B](b: Branch[Q, R])(f: R => B) = b.map(f)
      def traverse[G[_]: Applicative, R, B](b: Branch[Q, R])(f: R => G[B]) =
        b.edges.traverse((a, r) => f(r).map(a -> _)).map(cs => make(b.question, cs))
      def foldLeft[R, B](b: Branch[Q, R], z: B)(f: (B, R) => B) =
        b.edges.foldLeft(z)((acc, pair) => f(acc, pair._2))
      def foldRight[R, B](b: Branch[Q, R], z: Eval[B])(f: (R, Eval[B]) => Eval[B]) =
        Foldable[Vector].foldRight(b.edges, z)((pair, acc) => f(pair._2, acc))

  type Tree[Q[_], A] = Free[[R] =>> Branch[Q, R], A]
  type View[Q[_], A, R] = Either[A, Branch[Q, R]]
  type Policy[Q[_], A] = Tree[Q, Option[A]]

  given viewTraverse[Q[_], A]: Traverse[[R] =>> View[Q, A, R]] =
    Traverse[[R] =>> Either[A, R]].compose[[R] =>> Branch[Q, R]]

  given treeProject[Q[_], A]: Project[[R] =>> View[Q, A, R], Tree[Q, A]] with
    def coalgebra = Coalgebra(tree => tree.resume.swap)

  given treeEmbed[Q[_], A]: Embed[[R] =>> View[Q, A, R], Tree[Q, A]] with
    def algebra = Algebra {
      case Left(a) => Free.pure(a)
      case Right(b) => Free.roll[[R] =>> Branch[Q, R], A](b)
    }

  // These examples use closed enums. User-supplied edge tables use Branch.checked.
  def choices[Q[_]: AnswerSpace, X, R](q: Q[X])(f: X => R): Branch[Q, R] =
    Branch.tabulate(q)(f).fold(e => throw new IllegalArgumentException(e.toString), identity)

  /** Translate a question into its finite table of answers on demand. */
  def tabulate[Q[_]: AnswerSpace, A](script: Free[Q, A]): Tree[Q, A] =
    type B[R] = Branch[Q, R]
    Free.defer[B, A](
      script.mapK(new (Q ~> B):
        def apply[X](q: Q[X]): B[X] = choices(q)(identity)
      )
    )

  /** Fold the selected path from the leaf back to the root. As a strict algebra
    * this requires a pure answer in the declared domain at every node.
    * Use run for effectful answers or checked single-path evaluation.
    */
  def pathAlgebra[Q[_], A, R](ask: Q ~> Id)(leaf: A => R)(
      prepend: (Step[Q, ?], R) => R
  ): Algebra[[X] =>> View[Q, A, X], R] = Algebra {
    case Left(a) => leaf(a)
    case Right(b) =>
      val answer = ask(b.question)
      val (_, child) = b.edges.find(_._1 == answer).getOrElse {
        throw new IllegalArgumentException("Answer outside the branch's declared domain")
      }
      prepend(Step(b.question, answer), child)
  }

  def select[Q[_], A](ask: Q ~> Id): Algebra[[X] =>> View[Q, A, X], A] =
    pathAlgebra[Q, A, A](ask)(identity)((_, child) => child)

  def explain[Q[_], A](ask: Q ~> Id): Algebra[[X] =>> View[Q, A, X], Path[Q, A]] =
    pathAlgebra[Q, A, Path[Q, A]](ask)(a => Path(Vector.empty, a)) { (step, child) =>
      child.copy(steps = step +: child.steps)
    }

  final case class InvalidAnswer[Q[_]](step: Step[Q, ?])

  // Walk a single path. Finding the answer in a node's edge vector is linear.
  def evaluate[Q[_], F[_]: Monad, T, A](tree: T)(ask: Q ~> F)
      (using p: Project[[R] =>> View[Q, A, R], T]): F[Either[InvalidAnswer[Q], A]] =
    Monad[F].tailRecM[T, Either[InvalidAnswer[Q], A]](tree) { node =>
      p.coalgebra(node) match
        case Left(a) => Monad[F].pure(Right(Right(a)))
        case Right(b) => ask(b.question).map { answer =>
          b.edges.find(_._1 == answer) match
            case Some((_, child)) => Left(child)
            case None => Right(Left(InvalidAnswer(Step(b.question, answer))))
        }
    }

  def run[Q[_], F[_]: Monad, A](tree: Tree[Q, A])(ask: Q ~> F) =
    evaluate[Q, F, Tree[Q, A], A](tree)(ask)

  // The example question enums have stable equality and each question has
  // a unique answer type. Arbitrary indexed families need stronger evidence.
  def insert[Q[_], A, T](tree: T, path: Path[Q, A])(
      using space: AnswerSpace[Q],
      p: Project[[R] =>> View[Q, Option[A], R], T],
      e: Embed[[R] =>> View[Q, Option[A], R], T]
  ): Either[Error, T] =
    type L[R] = View[Q, Option[A], R]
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

  def compose[Q[_]: AnswerSpace, A, T](paths: Vector[Path[Q, A]])(
      using p: Project[[R] =>> View[Q, Option[A], R], T],
      e: Embed[[R] =>> View[Q, Option[A], R], T]
  ): Either[Error, T] =
    val empty = e.algebra(Left(None))
    paths.foldLeftM(empty)((tree, path) => insert(tree, path))

  def routes[Q[_], A](tree: Policy[Q, A]): Vector[Path[Q, A]] =
    type L[R] = View[Q, Option[A], R]
    val collect = Algebra[L, Vector[Path[Q, A]]] {
      case Left(value) => value.toVector.map(a => Path(Vector.empty, a))
      case Right(b) => b.edges.flatMap { (answer, paths) =>
        paths.map(p => p.copy(steps = Step(b.question, answer) +: p.steps))
      }
    }
    cata(tree)(collect)
